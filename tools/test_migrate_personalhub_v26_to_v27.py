import json
import sqlite3
import tempfile
import unittest
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from threading import Barrier
from unittest.mock import patch
from migrate_personalhub_v21_to_v23 import schema,validate,snapshot
from migrate_personalhub_v26_to_v27 import migrate
from migrate_personalhub_v24_to_v25 import rollback


def fixture(path):
    with closing(sqlite3.connect(path)) as db:
        for entity in schema(26)['entities']:
            table=entity['tableName']
            db.execute(entity['createSql'].replace('${TABLE_NAME}',table))
            for index in entity.get('indices',[]): db.execute(index['createSql'].replace('${TABLE_NAME}',table))
        db.execute('CREATE TABLE room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)')
        db.execute('INSERT INTO room_master_table VALUES(42,?)',(schema(26)['identityHash'],))
        db.execute('PRAGMA user_version=26')
        db.execute("INSERT INTO finance_accounts VALUES('cash','Test cash','DKK','123',0,1)")
        db.execute("INSERT INTO finance_titles(id,name,canonical_id) VALUES(1,'Test receipt','title')")
        db.execute("INSERT INTO finance_transactions(id,uuid,accountId,titleId,amount,currency,fromReceipt,notes,occurredAt,createdAt,updatedAt) VALUES(99,'txn','cash',1,'-7','DKK',1,'test',1,1,1)")
        # Real unrelated rows, including a notification, must survive byte-for-byte.
        db.execute("INSERT INTO places(uuid,nickname,created_at,updated_at,archived) VALUES('place','Keep place',1,1,0)")
        db.execute("INSERT INTO hub_preferences(namespace,json) VALUES('keep','unrelated')")
        db.execute("INSERT INTO notification_state(id,kind,entity_id,scheduled_for_ms,scheduled_for_utc) VALUES(1,'keep',5,123,123)")
        db.execute("INSERT INTO hub_entities VALUES('place','places/place','places','places','place','ACTIVE',1,1)")
        for cid,kind,table,key in [('cash','account','finance_accounts','cash'),('title','title','finance_titles','1'),('txn','transaction','finance_transactions','99')]:
            db.execute('INSERT INTO hub_entities VALUES(?,?,?,?,?,?,?,?)',(cid,'soldi/'+kind,'soldi',table,key,'ACTIVE',1,1))
        db.execute("INSERT INTO hub_entity_bindings VALUES('soldi-binding','soldi','transaction','txn','ACTIVE',1)")
        db.execute("INSERT INTO hub_entity_bindings VALUES('place-binding','places','place','place','ACTIVE',1)")
        db.execute("INSERT INTO hub_contexts(id,title,created_at,updated_at) VALUES('context','Keep shared context',1,1)")
        db.execute("INSERT INTO hub_entities VALUES('context','hub/context','hub','hub_contexts','context','ACTIVE',1,1)")
        db.execute("INSERT INTO hub_context_members VALUES('context','soldi-binding','',0,'txn')")
        db.execute("INSERT INTO hub_context_members VALUES('context','place-binding','',1,'place')")
        entity=next(e for e in schema(26)['entities'] if e['tableName']=='hub_tags')
        values={f['columnName']:(1 if f['affinity'] in ('INTEGER','REAL') else 'keep') for f in entity['fields'] if f.get('notNull') and f.get('defaultValue') is None}
        values.update(id='shared-tag',namespace='global',name='Keep tag',normalized_name='keep tag')
        columns=','.join('"'+c+'"' for c in values)
        db.execute(f'INSERT INTO hub_tags({columns}) VALUES({",".join("?" for _ in values)})',tuple(values.values()))
        db.execute("INSERT INTO hub_entities VALUES('shared-tag','tags/tag','tags','hub_tags','shared-tag','ACTIVE',1,1)")
        # Cross-module prescription stays present; only the removed payment edge is detached.
        for table,cid in [('substances','substance'),('prescriptions','prescription')]:
            entity=next(e for e in schema(26)['entities'] if e['tableName']==table)
            values={}
            for field in entity['fields']:
                col=field['columnName']
                if field.get('notNull') and field.get('defaultValue') is None:
                    values[col]=1 if field['affinity'] in ('INTEGER','REAL') else 'retained'
            values.update(id=1,canonical_id=cid)
            if table=='prescriptions':values.update(substance_id=1,finance_transaction_id=99,transaction_canonical_id='txn')
            columns=','.join('"'+c+'"' for c in values)
            db.execute(f'INSERT INTO "{table}"({columns}) VALUES({",".join("?" for _ in values)})',tuple(values.values()))
            db.execute('INSERT INTO hub_entities VALUES(?,?,?,?,?,?,?,?)',(cid,'substances/'+('substance' if table=='substances' else 'prescription'),'substances',table,'1','ACTIVE',1,1))
        db.commit()

