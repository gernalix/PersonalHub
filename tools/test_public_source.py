import unittest

from check_public_source import issue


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
