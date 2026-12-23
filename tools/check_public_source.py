#!/usr/bin/env python3
"""Check the exact Git index without printing matched values or reading ignored files."""
from __future__ import annotations

from pathlib import PurePosixPath
import re
import subprocess


PRIVATE_SUFFIXES = (
    ".apk", ".aab", ".apks", ".wal", ".shm", ".journal", ".backup", ".bak",
    ".dump", ".jsonl", ".ndjson", ".vcf", ".gpx", ".kml", ".kmz",
    ".zip", ".7z", ".tar", ".gz", ".xz", ".zst", ".tgz", ".bz2", ".age",
    ".pfx", ".p12", ".pem", ".key", ".jks", ".keystore",
    ".phbackup.age", ".phbackup.zip", ".log", ".hprof", ".perfetto-trace", ".pftrace",
)
# Include rollback/master journals, numbered copies and compressed sidecars.
SQLITE_NAME = re.compile(r"\.(?:db[23]?|sqlite[23]?|sqlitedb|s3db|phbackup)(?:[.~-]|$)")
PRIVATE_DIRECTORIES = {"backups", "exports", "snapshots", "dumps", "private", "logs", "secrets"}
PUBLIC_CSV = "feature/supercontacts/src/main/assets/countries-v1.csv"
PRIVATE_NAMES = {"local.properties", "secrets.properties", "google-services.json",
                 "telegram-channel-id", "banking-host", ".env"}
PRIVATE_PREFIXES = ("audit/", "trace-input/", ".megavault/", "operations/evidence/", "operations/task-state/", "docs/qa/")
TEXT_RULES = {
    "pinned Telegram destination": re.compile(rb"(?<!\d)-100\d{9,12}(?!\d)"),
    "personal email": re.compile(rb"[\w.+-]+@(?:gmail|hotmail|icloud|outlook|yahoo|protonmail)\.[a-z]{2,5}\b", re.I),
    "personal Google client ID": re.compile(rb"\d{5,}-[\w-]+\.apps\.googleusercontent\.com"),
    "private banking address": re.compile(rb"https://[a-z0-9.-]+(?<!\.invalid)/personalhub-banking/api/", re.I),
}


def issue(name: str, data: bytes) -> str | None:
    path = PurePosixPath(name.lower())
    if (path.name in PRIVATE_NAMES or path.name.startswith(".env.")
            or SQLITE_NAME.search(path.name) or PRIVATE_DIRECTORIES.intersection(path.parts[:-1])
            or (path.suffix == ".csv" and name != PUBLIC_CSV)
            or path.name.endswith(PRIVATE_SUFFIXES) or str(path).startswith(PRIVATE_PREFIXES)):
        return "private file type or directory"
    if data.startswith(b"SQLite format 3\x00"):
        return "SQLite database"
    if data.startswith((b"\x37\x7f\x06\x82", b"\x37\x7f\x06\x83",
                        b"\xd9\xd5\x05\xf9\x20\xa1\x63\xd7")):
        return "SQLite write-ahead log or rollback journal"
    if b"\x00" not in data[:4096]:
        for reason, pattern in TEXT_RULES.items():
            if pattern.search(data):
                return reason
    return None


def main() -> int:
    entries = subprocess.check_output(["git", "ls-files", "--stage", "-z"]).split(b"\0")
    count = errors = 0
    with subprocess.Popen(["git", "cat-file", "--batch"], stdin=subprocess.PIPE, stdout=subprocess.PIPE) as git:
        for entry in filter(None, entries):
            attr, raw_name = entry.split(b"\t", 1)
            mode, oid, stage = attr.split()
            name = raw_name.decode("utf-8", "surrogateescape")
            count += 1
            if mode not in (b"100644", b"100755") or stage != b"0":
                reason = "unexpected link, submodule or merge conflict"
            else:
                git.stdin.write(oid + b"\n")
                git.stdin.flush()
                found, kind, size = git.stdout.readline().split()
                if found != oid or kind != b"blob":
                    raise ValueError("Git index object unavailable")
                blob = git.stdout.read(int(size))
                if len(blob) != int(size) or git.stdout.read(1) != b"\n":
                    raise ValueError("Incomplete Git object")
                reason = issue(name, blob)
            if reason:
                # Even paths may contain a private identity. Match this ordinal locally
                # against git ls-files --stage -z, without sending the path to CI.
                print(f"Review staged entry {count} ({reason})")
                errors += 1
        git.stdin.close()
        if git.wait():
            raise RuntimeError("Git object inspection failed")
    print(f"Public source inspection checked {count} files, flagged {errors}")
    return 1 if errors or not count else 0


if __name__ == "__main__":
    raise SystemExit(main())
