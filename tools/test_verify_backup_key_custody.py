#!/usr/bin/env python3
import contextlib
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("custody", Path(__file__).with_name("verify_backup_key_custody.py"))
custody = importlib.util.module_from_spec(spec)
spec.loader.exec_module(custody)


class RecoveryCustodyTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.identity = "AGE-" + "SECRET-KEY-1" + "Q" * 58  # Synthetic, not a usable identity.
        self.metadata = {
            "identity_sha256": hashlib.sha256(self.identity.encode()).hexdigest(),
            "recipient_sha256": "a" * 64,
            "local_reference_round_trip": True,
            "password_manager_import_verified": True,
        }
        self.write_state()

    def write_state(self):
        state = self.root / "custody.json"
        state.write_text(json.dumps(self.metadata))
        state.chmod(0o600)

    def test_verified_receipt_contains_no_private_identity_and_has_private_permissions(self):
        result = custody.verify(self.root, self.identity + "\n", "password-manager")
        receipt = self.root / "readback-receipt.json"
        self.assertTrue(result["verified"])
        self.assertEqual(0, receipt.stat().st_mode & 0o077)
        self.assertNotIn(self.identity, receipt.read_text())
        self.assertEqual("password-manager", json.loads(receipt.read_text())["source_declared_by_operator"])

    def test_wrong_input_never_overwrites_an_existing_verified_receipt_or_leaks_input(self):
        custody.verify(self.root, self.identity, "password-manager")
        before = (self.root / "readback-receipt.json").read_bytes()
        supplied = "unrelated-sensitive-value"
        with patch("sys.stdin", io.StringIO(supplied + "\n")):
            out, err = io.StringIO(), io.StringIO()
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                code = custody.main(["--state-dir", str(self.root), "--stdin"])
        self.assertEqual(1, code)
        self.assertNotIn(supplied, out.getvalue() + err.getvalue())
        self.assertEqual(before, (self.root / "readback-receipt.json").read_bytes())

    def test_noninteractive_default_refuses_to_read_or_echo_the_key(self):
        with patch("sys.stdin", io.StringIO(self.identity + "\n")) as stream:
            out, err = io.StringIO(), io.StringIO()
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                code = custody.main(["--state-dir", str(self.root)])
            self.assertEqual(0, stream.tell())
        self.assertEqual(2, code)
        self.assertNotIn(self.identity, out.getvalue() + err.getvalue())
        self.assertFalse((self.root / "readback-receipt.json").exists())

    def test_insecure_state_is_rejected_even_for_the_matching_key(self):
        (self.root / "custody.json").chmod(0o644)
        with self.assertRaises(ValueError):
            custody.verify(self.root, self.identity, "password-manager")
        self.assertFalse((self.root / "readback-receipt.json").exists())

    def test_unproven_reference_or_import_cannot_be_upgraded_to_verified_custody(self):
        for field in ("local_reference_round_trip", "password_manager_import_verified"):
            original = self.metadata[field]
            self.metadata[field] = False
            self.write_state()
            with self.assertRaises(ValueError):
                custody.verify(self.root, self.identity, "password-manager")
            self.metadata[field] = original
        self.assertFalse((self.root / "readback-receipt.json").exists())


if __name__ == "__main__":
    unittest.main()
