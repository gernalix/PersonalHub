import contextlib
import io
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from check_public_source import issue, main


class PublicSourceTests(unittest.TestCase):
    def test_artifacts_and_private_state_are_blocked(self):
        for name in ("test.pftrace", "trace-input/input.json", "audit/report.json",
                     "debug.APK", "app.aab", "backup.db-wal", ".env.production",
                     "subdir/local.properties", "signing.jks", ".megavault/tasks.json",
                     "operations/evidence/run.json", "docs/qa/screenshot.png"):
            with self.subTest(name=name):
                self.assertIsNotNone(issue(name, b""))
        self.assertIsNotNone(issue("custom.dat", b"SQLite format 3\x00"))

    def test_detects_identifiers_in_source_without_recording_the_value(self):
        for value in (b"-100" + b"0" * 10, b"test@" + b"gmail.com",
                      b"123456-client" + b".apps.googleusercontent.com",
                      b"https://host.example" + b"/personalhub-banking/api/v1"):
            with self.subTest(value_type=type(value)):
                result = issue("test.md", value)
                self.assertIsNotNone(result)
                self.assertNotIn(value.decode(), result)

    def test_schema_and_synthetic_examples_remain_allowed(self):
        self.assertIsNone(issue("schema/30.json", b"{}"))
        self.assertIsNone(issue("Example.kt", b"https://banking.invalid/personalhub-banking/api/v1"))
        self.assertIsNone(issue("README.md", b"user@example.invalid"))

    def test_journals_backups_and_personal_exports_are_private(self):
        for name in ("personalhub.sqlite-journal", "PROFILE.DB3-SHM", "x.sqlite3-mjA009",
                     "report.SqLite.tmp", "notifications.db.1", "x.phbackup", "data.bak",
                     "demo/exports/a.json", "dumps/notes.sql", "nested/backups/info",
                     "archive.zip", "personal.csv", "events.jsonl", "logs/debug", "trip.gpx",
                     "private/profile/settings.json", "card.vcf"):
            with self.subTest(name=name):
                self.assertIsNotNone(issue(name, b""))
        for signature in ("377f0682", "377f0683", "d9d505f920a163d7"):
            self.assertIsNotNone(issue("innocent.bin", bytes.fromhex(signature) + bytes(64)))
        self.assertIsNone(issue("feature/supercontacts/src/main/assets/countries-v1.csv", b"code"))
        self.assertIsNone(issue("migrations/11.sql", b"CREATE TABLE example (name TEXT);"))

    def test_index_check_never_logs_paths_or_payloads(self):
        with tempfile.TemporaryDirectory() as folder, contextlib.chdir(folder):
            with patch.dict(os.environ, {"GIT_DIR": ".git", "GIT_WORK_TREE": folder,
                                        "GIT_INDEX_FILE": str(Path(folder) / ".git/index")}):
                subprocess.run(["git", "init", "-q"], check=True)
                name = "synthetic-patient.db-journal"
                Path(name).write_bytes(b"synthetic-payload")
                subprocess.run(["git", "add", "-f", "--", name], check=True)
                Path(name).unlink()
                output = io.StringIO()
                with contextlib.redirect_stdout(output):
                    self.assertEqual(main(), 1)
                self.assertIn("entry 1", output.getvalue())
                self.assertNotIn("synthetic-", output.getvalue())
