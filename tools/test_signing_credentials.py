import json
import subprocess
import unittest
from unittest.mock import patch
import read_signing_credentials as signing
import deliver_personalhub_apk as delivery


class CredentialBoundaryTest(unittest.TestCase):
    def test_signing_vault_failure_has_no_local_fallback_or_secret_diagnostic(self):
        with patch.object(signing.subprocess, "run", return_value=subprocess.CompletedProcess([], 1, "secret", "secret")) as call:
            with self.assertRaisesRegex(RuntimeError, "^signing_vault_unavailable$"):
                signing.read_signing()
        command = call.call_args.args[0]
        self.assertTrue(command[0].endswith("/.local/bin/op-credential"))
        self.assertIn("FEDORA_ANDROID_SIGNING_ENV", command)
        self.assertNotIn("secret", str(command))
        self.assertEqual(command.count("--var"), 4)

    def test_play_uses_dedicated_reference_without_private_fallback(self):
        values = {name: "test-only" for name in signing.FIELDS}
        with patch.object(signing.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, json.dumps(values), "")) as call:
            self.assertEqual(values, signing.read_signing(play=True))
        command = call.call_args.args[0]
        self.assertIn("FEDORA_ANDROID_PLAY_SIGNING_ENV", command)
        self.assertNotIn("FEDORA_ANDROID_SIGNING_ENV", command)

    def test_signing_rejects_partial_payload(self):
        with patch.object(signing.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, "{}", "")):
            with self.assertRaisesRegex(RuntimeError, "signing_fields_incomplete"):
                signing.read_signing()

    def test_signing_scrubs_inherited_fields_and_redacts_parse_failures(self):
        inherited = {name: "stale" for name in (*signing.FIELDS, "OP_SERVICE_ACCOUNT_TOKEN",
                                                "OP_SESSION_example", "BW_SESSION", "BWS_ACCESS_TOKEN")}
        with patch.dict(signing.os.environ, inherited), patch.object(
            signing.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, "private-invalid", "")
        ) as call:
            with self.assertRaisesRegex(RuntimeError, "^signing_fields_incomplete$"):
                signing.read_signing()
            self.assertFalse(inherited.keys() & call.call_args.kwargs["env"].keys())
            self.assertEqual(call.call_args.kwargs["stdin"], subprocess.DEVNULL)
            self.assertNotIn("ANDROID_PLAY_STORE_BACKUP_BASE64", call.call_args.args[0])

    def test_delivery_retrieves_fresh_token_and_discards_inherited_auth(self):
        with patch.dict(delivery.os.environ, {"GH_TOKEN": "stale", "GITHUB_TOKEN": "stale", "BWS_ACCESS_TOKEN": "bootstrap", "GH_DEBUG": "api",
                                              "OP_SERVICE_ACCOUNT_TOKEN": "bootstrap", "OP_SESSION_example": "session"}):
            command, environment = delivery._command(["gh", "repo", "view"])
        for name in ("GH_TOKEN", "GITHUB_TOKEN", "BWS_ACCESS_TOKEN", "GH_DEBUG", "OP_SERVICE_ACCOUNT_TOKEN", "OP_SESSION_example"):
            self.assertNotIn(name, environment)
        self.assertTrue(command[0].endswith("/.local/bin/op-credential"))
        self.assertIn("GH_TOKEN=GITHUB_TOKEN", command)
        self.assertEqual(command[-3:], ["/usr/bin/gh", "repo", "view"])
        self.assertNotIn("stale", str(command))

    def test_git_revision_does_not_acquire_application_token(self):
        command, _ = delivery._command(["git", "rev-parse", "HEAD"])
        self.assertEqual(command, ["git", "rev-parse", "HEAD"])


if __name__ == "__main__":
    unittest.main()
