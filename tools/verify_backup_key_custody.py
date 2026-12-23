#!/usr/bin/env python3
"""Confirm a manually recovered key against a previously tested identity, without echo.

Operator utility, not an Android dependency or a Bitwarden requirement. It never
reads the working identity file, browser storage, clipboard or another vault item.
"""
from __future__ import annotations

import argparse
import getpass
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import sys
import tempfile


def verify(state_dir: Path, identity: str, source: str) -> dict:
    state_dir = state_dir.resolve(strict=True)
    state = state_dir / "custody.json"
    for path in (state_dir, state):
        info = path.stat()
        if info.st_uid != os.getuid() or info.st_mode & 0o077 or path.is_symlink():
            raise ValueError("Recovery state must be private and owned by this user")
    metadata = json.loads(state.read_text())
    expected = metadata.get("identity_sha256", "")
    recipient = metadata.get("recipient_sha256", "")
    if not re.fullmatch(r"[0-9a-f]{64}", expected) or not re.fullmatch(r"[0-9a-f]{64}", recipient):
        raise ValueError("Recovery state lacks verified fingerprints")
    if metadata.get("local_reference_round_trip") is not True:
        raise ValueError("The original identity has not passed its reference recovery test")
    if source == "password-manager" and metadata.get("password_manager_import_verified") is not True:
        raise ValueError("Password Manager import has not been confirmed")
    value = identity.strip()
    if not re.fullmatch(r"AGE-SECRET-KEY-1[0-9A-Z]+", value) or not hmac.compare_digest(
        hashlib.sha256(value.encode()).hexdigest(), expected
    ):
        # Never include the supplied value or its fingerprint in a failure/receipt.
        raise ValueError("Recovered identity does not match the tested recovery key")
    receipt = {
        "version": 1,
        "verified": True,
        "source_declared_by_operator": source,
        "verification": "SHA256 equality with the identity already tested by reference age",
        "recipient_sha256": recipient,
        "source_authentication": "Manual retrieval; this utility cannot authenticate the source vault",
    }
    fd, temporary = tempfile.mkstemp(prefix=".readback-", suffix=".tmp", dir=state_dir)
    try:
        with os.fdopen(fd, "w") as output:
            json.dump(receipt, output, indent=2)
            output.write("\n")
            output.flush()
            os.fsync(output.fileno())
        os.replace(temporary, state_dir / "readback-receipt.json")
    finally:
        Path(temporary).unlink(missing_ok=True)
    return receipt


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path, required=True)
    parser.add_argument("--source", choices=("password-manager", "offline-copy", "manual"), default="manual")
    parser.add_argument("--stdin", action="store_true", help="Read one line from an explicitly protected automation pipe; never an argv value")
    args = parser.parse_args(argv)
    if not args.stdin and not sys.stdin.isatty():
        print("An interactive terminal is required; no key was read.", file=sys.stderr)
        return 2
    value = ""
    try:
        value = sys.stdin.readline() if args.stdin else getpass.getpass(
            "Incolla la chiave recuperata nel terminale (non sarà mostrata): "
        )
        receipt = verify(args.state_dir, value, args.source)
        print(json.dumps({"verified": True, "source_declared_by_operator": receipt["source_declared_by_operator"]}))
        return 0
    except (ValueError, OSError, EOFError, json.JSONDecodeError):
        print("Verification failed; check the private recovery state and the recovered identity. No key was saved or displayed.", file=sys.stderr)
        return 1
    finally:
        value = ""


if __name__ == "__main__":
    raise SystemExit(main())