class SoldiMigrationTest(unittest.TestCase):
    def test_copy_reset_preserve_and_rollback(self):
        with tempfile.TemporaryDirectory() as folder:
            source=Path(folder)/'source.db';target=Path(folder)/'target.db';restored=Path(folder)/'restored.db'
            fixture(source); original=source.read_bytes()
            with self.assertRaises(ValueError): migrate(source,target)
            report=migrate(source,target,discard_soldi_test_data=True)
            self.assertEqual('PASS',report['status']);self.assertEqual(original,source.read_bytes())
            with closing(sqlite3.connect(target)) as db:
                validate(db,27)
                self.assertEqual(0,db.execute('SELECT count(*) FROM finance_transactions').fetchone()[0])
                self.assertEqual('Keep place',db.execute('SELECT nickname FROM places').fetchone()[0])
                self.assertEqual('TOMBSTONED',db.execute("SELECT lifecycle FROM hub_entities WHERE canonical_id='txn'").fetchone()[0])
                self.assertEqual([('place-binding',)],db.execute('SELECT entity_id FROM hub_context_members').fetchall())
                self.assertEqual('Keep shared context',db.execute('SELECT title FROM hub_contexts').fetchone()[0])
                self.assertEqual('Keep tag',db.execute('SELECT name FROM hub_tags').fetchone()[0])
                self.assertEqual((None,None),db.execute('SELECT finance_transaction_id,transaction_canonical_id FROM prescriptions').fetchone())
                self.assertEqual(99,db.execute("SELECT seq FROM sqlite_sequence WHERE name='finance_transactions'").fetchone()[0])
            rollback(target,restored)
            with closing(sqlite3.connect(source)) as a, closing(sqlite3.connect(restored)) as b: self.assertEqual(snapshot(a),snapshot(b))
            self.assertEqual(report, migrate(source,target,discard_soldi_test_data=True))

    def test_concurrent_migrations_keep_one_published_backup_and_receipt(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            source, target = root / "source.db", root / "target.db"
            fixture(source)
            original = source.read_bytes()
            ready = Barrier(2, timeout=10)

            def validate_together(db, version):
                validate(db, version)
                path = Path(db.execute("PRAGMA database_list").fetchone()[2])
                if path.name == "target.db":
                    ready.wait()

            def publish(_):
                try:
                    return migrate(source, target, discard_soldi_test_data=True)
                except FileExistsError:
                    return None

            with patch("migrate_personalhub_v26_to_v27.validate", side_effect=validate_together):
                with ThreadPoolExecutor(max_workers=2) as pool:
                    winners = [report for report in pool.map(publish, range(2)) if report is not None]

            self.assertEqual(1, len(winners))
            self.assertEqual(original, source.read_bytes())
            rollback(target, root / "restored.db")

    def test_schema28_keeps_plain_card_number_in_database_and_backup(self):
        with tempfile.TemporaryDirectory() as folder:
            source = Path(folder)/'source.db'
            target = Path(folder)/'target.db'
            exported = Path(folder)/'export.db'
            fixture(source)
            report = migrate(source, target, discard_soldi_test_data=True, target_version=28)
            self.assertEqual(28, report['target_version'])
            with closing(sqlite3.connect(target)) as db:
                validate(db,28)
                db.execute("INSERT INTO finance_cards(id,name,network,bank,accountId,lastFour,expiry,manualStatus,number) VALUES('fixture','Test','','',NULL,'1111','12/2030','Attiva','4111111111111111')")
                db.commit()
                with closing(sqlite3.connect(exported)) as backup:
                    db.backup(backup)
            with closing(sqlite3.connect(exported)) as db:
                self.assertEqual('4111111111111111',db.execute("SELECT number FROM finance_cards WHERE id='fixture'").fetchone()[0])
                self.assertEqual('ok', db.execute("PRAGMA integrity_check").fetchone()[0])

    def test_schema27_metadata_and_all_other_records_are_preserved(self):
        with tempfile.TemporaryDirectory() as folder:
            source, intermediate, target = [Path(folder)/name for name in ('source.db','intermediate.db','target.db')]
            fixture(source)
            migrate(source,intermediate,discard_soldi_test_data=True)
            with closing(sqlite3.connect(intermediate)) as db:
                db.execute("INSERT INTO finance_cards(rowid,id,name,network,bank,accountId,lastFour,expiry,manualStatus,encryptedNumber) VALUES(17,'fixture','Test','','',NULL,'1111','12/2030','Attiva',NULL)")
                db.execute("CREATE VIEW legacy_retired_view AS SELECT * FROM retired_table")
                db.commit()
            report = migrate(intermediate,target,discard_soldi_test_data=True,target_version=28)
            self.assertEqual(27,report['source_version'])
            with closing(sqlite3.connect(target)) as db:
                validate(db,28)
                self.assertEqual((17,'Test'),db.execute('SELECT rowid,name FROM finance_cards').fetchone())
                self.assertIsNotNone(db.execute("SELECT sql FROM sqlite_master WHERE name='legacy_retired_view'").fetchone())

    def test_schema27_encrypted_card_requires_recovery_without_losing_source(self):
        with tempfile.TemporaryDirectory() as folder:
            source, intermediate, target = [Path(folder)/name for name in ('source.db','intermediate.db','target.db')]
            fixture(source)
            migrate(source,intermediate,discard_soldi_test_data=True)
            with closing(sqlite3.connect(intermediate)) as db:
                db.execute("INSERT INTO finance_cards(id,name,network,bank,accountId,lastFour,expiry,manualStatus,encryptedNumber) VALUES('fixture','Test','','',NULL,'1111','12/2030','Attiva','v1:test')")
                db.commit()
            original = intermediate.read_bytes()
            with self.assertRaisesRegex(ValueError,'require recovery'):
                migrate(intermediate,target,discard_soldi_test_data=True,target_version=28)
            self.assertEqual(original,intermediate.read_bytes())
            self.assertFalse(target.exists())

    def test_wal_snapshot_and_unrelated_trigger_are_preserved(self):
        with tempfile.TemporaryDirectory() as folder:
            source=Path(folder)/'source.db';target=Path(folder)/'target.db'
            fixture(source)
            with closing(sqlite3.connect(source)) as live:
                live.execute('PRAGMA journal_mode=WAL')
                live.execute("UPDATE hub_preferences SET json='committed WAL value' WHERE namespace='keep'")
                live.execute("CREATE TRIGGER keep_other_module AFTER UPDATE ON places BEGIN SELECT 1; END")
                live.commit()
                original=source.read_bytes()
                report=migrate(source,target,discard_soldi_test_data=True)
                self.assertEqual('PASS',report['status']);self.assertEqual(original,source.read_bytes())
                with closing(sqlite3.connect(target)) as db:
                    self.assertEqual('committed WAL value',db.execute("SELECT json FROM hub_preferences WHERE namespace='keep'").fetchone()[0])
                    self.assertIsNotNone(db.execute("SELECT sql FROM sqlite_master WHERE name='keep_other_module'").fetchone())

    def test_wrong_schema_does_not_publish_any_output(self):
        with tempfile.TemporaryDirectory() as folder:
            source=Path(folder)/'source.db';target=Path(folder)/'target.db'
            fixture(source)
            with closing(sqlite3.connect(source)) as db: db.execute('PRAGMA user_version=25');db.commit()
            with self.assertRaises(ValueError):migrate(source,target,discard_soldi_test_data=True)
            self.assertFalse(target.exists());self.assertFalse(Path(str(target)+'.backup.db').exists())

if __name__=='__main__':unittest.main()
