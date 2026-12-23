#!/usr/bin/env python3
"""Prepare Soldi schema 27 or 28 on a coherent copy; explicitly discard only authorized Soldi test data.

No Android access, no source mutation. All non-Soldi fields are hashed and verified,
except the two obsolete finance references detached from retained prescriptions.
Canonical identities are tombstoned (not erased), preserving history and Since When sources.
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
from canonical_identity_schema import validation_queries


def preserve_non_soldi(db):
    values = {}
    for (table,) in db.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"):
        if table.startswith(('finance_', 'hub_history_fts_')) or table in {'room_master_table', 'hub_entities', 'hub_entity_bindings', 'hub_context_members', 'hub_tag_assignments'}:
            continue
        columns = [r[1] for r in db.execute(f'PRAGMA table_info("{table}")')]
        if table == 'prescriptions':
            columns = [c for c in columns if c not in {'finance_transaction_id', 'transaction_canonical_id'}]
        values[table] = projection_digest(db, table, columns)
    # The shared tables may change only for Soldi-owned rows.
    for table, predicate in {
        'hub_entities': "owning_module<>'soldi'",
        'hub_entity_bindings': "module_id<>'soldi'",
        'hub_context_members': "entity_id NOT IN (SELECT id FROM hub_entity_bindings WHERE module_id='soldi')",
        'hub_tag_assignments': "target_binding_id NOT IN (SELECT id FROM hub_entity_bindings WHERE module_id='soldi')",
    }.items():
        import hashlib
        values[table] = hashlib.sha256(repr(db.execute(f'SELECT * FROM "{table}" WHERE {predicate} ORDER BY rowid').fetchall()).encode()).hexdigest()
    return values


def migrate(source: Path, output: Path, *, discard_soldi_test_data: bool = False, target_version: int = 27) -> dict:
    if target_version not in (27, 28):
        raise ValueError("Unsupported target schema")
    if not discard_soldi_test_data:
        raise ValueError('Explicit --discard-soldi-test-data is required')
    source, output = source.resolve(), output.parent.resolve() / output.name
    backup = Path(str(output) + '.backup.db')
    receipt = Path(str(output) + '.validation.json')
    request, recovered = publication_request(source, output, backup, receipt, stage_prefix=".ph-soldi-", intent={"target_version": target_version})
    if recovered is not None:
        return recovered
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.ph-soldi-', dir=output.parent) as folder:
        frozen, stage = Path(folder)/'backup.db', Path(folder)/'target.db'
        with closing(sqlite3.connect(f'file:{source}?mode=ro', uri=True)) as src, closing(sqlite3.connect(frozen)) as dst:
            src.backup(dst)
        with closing(sqlite3.connect(frozen)) as src, closing(sqlite3.connect(stage)) as dst:
            source_version = src.execute("PRAGMA user_version").fetchone()[0]
            if source_version not in (26,27) or source_version >= target_version:
                raise ValueError("Unsupported source schema")
            validate(src, source_version)
            before = preserve_non_soldi(src)
            src.backup(dst)
            dst.execute('PRAGMA journal_mode=DELETE')
            if source_version == 27:
                if dst.execute("SELECT 1 FROM finance_cards WHERE encryptedNumber IS NOT NULL LIMIT 1").fetchone():
                    raise ValueError("Existing encrypted card numbers require recovery before conversion")
                original_rows = snapshot(dst)
                columns = [row[1] for row in dst.execute('PRAGMA table_info(finance_cards)')]
                rows = dst.execute('SELECT rowid,* FROM finance_cards ORDER BY rowid').fetchall()
                triggers = dst.execute("SELECT sql FROM sqlite_master WHERE type='trigger' AND tbl_name='finance_cards'").fetchall()
                card_schema = next(entity for entity in schema(target_version)['entities'] if entity['tableName']=='finance_cards')
                with dst:
                    # Recreate only this table. SQLite column rename also reparses unrelated
                    # legacy views, including views left by retired modules.
                    dst.execute('DROP TABLE finance_cards')
                    dst.execute(card_schema['createSql'].replace('${TABLE_NAME}','finance_cards'))
                    for index in card_schema.get('indices',[]):
                        dst.execute(index['createSql'].replace('${TABLE_NAME}','finance_cards'))
                    target_columns = ['rowid'] + ['number' if name=='encryptedNumber' else name for name in columns]
                    names = ','.join('"'+name+'"' for name in target_columns)
                    placeholders = ','.join('?' for _ in target_columns)
                    dst.executemany(f'INSERT INTO finance_cards({names}) VALUES({placeholders})',rows)
                    for (sql,) in triggers:
                        dst.execute(sql)
                    dst.execute('UPDATE room_master_table SET identity_hash=? WHERE id=42',(schema(target_version)['identityHash'],))
                    dst.execute(f'PRAGMA user_version={target_version}')
                if original_rows != snapshot(dst):
                    raise ValueError("Existing database values changed")
                counts, retired = {}, []
            else:
                triggers = dst.execute("SELECT name,tbl_name,sql FROM sqlite_master WHERE type='trigger'").fetchall()
                counts = {e['tableName']: dst.execute(f'SELECT count(*) FROM "{e["tableName"]}"').fetchone()[0] for e in schema(source_version)['entities'] if e['tableName'].startswith('finance_')}
                sequence = dst.execute("SELECT seq FROM sqlite_sequence WHERE name='finance_transactions'").fetchone()
                dst.execute('PRAGMA foreign_keys=OFF')
                with dst:
                    for name, _, _ in triggers:
                        dst.execute('DROP TRIGGER "' + name.replace('"','""') + '"')
                    # Preserve non-Soldi records. Only their now-deleted finance edge is removed.
                    dst.execute('UPDATE prescriptions SET finance_transaction_id=NULL,transaction_canonical_id=NULL WHERE finance_transaction_id IS NOT NULL OR transaction_canonical_id IS NOT NULL')
                    dst.execute("DELETE FROM hub_context_members WHERE entity_id IN (SELECT id FROM hub_entity_bindings WHERE module_id='soldi')")
                    dst.execute("DELETE FROM hub_tag_assignments WHERE target_binding_id IN (SELECT id FROM hub_entity_bindings WHERE module_id='soldi')")
                    dst.execute("UPDATE hub_entity_bindings SET lifecycle='DELETED' WHERE module_id='soldi'")
                    dst.execute("UPDATE hub_entities SET lifecycle='TOMBSTONED' WHERE owning_module='soldi' AND lifecycle='ACTIVE'")
                    for table in counts:
                        dst.execute(f'DELETE FROM "{table}"')
                    dst.execute('DROP TABLE finance_transactions')
                    for entity in schema(target_version)['entities']:
                        table = entity['tableName']
                        if table in {'finance_transactions','finance_line_items','finance_cards'}:
                            dst.execute(entity['createSql'].replace('${TABLE_NAME}',table))
                            for index in entity.get('indices',[]):
                                dst.execute(index['createSql'].replace('${TABLE_NAME}', table))
                    if sequence:
                        dst.execute("DELETE FROM sqlite_sequence WHERE name='finance_transactions'")
                        dst.execute("INSERT INTO sqlite_sequence(name,seq) VALUES('finance_transactions',?)", sequence)
                    # FTS tables are derived; remove stale tokens before restoring unchanged capture SQL.
                    for (table,) in dst.execute("SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'hub_history_fts_finance_%' AND sql LIKE '%USING fts4%'").fetchall():
                        dst.execute(f'INSERT INTO "{table}"("{table}") VALUES(\'rebuild\')')
                    retired = []
                    for name, table, sql in triggers:
                        if table == 'finance_transactions':
                            retired.append(name)
                        else:
                            dst.execute(sql)
                    dst.execute('UPDATE room_master_table SET identity_hash=? WHERE id=42',(schema(target_version)['identityHash'],))
                    dst.execute(f'PRAGMA user_version={target_version}')
            dst.execute('PRAGMA foreign_keys=ON')
            validate(dst, target_version)
            for query in validation_queries():
                if dst.execute(query['sql'],query['args']).fetchone():
                    raise ValueError(query['error'])
            if before != preserve_non_soldi(dst):
                raise ValueError('Non-Soldi values changed')
            for table in counts:
                if dst.execute(f'SELECT 1 FROM "{table}" LIMIT 1').fetchone():
                    raise ValueError('Soldi reset incomplete')
            report = dict(status='PASS',source_version=source_version,target_version=target_version,
                source_snapshot_sha256=digest(frozen), output_sha256=digest(stage), rollback_backup=str(backup),
                integrity_check='ok', quick_check='ok', foreign_key_check=[], non_soldi_values_preserved=True,
                detached_prescription_finance_edges=source_version == 26, soldi_deleted_counts=counts, retired_transaction_triggers=retired,
                pixel_cutover=False)
        publish_validated_migration(frozen, stage, backup, output, receipt, report, request=request)
        return report

if __name__ == '__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source',type=Path); parser.add_argument('output',type=Path)
    parser.add_argument('--target-version', type=int, choices=(27,28), default=27)
    parser.add_argument('--discard-soldi-test-data',action='store_true'); parser.add_argument('--rollback',action='store_true')
    args=parser.parse_args()
    if args.rollback:
        rollback(args.source,args.output); print(json.dumps(dict(status='PASS',rollback=True)))
    else:
        print(json.dumps(migrate(args.source,args.output,discard_soldi_test_data=args.discard_soldi_test_data,target_version=args.target_version),sort_keys=True))
