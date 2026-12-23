#!/usr/bin/env python3
"""Add the Sesso encounter table to a protected schema-29 snapshot, never the live DB."""
from __future__ import annotations

import argparse
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import tempfile

from migrate_personalhub_v21_to_v23 import schema, validate, digest, snapshot
from migrate_personalhub_v24_to_v25 import rollback
from migration_publication import publication_request, publish_validated_migration


def migrate(source: Path, output: Path) -> dict:
    source, output = source.resolve(), output.parent.resolve() / output.name
    backup = Path(str(output) + ".backup.db")
    receipt = Path(str(output) + ".validation.json")
    request, recovered = publication_request(source, output, backup, receipt, stage_prefix=".ph-sesso-")
    if recovered is not None:
        return recovered
    source_file_sha256 = digest(source)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".ph-sesso-", dir=output.parent) as folder:
        frozen, stage = Path(folder) / "backup.db", Path(folder) / "target.db"
        with closing(sqlite3.connect(source.as_uri() + "?mode=ro", uri=True)) as src, closing(sqlite3.connect(frozen)) as dst:
            src.backup(dst)
        with closing(sqlite3.connect(frozen)) as src, closing(sqlite3.connect(stage)) as dst:
            validate(src, 29)
            before = snapshot(src)
            src.backup(dst)
            dst.execute("PRAGMA journal_mode=DELETE")
            dst.execute("PRAGMA foreign_keys=ON")
            target = schema(30)
            encounter = next(e for e in target["entities"] if e["tableName"] == "sex_encounters")
            with dst:
                dst.execute(encounter["createSql"].replace("${TABLE_NAME}", encounter["tableName"]))
                for index in encounter.get("indices", []):
                    dst.execute(index["createSql"].replace("${TABLE_NAME}", encounter["tableName"]))
                dst.execute("UPDATE room_master_table SET identity_hash=? WHERE id=42", (target["identityHash"],))
                dst.execute("PRAGMA user_version=30")
            validate(dst, 30)
            after = snapshot(dst)
            if after.pop("sex_encounters")[0] or before != after:
                raise ValueError("Existing database values changed")
        if digest(source) != source_file_sha256:
            raise ValueError("Source changed during migration")
        report = {
            "status": "PASS_LOCAL",
            "source_version": 29,
            "target_version": 30,
            "source_file_sha256": source_file_sha256,
            "source_snapshot_sha256": digest(frozen),
            "output_sha256": digest(stage),
            "rollback_backup": str(backup),
            "preserved_tables": len(before),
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
