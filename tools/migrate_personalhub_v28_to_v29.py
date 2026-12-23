#!/usr/bin/env python3
"""Add People custom-field definitions and an optional value FK to a schema-28 copy.

No source mutation, no Android access, no data deletion. The original snapshot is
kept for rollback, and every pre-existing row is verified before publication.
"""
from __future__ import annotations

import argparse
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import tempfile

from migrate_personalhub_v21_to_v23 import schema, validate, digest, snapshot
from migrate_personalhub_v23_to_v24 import projection_digest
from migrate_personalhub_v24_to_v25 import rollback
from migration_publication import publication_request, publish_validated_migration


def migrate(source: Path, output: Path) -> dict:
    source, output = source.resolve(), output.parent.resolve() / output.name
    backup = Path(str(output) + ".backup.db")
    receipt = Path(str(output) + ".validation.json")
    request, recovered = publication_request(source, output, backup, receipt, stage_prefix=".ph-people-")
    if recovered is not None:
        return recovered
    source_file_sha256 = digest(source)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".ph-people-", dir=output.parent) as folder:
        frozen, stage = Path(folder) / "backup.db", Path(folder) / "target.db"
        with closing(sqlite3.connect(source.as_uri() + "?mode=ro", uri=True)) as src, closing(sqlite3.connect(frozen)) as dst:
            src.backup(dst)
        with closing(sqlite3.connect(frozen)) as src, closing(sqlite3.connect(stage)) as dst:
            validate(src, 28)
            before = snapshot(src)
            old_columns = [row[1] for row in src.execute("PRAGMA table_info(contact_fields)")]
            before_fields = projection_digest(src, "contact_fields", old_columns)
            src.backup(dst)
            dst.execute("PRAGMA journal_mode=DELETE")
            dst.execute("PRAGMA foreign_keys=ON")
            target = schema(29)
            definition = next(e for e in target["entities"] if e["tableName"] == "contact_custom_field_definitions")
            field = next(e for e in target["entities"] if e["tableName"] == "contact_fields")
            with dst:
                dst.execute(definition["createSql"].replace("${TABLE_NAME}", definition["tableName"]))
                for index in definition.get("indices", []):
                    dst.execute(index["createSql"].replace("${TABLE_NAME}", definition["tableName"]))
                dst.execute("ALTER TABLE contact_fields ADD COLUMN custom_definition_id TEXT REFERENCES contact_custom_field_definitions(id) ON UPDATE NO ACTION ON DELETE CASCADE")
                for index in field.get("indices", []):
                    if "custom_definition_id" in index["columnNames"]:
                        dst.execute(index["createSql"].replace("${TABLE_NAME}", "contact_fields"))
                # These schema-dependent generated triggers are rebuilt by PersonalHub on
                # first open. Retain all history rows and every other trigger.
                retired = []
                for prefix in ("hub_local_change_contact_fields_", "hub_git_dirty_contact_fields_", "mutation_contact_fields_"):
                    for op in ("INSERT", "UPDATE", "DELETE"):
                        name = prefix + op
                        if dst.execute("SELECT 1 FROM sqlite_master WHERE type='trigger' AND name=? AND tbl_name='contact_fields'", (name,)).fetchone():
                            dst.execute(f'DROP TRIGGER "{name}"')
                            retired.append(name)
                dst.execute("UPDATE room_master_table SET identity_hash=? WHERE id=42", (target["identityHash"],))
                dst.execute("PRAGMA user_version=29")
            validate(dst, 29)
            if dst.execute("SELECT COUNT(*) FROM contact_custom_field_definitions").fetchone()[0]:
                raise ValueError("Unexpected new field definition")
            if dst.execute("SELECT COUNT(*) FROM contact_fields WHERE custom_definition_id IS NOT NULL").fetchone()[0]:
                raise ValueError("Existing contact field was reclassified")
            after = snapshot(dst)
            after.pop("contact_custom_field_definitions")
            after.pop("contact_fields")
            before.pop("contact_fields")
            if before != after or before_fields != projection_digest(dst, "contact_fields", old_columns):
                raise ValueError("Existing database values changed")
        if digest(source) != source_file_sha256:
            raise ValueError("Source changed during migration")
        report = {
            "status": "PASS_LOCAL",
            "source_version": 28,
            "target_version": 29,
            "source_file_sha256": source_file_sha256,
            "source_snapshot_sha256": digest(frozen),
            "output_sha256": digest(stage),
            "rollback_backup": str(backup),
            "preserved_tables": len(before) + 1,
            "retired_generated_triggers": retired,
            "schema_integrity": "PASS",
        }
        publish_validated_migration(frozen, stage, backup, output, receipt, report, request=request)
        return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--rollback", action="store_true")
    args = parser.parse_args()
    if args.rollback:
        rollback(args.source, args.output)
        print(json.dumps({"status": "PASS_LOCAL", "rollback": True}))
    else:
        print(json.dumps(migrate(args.source, args.output), sort_keys=True))
