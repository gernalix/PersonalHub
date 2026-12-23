from contextlib import closing
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

from migrate_personalhub_v21_to_v23 import schema, validate, digest
from migrate_personalhub_v28_to_v29 import migrate, rollback


class PeopleFieldsMigrationTest(unittest.TestCase):
    def fixture(self, path):
        with closing(sqlite3.connect(path)) as db, db:
            old = schema(28)
            for entity in old["entities"]:
                db.execute(entity["createSql"].replace("${TABLE_NAME}", entity["tableName"]))
                for index in entity.get("indices", []):
                    db.execute(index["createSql"].replace("${TABLE_NAME}", entity["tableName"]))
            for sql in old["setupQueries"]:
                db.execute(sql)
            db.execute("PRAGMA user_version=28")
            db.execute("INSERT INTO contacts(id,public_id,created_at,updated_at) VALUES(1,'fixture',10,20)")
            db.execute("INSERT INTO contact_fields(id,contact_id,field_type,value,added_at,position,is_primary,description) VALUES(3,1,'link','tg://resolve?domain=fixture',10,1,0,'existing description')")
            db.execute("CREATE TABLE retained_history(id INTEGER PRIMARY KEY, payload BLOB)")
            db.execute("INSERT INTO retained_history VALUES(1,X'000102')")
            db.execute("CREATE TRIGGER hub_local_change_contact_fields_UPDATE AFTER UPDATE ON contact_fields BEGIN SELECT 1; END")
        with closing(sqlite3.connect(path)) as db:
            validate(db, 28)

    def test_preserves_all_existing_rows_and_rolls_back(self):
        with tempfile.TemporaryDirectory() as folder:
            source, output, restored = (Path(folder) / n for n in ("original.db", "new.db", "restored.db"))
            self.fixture(source)
            original_hash = digest(source)
            report = migrate(source, output)
            self.assertEqual("PASS_LOCAL", report["status"])
            self.assertEqual(original_hash, digest(source))
            self.assertEqual(original_hash, report["source_file_sha256"])
            self.assertEqual(report["source_snapshot_sha256"], digest(Path(report["rollback_backup"])))
            with closing(sqlite3.connect(output)) as db:
                validate(db, 29)
                self.assertEqual((3, 'link', 'tg://resolve?domain=fixture', 'existing description', None),
                    db.execute("SELECT id,field_type,value,description,custom_definition_id FROM contact_fields").fetchone())
                self.assertEqual((bytes([0,1,2]),), db.execute("SELECT payload FROM retained_history").fetchone())
                self.assertEqual([], db.execute("SELECT * FROM contact_custom_field_definitions").fetchall())
                self.assertEqual([], db.execute("SELECT name FROM sqlite_master WHERE name='hub_local_change_contact_fields_UPDATE'").fetchall())
            rollback(output, restored)
            with closing(sqlite3.connect(restored)) as db:
                validate(db, 28)
                self.assertEqual((3,), db.execute("SELECT id FROM contact_fields").fetchone())
            self.assertEqual(report, migrate(source, output))

    def test_partial_receipt_failure_leaves_no_output_and_can_retry(self):
        with tempfile.TemporaryDirectory() as folder:
            source, output = Path(folder) / "original.db", Path(folder) / "new.db"
            self.fixture(source)
            original_hash = digest(source)

            def write_partial_receipt(_report, stream, **_kwargs):
                stream.write("{")
                raise OSError("synthetic receipt failure")

            with patch("migration_publication.json.dump", side_effect=write_partial_receipt):
                with self.assertRaisesRegex(OSError, "synthetic receipt failure"):
                    migrate(source, output)

            self.assertEqual({"original.db"}, {path.name for path in source.parent.iterdir()})
            self.assertEqual(original_hash, digest(source))
            migrate(source, output)


if __name__ == "__main__":
    unittest.main()
