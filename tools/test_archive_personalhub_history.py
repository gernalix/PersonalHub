from contextlib import closing
import base64
import hashlib
import json
from pathlib import Path
import sqlite3
import subprocess
import tempfile
import unittest

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from archive_personalhub_history import materialize, projection
from migrate_personalhub_v21_to_v23 import schema, digest


class ArchiveHistoryTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.source = self.root / "source.db"
        self.output = self.root / "preserved.db"
        self.repo = self.root / "repository"
        subprocess.run(["git", "init", "-q", str(self.repo)], check=True)
        self.key = ec.generate_private_key(ec.SECP256R1())
        with closing(sqlite3.connect(self.source)) as db:
            definition = schema(28)
            for entity in definition["entities"]:
                db.execute(entity["createSql"].replace("${TABLE_NAME}", entity["tableName"]))
                for index in entity.get("indices", []):
                    db.execute(index["createSql"].replace("${TABLE_NAME}", entity["tableName"]))
            db.execute("CREATE TABLE room_master_table(id INTEGER PRIMARY KEY,identity_hash TEXT)")
            db.execute("INSERT INTO room_master_table VALUES(42,?)", (definition["identityHash"],))
            db.execute("PRAGMA user_version=28")
            db.execute("INSERT INTO hub_generation(id,generation) VALUES(1,9)")
            db.execute("""CREATE TABLE hub_git_history_index(id TEXT PRIMARY KEY,occurred_at INTEGER,author TEXT,source TEXT,
                reason TEXT,group_id TEXT,table_name TEXT,operation TEXT,row_key TEXT,changed_columns TEXT,history_path TEXT,
                commit_sha TEXT,reverted_by TEXT,display_before TEXT,display_after TEXT)""")
            db.execute("""INSERT INTO hub_git_history_index VALUES('old-edit',1234,'synthetic','editor',NULL,
                'original-group','items','UPDATE','273127','title','old-path','old-commit','keep-existing-undo',NULL,NULL)""")
            db.execute("INSERT INTO hub_preferences(namespace,json) VALUES('synthetic','retain-me')")
            db.commit()

    def tearDown(self):
        self.directory.cleanup()

    def event(self, identity="old-edit", before="before"):
        return dict(format_version=1, event_id=identity, timestamp_ms=1234, author="synthetic",
                    source="editor", group_id="original-group", table="items", operation="update",
                    row_key="273127", changed_columns=["title"], before=dict(title=before), after=dict(title="after"))

    def batch(self, name, events, *, corrupt_signature=False):
        path = self.repo / "history" / (name + ".jsonl")
        path.parent.mkdir(exist_ok=True)
        data = b"\n".join(json.dumps(event).encode() for event in events) + b"\n"
        path.write_bytes(data)
        signature = self.key.sign(data, ec.ECDSA(hashes.SHA256()))
        document = dict(format_version=1, algorithm="SHA256withECDSA", payload_sha256=hashlib.sha256(data).hexdigest(),
                        public_key_spki_base64=base64.b64encode(self.key.public_key().public_bytes(
                            serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)).decode(),
                        signature_base64=base64.b64encode(signature if not corrupt_signature else b"invalid").decode())
        Path(str(path) + ".sig.json").write_text(json.dumps(document))

    def commit(self):
        subprocess.run(["git", "-C", str(self.repo), "add", "."], check=True)
        subprocess.run(["git", "-C", str(self.repo), "-c", "user.name=Synthetic", "-c", "user.email=synthetic@example.invalid",
                        "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null", "commit", "-qm", "Synthetic history"], check=True)
        return subprocess.check_output(["git", "-C", str(self.repo), "rev-parse", "HEAD"]).decode().strip()

    def run_archive(self, **kwargs):
        return materialize(kwargs.get("source", self.source), kwargs.get("output", self.output),
                           self.repo / ".git", kwargs.get("revision") or self.commit())

    def test_preserves_all_payloads_source_rows_and_index_with_explicit_coverage(self):
        self.batch("one", [self.event(), self.event("older-unindexed", "雪\u0000😀"), self.event()])
        original = digest(self.source)
        revision = self.commit()
        report = self.run_archive(revision=revision)
        self.assertEqual(original, digest(self.source))
        self.assertEqual(2, report["captured_unique_events"])
        self.assertEqual(1, report["repeated_occurrences"])
        self.assertEqual(0, report["archived_events_not_indexed"])
        self.assertTrue(report["browsing_coverage_complete"])
        self.assertEqual(1, report["indexed_events_added"])
        self.assertFalse(report["device_migrated"])
        with closing(sqlite3.connect(self.output)) as db:
            self.assertEqual(("retain-me",), db.execute("SELECT json FROM hub_preferences WHERE namespace='synthetic'").fetchone())
            self.assertEqual(10, db.execute("SELECT generation FROM hub_generation WHERE id=1").fetchone()[0])
            payload, sha = db.execute("SELECT payload,sha256 FROM hub_history_archived_events WHERE event_id='older-unindexed'").fetchone()
            self.assertEqual(hashlib.sha256(payload).hexdigest(), sha)
            self.assertEqual("雪\u0000😀", json.loads(payload)["before"]["title"])
            self.assertEqual(("keep-existing-undo", "old-path"), db.execute("SELECT reverted_by,history_path FROM hub_git_history_index WHERE id='old-edit'").fetchone())
            self.assertEqual("雪\u0000😀", json.loads(db.execute("SELECT display_before FROM hub_git_history_index WHERE id='older-unindexed'").fetchone()[0])["title"])
        self.assertEqual(0o600, self.output.stat().st_mode & 0o777)
        second = self.run_archive(source=self.output, output=self.root / "again.db", revision=revision)
        self.assertEqual(0, second["added_events"])
        with closing(sqlite3.connect(self.root / "again.db")) as db:
            self.assertEqual(10, db.execute("SELECT generation FROM hub_generation WHERE id=1").fetchone()[0])

    def test_signature_failure_publishes_nothing(self):
        self.batch("one", [self.event()], corrupt_signature=True)
        with self.assertRaises(Exception):
            self.run_archive()
        self.assertFalse(self.output.exists())
        self.assertFalse(Path(str(self.output) + ".validation.json").exists())

    def test_conflicting_duplicate_rolls_back_without_publication(self):
        self.batch("one", [self.event()])
        self.batch("two", [self.event(before="conflict")])
        original = digest(self.source)
        with self.assertRaises(ValueError):
            self.run_archive()
        self.assertEqual(original, digest(self.source))
        self.assertFalse(self.output.exists())

    def test_indexed_event_missing_from_repository_is_not_silently_lost(self):
        self.batch("one", [self.event("different-id")])
        with self.assertRaises(ValueError):
            self.run_archive()
        self.assertFalse(self.output.exists())

    def test_same_event_id_cannot_replace_a_different_index_identity(self):
        self.batch("one", [self.event()])
        with closing(sqlite3.connect(self.source)) as db:
            db.execute("UPDATE hub_git_history_index SET table_name='different_table'")
            db.commit()
        with self.assertRaises(ValueError):
            self.run_archive()
        self.assertFalse(self.output.exists())

    def test_corrupt_preexisting_archive_cannot_be_published_as_preserved(self):
        self.batch("one", [self.event()])
        with closing(sqlite3.connect(self.source)) as db:
            db.execute("CREATE TABLE hub_history_archived_events(event_id TEXT PRIMARY KEY,payload BLOB,sha256 TEXT)")
            payload = json.dumps(self.event("corrupt-existing")).encode()
            db.execute("INSERT INTO hub_history_archived_events VALUES(?,?,?)", ("corrupt-existing", payload, "invalid"))
            db.commit()
        with self.assertRaises(ValueError):
            self.run_archive()
        self.assertFalse(self.output.exists())

    def test_binary_original_is_resolved_and_hash_checked(self):
        binary = bytes(range(256)) * 10
        sha = hashlib.sha256(binary).hexdigest()
        relative = f"objects/sha256/{sha[:2]}/{sha}.bin"
        path = self.repo / relative
        path.parent.mkdir(parents=True)
        path.write_bytes(binary)
        event = self.event()
        event["before"]["photo"] = {"$object": sha, "path": relative, "size": len(binary)}
        self.batch("one", [event])
        report = self.run_archive()
        self.assertEqual(1, report["referenced_objects"])
        with closing(sqlite3.connect(self.output)) as db:
            self.assertEqual((binary,), db.execute("SELECT payload FROM hub_history_archived_objects WHERE sha256=?", (sha,)).fetchone())

    def test_invalid_object_path_cannot_read_outside_repository(self):
        event = self.event()
        event["before"]["photo"] = {"$object": "a" * 64, "path": "../../unrelated", "size": 3}
        self.batch("one", [event])
        with self.assertRaises(ValueError):
            self.run_archive()
        self.assertFalse(self.output.exists())

    def test_existing_output_and_nonprivate_directory_are_refused(self):
        self.batch("one", [self.event()])
        revision = self.commit()
        self.output.write_bytes(b"retain-existing")
        with self.assertRaises(ValueError):
            self.run_archive(revision=revision)
        self.assertEqual(b"retain-existing", self.output.read_bytes())
        public = self.root / "public"
        public.mkdir()
        public.chmod(0o755)
        with self.assertRaises(ValueError):
            self.run_archive(output=public / "unsafe.db", revision=revision)

    def test_unexpected_trigger_side_effect_blocks_publication(self):
        self.batch("one", [self.event(), self.event("new-indexed")])
        with closing(sqlite3.connect(self.source)) as db:
            db.execute("""CREATE TRIGGER synthetic_unexpected AFTER INSERT ON hub_git_history_index
                BEGIN UPDATE hub_preferences SET json='unexpected' WHERE namespace='synthetic'; END""")
            db.commit()
        original = digest(self.source)
        with self.assertRaises(ValueError):
            self.run_archive()
        self.assertFalse(self.output.exists())
        self.assertEqual(original, digest(self.source))

    def test_display_projection_matches_bounded_field_contract(self):
        row = {"title": "😀" * 120, "description": "😀" * 121, "id": 42, "contact_id": 5,
               "private_payload": "hidden", "name": "Synthetic", "amount": 2}
        display = json.loads(projection(row, list(row)))
        self.assertEqual({"title": "😀" * 120, "name": "Synthetic", "amount": 2}, display)


if __name__ == "__main__":
    unittest.main()
