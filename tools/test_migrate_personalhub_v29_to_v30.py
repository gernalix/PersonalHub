from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import json
from pathlib import Path
import random
import sqlite3
import subprocess
import sys
import textwrap
from threading import Barrier
import tempfile
import unittest
from unittest.mock import patch

from migrate_personalhub_v21_to_v23 import schema, validate, digest
from migrate_personalhub_v29_to_v30 import migrate, rollback


class SessoMigrationTest(unittest.TestCase):
    def fixture(self, path):
        with closing(sqlite3.connect(path)) as db, db:
            old = schema(29)
            for entity in old["entities"]:
                db.execute(entity["createSql"].replace("${TABLE_NAME}", entity["tableName"]))
                for index in entity.get("indices", []):
                    db.execute(index["createSql"].replace("${TABLE_NAME}", entity["tableName"]))
            for sql in old["setupQueries"]:
                db.execute(sql)
            db.execute("PRAGMA user_version=29")
            db.execute("INSERT INTO contacts(id,public_id,created_at,updated_at) VALUES(1,'synthetic-person',10,20)")
            db.execute("CREATE TABLE retained_history(id INTEGER PRIMARY KEY,payload BLOB)")
            db.execute("INSERT INTO retained_history VALUES(1,X'000102')")
            validate(db, 29)

    def test_migration_preserves_every_existing_row_and_rolls_back(self):
        with tempfile.TemporaryDirectory() as folder:
            source, output, restored = (Path(folder)/n for n in ("original.db","new.db","restored.db"))
            self.fixture(source)
            original_hash = digest(source)
            report = migrate(source, output)
            self.assertEqual("PASS_LOCAL", report["status"])
            self.assertEqual(original_hash, digest(source))
            self.assertEqual(report["source_snapshot_sha256"], digest(Path(report["rollback_backup"])))
            with closing(sqlite3.connect(output)) as db:
                validate(db,30)
                self.assertEqual([],db.execute("SELECT * FROM sex_encounters").fetchall())
                self.assertEqual(("synthetic-person",),db.execute("SELECT public_id FROM contacts").fetchone())
                self.assertEqual((b"\x00\x01\x02",),db.execute("SELECT payload FROM retained_history").fetchone())
                self.assertEqual(2,len(db.execute("PRAGMA foreign_key_list(sex_encounters)").fetchall()))
            rollback(output,restored)
            with closing(sqlite3.connect(restored)) as db:
                validate(db,29)
                self.assertEqual(("synthetic-person",),db.execute("SELECT public_id FROM contacts").fetchone())
            self.assertEqual(report, migrate(source, output))

    def test_seeded_wal_sequences_preserve_rows_and_cross_module_links(self):
        for seed in (29, 30, 112, 20261210):
            with self.subTest(seed=seed), tempfile.TemporaryDirectory() as folder:
                source, output, restored = (Path(folder) / name for name in
                                            ("original.db", "new.db", "restored.db"))
                self.fixture(source)
                rng = random.Random(seed)
                expected = {1: b"\x00\x01\x02"}
                with closing(sqlite3.connect(source)) as writer:
                    self.assertEqual("wal", writer.execute("PRAGMA journal_mode=WAL").fetchone()[0])
                    writer.execute("PRAGMA wal_autocheckpoint=0")
                    for _ in range(96):
                        row_id = rng.randrange(2, 20)
                        payload = rng.randbytes(rng.randrange(32))
                        if rng.randrange(3) == 0:
                            with writer:
                                writer.execute("DELETE FROM retained_history WHERE id=?", (row_id,))
                            expected.pop(row_id, None)
                        else:
                            writer.execute("INSERT OR REPLACE INTO retained_history VALUES (?, ?)",
                                           (row_id, payload))
                            if rng.randrange(4) == 0:
                                writer.rollback()
                            else:
                                writer.commit()
                                expected[row_id] = payload
                    writer.execute("INSERT INTO retained_history VALUES (100, X'FF')")
                    migrate(source, output)
                    writer.rollback()
                rollback(output, restored)

                for path, version in ((source, 29), (output, 30), (restored, 29)):
                    with closing(sqlite3.connect(path)) as db:
                        self.assertEqual(version, db.execute("PRAGMA user_version").fetchone()[0])
                        self.assertEqual([("ok",)], db.execute("PRAGMA integrity_check").fetchall())
                        self.assertEqual([], db.execute("PRAGMA foreign_key_check").fetchall())
                        self.assertEqual(expected, dict(db.execute("SELECT * FROM retained_history")))
                        self.assertEqual([("synthetic-person",)], db.execute(
                            "SELECT public_id FROM contacts").fetchall())
                with closing(sqlite3.connect(output)) as db, db:
                    db.execute("PRAGMA foreign_keys=ON")
                    self.assertEqual([], db.execute("SELECT * FROM sex_encounters").fetchall())
                    fk_targets = {row[2] for row in db.execute("PRAGMA foreign_key_list(sex_encounters)")}
                    self.assertEqual({"contacts", "places"}, fk_targets)

    def test_migrated_cross_module_foreign_keys_null_only_the_removed_parent(self):
        with tempfile.TemporaryDirectory() as folder:
            source, output = Path(folder) / "original.db", Path(folder) / "new.db"
            self.fixture(source)
            migrate(source, output)
            with closing(sqlite3.connect(output)) as db:
                db.execute("PRAGMA foreign_keys=ON")
                with db:
                    db.execute(
                        "INSERT INTO places(uuid,nickname,created_at,updated_at,archived) VALUES(?,?,?,?,?)",
                        ("synthetic-place", "Synthetic place", 10, 20, 0),
                    )
                    db.execute(
                        """INSERT INTO sex_encounters(
                             id,inizio,partner_id,luogo_id,timer_session_id,anale,orale,
                             masturbazione,gruppo,cruising,sostanze,eiaculazione,created_at,updated_at
                           ) VALUES(?,?,?,?,?,0,0,0,0,0,0,0,?,?)""",
                        ("synthetic-encounter", 100, "synthetic-person", "synthetic-place", "timer-id", 10, 20),
                    )

                with self.assertRaises(sqlite3.IntegrityError), db:
                    db.execute("UPDATE sex_encounters SET partner_id='missing'")
                select_links = "SELECT id,partner_id,luogo_id,timer_session_id FROM sex_encounters"
                self.assertEqual(("synthetic-encounter", "synthetic-person", "synthetic-place", "timer-id"),
                                 db.execute(select_links).fetchone())

                with db:
                    db.execute("DELETE FROM contacts WHERE public_id='synthetic-person'")
                self.assertEqual(("synthetic-encounter", None, "synthetic-place", "timer-id"),
                                 db.execute(select_links).fetchone())

                with db:
                    db.execute("DELETE FROM places WHERE uuid='synthetic-place'")
                self.assertEqual(("synthetic-encounter", None, None, "timer-id"), db.execute(select_links).fetchone())
                self.assertEqual([], db.execute("PRAGMA foreign_key_check").fetchall())
                self.assertEqual([("ok",)], db.execute("PRAGMA integrity_check").fetchall())

    def test_interrupted_receipt_write_leaves_no_partial_publication_and_can_retry(self):
        with tempfile.TemporaryDirectory() as folder:
            source, output = Path(folder) / "original.db", Path(folder) / "new.db"
            self.fixture(source)
            original_hash = digest(source)

            def write_partial_receipt(_report, stream, **_kwargs):
                stream.write("{")
                raise OSError("synthetic receipt write failure")

            with patch("migration_publication.json.dump", side_effect=write_partial_receipt):
                with self.assertRaisesRegex(OSError, "synthetic receipt write failure"):
                    migrate(source, output)

            self.assertEqual({"original.db"}, {path.name for path in source.parent.iterdir()})
            self.assertEqual(original_hash, digest(source))
            migrate(source, output)
            with closing(sqlite3.connect(output)) as db:
                validate(db, 30)

    def test_sync_failure_before_receipt_removes_only_owned_artifacts(self):
        with tempfile.TemporaryDirectory() as folder:
            source, output = Path(folder) / "original.db", Path(folder) / "new.db"
            self.fixture(source)
            original_hash = digest(source)
            with patch("migration_publication.os.fsync", side_effect=[
                None, None, None, None, None, OSError("synthetic directory sync failure"), None,
            ]):
                with self.assertRaisesRegex(OSError, "synthetic directory sync failure"):
                    migrate(source, output)

            self.assertEqual({"original.db"}, {path.name for path in source.parent.iterdir()})
            self.assertEqual(original_hash, digest(source))
            migrate(source, output)

    def test_final_sync_failure_preserves_complete_set_for_recovery(self):
        with tempfile.TemporaryDirectory() as folder:
            source, output = Path(folder) / "original.db", Path(folder) / "new.db"
            self.fixture(source)
            with patch("migration_publication.os.fsync", side_effect=[
                None, None, None, None, None, None, OSError("synthetic final sync failure"),
            ]):
                with self.assertRaisesRegex(OSError, "synthetic final sync failure"):
                    migrate(source, output)

            receipt = json.loads(output.with_suffix(".db.validation.json").read_text())
            self.assertEqual(receipt["output_sha256"], digest(output))
            restored = source.parent / "restored.db"
            rollback(output, restored)
            with closing(sqlite3.connect(restored)) as db:
                validate(db, 29)

    def test_process_exit_during_receipt_staging_preserves_source_and_retry(self):
        with tempfile.TemporaryDirectory() as folder:
            source, output = Path(folder) / "original.db", Path(folder) / "new.db"
            self.fixture(source)
            original_hash = digest(source)
            child_code = textwrap.dedent("""
                import os
                from pathlib import Path
                import sys
                from unittest.mock import patch
                from migrate_personalhub_v29_to_v30 import migrate

                def interrupt(_report, stream, **_kwargs):
                    stream.write("{")
                    stream.flush()
                    os._exit(91)

                with patch("migration_publication.json.dump", side_effect=interrupt):
                    migrate(Path(sys.argv[1]), Path(sys.argv[2]))
            """)
            child = subprocess.run(
                [sys.executable, "-B", "-c", child_code, str(source), str(output)],
                cwd=Path(__file__).resolve().parent,
                timeout=15,
                check=False,
            )
            self.assertEqual(91, child.returncode)
            self.assertEqual(original_hash, digest(source))
            for path in (output, output.with_suffix(".db.backup.db"),
                         output.with_suffix(".db.validation.json")):
                self.assertFalse(path.exists(), path)
            migrate(source, output)
            with closing(sqlite3.connect(output)) as db:
                validate(db, 30)

    def test_failed_rollback_validation_leaves_no_public_destination(self):
        with tempfile.TemporaryDirectory() as folder:
            source, output, restored = (Path(folder) / name for name in
                                        ("original.db", "new.db", "restored.db"))
            self.fixture(source)
            receipt = migrate(source, output)
            backup = Path(receipt["rollback_backup"])
            original_sha = digest(backup)
            with patch("migrate_personalhub_v24_to_v25.validate", side_effect=[
                None, ValueError("synthetic rollback validation failure"),
            ]):
                with self.assertRaisesRegex(ValueError, "synthetic rollback validation failure"):
                    rollback(output, restored)

            self.assertFalse(restored.exists())
            self.assertEqual(original_sha, digest(backup))
            rollback(output, restored)
            with closing(sqlite3.connect(restored)) as db:
                validate(db, 29)

    def test_concurrent_rollbacks_publish_only_one_validated_destination(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            restored = root / "restored.db"
            migrated = {}
            for person in ("first", "second"):
                source, output = root / f"{person}.db", root / f"{person}-migrated.db"
                self.fixture(source)
                with closing(sqlite3.connect(source)) as db, db:
                    db.execute("UPDATE contacts SET public_id=?", (person,))
                migrate(source, output)
                migrated[person] = output

            ready_to_publish = Barrier(2, timeout=10)

            def validate_together(db, version):
                validate(db, version)
                path = Path(db.execute("PRAGMA database_list").fetchone()[2])
                if path.name == "rollback.db":
                    ready_to_publish.wait()

            def publish(person):
                try:
                    rollback(migrated[person], restored)
                except FileExistsError:
                    return None
                return person

            with patch("migrate_personalhub_v24_to_v25.validate", side_effect=validate_together):
                with ThreadPoolExecutor(max_workers=2) as pool:
                    winners = [person for person in pool.map(publish, migrated) if person is not None]

            self.assertEqual(1, len(winners))
            with closing(sqlite3.connect(restored)) as db:
                validate(db, 29)
                self.assertEqual((winners[0],), db.execute("SELECT public_id FROM contacts").fetchone())

    def test_rejects_wrong_source_version(self):
        with tempfile.TemporaryDirectory() as folder:
            source, output = (Path(folder)/n for n in ("original.db","new.db"))
            self.fixture(source)
            with closing(sqlite3.connect(source)) as db, db:
                db.execute("PRAGMA user_version=28")
            with self.assertRaises(ValueError):
                migrate(source, output)
            self.assertFalse(output.exists())


if __name__ == "__main__":
    unittest.main()
