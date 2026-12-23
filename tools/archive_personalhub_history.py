#!/usr/bin/env python3
"""Preserve signed legacy history in a new private, coherent SQLite copy.

Offline operator tool: no device, network, Git mutation or transport retirement.
The original database remains unchanged. Existing index rows/Undo markers are
preserved; missing signed events are indexed for local search and browsing.
"""
from __future__ import annotations

import argparse
import base64
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import subprocess
import tempfile

from migrate_personalhub_v21_to_v23 import digest, snapshot, validate

EVENTS = "hub_history_archived_events"
OBJECTS = "hub_history_archived_objects"


def canonical(event: dict) -> bytes:
    return json.dumps(event, sort_keys=True, separators=(",", ":"), ensure_ascii=False, allow_nan=False).encode("utf-8")


def projection(row: dict | None, changed: list[str]) -> str | None:
    if row is None:
        return None
    wanted = set(changed) | {"name", "nickname", "title", "label"}
    def allowed(key):
        return (key not in {"id", "uuid", "source", "source_app", "version", "metadata"}
                and not key.endswith(("_id", "_uuid", "_json", "_at", "_ms"))
                and not any(part in key for part in ("hash", "payload", "cursor")))
    values = {key: value for key, value in row.items() if key in wanted and allowed(key)
              and (isinstance(value, (int, float, bool)) or
                   isinstance(value, str) and len(value.encode("utf-16-le")) // 2 <= 240)}
    return canonical(values).decode()


def index_digest(db: sqlite3.Connection, ids: set[str]) -> str:
    result = hashlib.sha256()
    for row in db.execute("SELECT id,* FROM hub_git_history_index ORDER BY id"):
        if row[0] in ids:
            result.update(repr(row).encode("utf-8", "backslashreplace"))
    return result.hexdigest()


def parse(data: bytes):
    def pairs(values):
        result = {}
        for key, value in values:
            if key in result:
                raise ValueError("Duplicate JSON property")
            result[key] = value
        return result

    def invalid(_):
        raise ValueError("Non-finite JSON number")
    return json.loads(data, object_pairs_hook=pairs, parse_constant=invalid)


class Mirror:
    def __init__(self, repository: Path, revision: str):
        if not re.fullmatch(r"[a-f0-9]{40}", revision):
            raise ValueError("An explicit full captured commit is required")
        self.prefix = ["git", "--no-replace-objects", "--git-dir=" + str(repository.resolve())]
        resolved = self.git("rev-parse", "--verify", revision + "^{commit}").decode().strip()
        if resolved != revision:
            raise ValueError("Captured commit mismatch")
        self.entries = {}
        for entry in self.git("ls-tree", "-rz", "--full-tree", revision).split(b"\0"):
            if entry:
                meta, path = entry.split(b"\t", 1)
                mode, kind, oid = meta.split()
                if kind == b"blob" and mode in (b"100644", b"100755"):
                    self.entries[path.decode("utf-8")] = oid.decode()
        self.reader = subprocess.Popen(self.prefix + ["cat-file", "--batch"], stdin=subprocess.PIPE,
                                       stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)

    def git(self, *args):
        return subprocess.check_output(self.prefix + list(args), stderr=subprocess.DEVNULL)

    def read(self, path: str) -> bytes:
        oid = self.entries.get(path)
        if oid is None:
            raise ValueError("Required history component missing")
        self.reader.stdin.write((oid + "\n").encode())
        self.reader.stdin.flush()
        header = self.reader.stdout.readline().split()
        if len(header) != 3 or header[:2] != [oid.encode(), b"blob"]:
            raise ValueError("Invalid Git object response")
        size = int(header[2])
        if not 0 <= size <= 256 * 1024 * 1024:
            raise ValueError("History component exceeds import bound")
        data = self.reader.stdout.read(size)
        if len(data) != size or self.reader.stdout.read(1) != b"\n":
            raise ValueError("Truncated Git object")
        return data

    def close(self):
        self.reader.stdin.close()
        try:
            self.reader.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self.reader.kill()
            self.reader.wait()
        self.reader.stdout.close()


def verified_events(mirror: Mirror):
    # Existing host dependency only; no new Android cryptography implementation.
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.serialization import load_der_public_key
    paths = sorted(p for p in mirror.entries if p.startswith("history/") and p.endswith(".jsonl"))
    if not paths:
        raise ValueError("No historical batches at captured commit")
    for path in paths:
        data = mirror.read(path)
        document = parse(mirror.read(path + ".sig.json"))
        if (document.get("format_version") != 1 or document.get("algorithm") != "SHA256withECDSA"
                or document.get("payload_sha256") != hashlib.sha256(data).hexdigest()):
            raise ValueError("History signature metadata mismatch")
        public = base64.b64decode(document["public_key_spki_base64"], validate=True)
        load_der_public_key(public).verify(base64.b64decode(document["signature_base64"], validate=True),
                                          data, ec.ECDSA(hashes.SHA256()))
        yield path, [parse(line) for line in data.splitlines() if line.strip()]


def materialize(source: Path, output: Path, repository: Path, revision: str) -> dict:
    source, output, repository = source.resolve(), output.resolve(), repository.resolve()
    receipt = Path(str(output) + ".validation.json")
    if (not source.is_file() or source == output or output.exists() or receipt.exists()
            or output.is_relative_to(repository)):
        raise ValueError("Missing source, overlapping paths or existing destination")
    parent = output.parent.stat()
    if parent.st_uid != os.getuid() or parent.st_mode & 0o077:
        raise ValueError("Output requires an existing owner-only directory")
    inside = subprocess.run(["git", "-C", str(output.parent), "rev-parse", "--is-inside-work-tree"],
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=False)
    if inside.returncode == 0 and inside.stdout.strip() == b"true":
        raise ValueError("Personal history output must remain outside source Git")
    mirror = Mirror(repository, revision)
    try:
        with tempfile.TemporaryDirectory(prefix=".ph-history-", dir=output.parent) as directory:
            stage = Path(directory) / "preserved.db"
            with closing(sqlite3.connect(source.as_uri() + "?mode=ro", uri=True)) as original, closing(sqlite3.connect(stage)) as db:
                original.backup(db)
                os.chmod(stage, 0o600)
                validate(db, 28)
                before = snapshot(db)
                indexed_metadata = {
                    row[0]: row[1:] for row in db.execute(
                        "SELECT id,occurred_at,table_name,upper(operation),row_key,group_id FROM hub_git_history_index")
                }
                original_index_digest = index_digest(db, set(indexed_metadata))
                db.execute("PRAGMA journal_mode=DELETE")
                db.execute(f"CREATE TABLE IF NOT EXISTS {EVENTS}(event_id TEXT PRIMARY KEY NOT NULL,payload BLOB NOT NULL,sha256 TEXT NOT NULL)")
                db.execute(f"CREATE TABLE IF NOT EXISTS {OBJECTS}(sha256 TEXT PRIMARY KEY NOT NULL,payload BLOB NOT NULL)")
                seen, referenced, newly_indexed = set(), set(), set()
                batches = added = duplicates = objects_added = index_added = 0
                with db:
                    for batch_path, events in verified_events(mirror):
                        batches += 1
                        for event in events:
                            if event.get("format_version") != 1 or not isinstance(event.get("event_id"), str) or not event["event_id"]:
                                raise ValueError("Unsupported historical event")
                            event_id = event["event_id"]
                            metadata = (event.get("timestamp_ms"), event.get("table"),
                                        str(event.get("operation")).upper(), event.get("row_key"), event.get("group_id"))
                            if event_id in indexed_metadata and indexed_metadata[event_id] != metadata:
                                raise ValueError("Historical payload differs from existing index identity")
                            data = canonical(event)
                            old = db.execute(f"SELECT payload,sha256 FROM {EVENTS} WHERE event_id=?", (event_id,)).fetchone()
                            if old:
                                if hashlib.sha256(old[0]).hexdigest() != old[1] or canonical(parse(old[0])) != data:
                                    raise ValueError("Conflicting or corrupt archived event")
                                duplicates += 1
                            else:
                                db.execute(f"INSERT INTO {EVENTS} VALUES(?,?,?)", (event_id, data, hashlib.sha256(data).hexdigest()))
                                added += 1
                            seen.add(event_id)
                            for side in ("before", "after"):
                                row = event.get(side)
                                if row is not None and not isinstance(row, dict):
                                    raise ValueError("Invalid historical row payload")
                                for value in (row or {}).values():
                                    if not isinstance(value, dict) or "$object" not in value:
                                        continue
                                    sha = value["$object"]
                                    if not isinstance(sha, str) or not re.fullmatch(r"[a-f0-9]{64}", sha):
                                        raise ValueError("Invalid historical object hash")
                                    path = f"objects/sha256/{sha[:2]}/{sha}.bin"
                                    if value.get("path") != path:
                                        raise ValueError("Invalid historical object path")
                                    existing = db.execute(f"SELECT payload FROM {OBJECTS} WHERE sha256=?", (sha,)).fetchone()
                                    payload = existing[0] if existing else mirror.read(path)
                                    if len(payload) != value.get("size") or hashlib.sha256(payload).hexdigest() != sha:
                                        raise ValueError("Historical object integrity mismatch")
                                    if not existing:
                                        db.execute(f"INSERT INTO {OBJECTS} VALUES(?,?)", (sha, payload))
                                        objects_added += 1
                                    referenced.add(sha)
                            if event_id not in indexed_metadata and event_id not in newly_indexed:
                                changed = event.get("changed_columns", [])
                                if not isinstance(changed, list) or any(not isinstance(column, str) for column in changed):
                                    raise ValueError("Invalid changed columns")
                                # Existing rows, especially reverted_by and source metadata, are
                                # never replaced. Other constraints must fail, never silently skip.
                                db.execute("""INSERT INTO hub_git_history_index(
                                    id,occurred_at,author,source,reason,group_id,table_name,operation,row_key,
                                    changed_columns,history_path,commit_sha,reverted_by,display_before,display_after)
                                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,NULL,?,?)""",
                                    (event_id, event["timestamp_ms"], event.get("author", "unknown"),
                                     event.get("source", "unknown"), event.get("reason"), event.get("group_id"),
                                     event["table"], event["operation"].upper(), event["row_key"], ",".join(changed),
                                     batch_path, revision, projection(event.get("before"), changed), projection(event.get("after"), changed)))
                                index_added += 1
                                newly_indexed.add(event_id)
                    missing = db.execute(f"SELECT count(*) FROM hub_git_history_index i WHERE NOT EXISTS (SELECT 1 FROM {EVENTS} a WHERE a.event_id=i.id)").fetchone()[0]
                    if missing:
                        raise ValueError("Indexed events still lack recoverable payloads")
                    for event_id, payload, sha in db.execute(f"SELECT event_id,payload,sha256 FROM {EVENTS}"):
                        event = parse(payload)
                        if (hashlib.sha256(payload).hexdigest() != sha or event.get("event_id") != event_id
                                or event.get("format_version") != 1):
                            raise ValueError("Existing archived event failed integrity validation")
                    if added or objects_added or index_added:
                        db.execute("UPDATE hub_generation SET generation=generation+1 WHERE id=1")
                after = snapshot(db)
                for table, values in before.items():
                    git_fts = "hub_history_fts_hub_git_history_index"
                    if (table not in {EVENTS, OBJECTS, "hub_generation", "hub_git_history_index"}
                            and not (table == git_fts or table.startswith(git_fts + "_")) and after.get(table) != values):
                        raise ValueError("Unrelated database content changed")
                if index_digest(db, set(indexed_metadata)) != original_index_digest:
                    raise ValueError("Existing history index rows changed")
                validate(db, 28)
                indexed = db.execute("SELECT count(*) FROM hub_git_history_index").fetchone()[0]
                unindexed = db.execute(f"SELECT count(*) FROM {EVENTS} a WHERE NOT EXISTS (SELECT 1 FROM hub_git_history_index i WHERE i.id=a.event_id)").fetchone()[0]
            report = dict(status="PASS_OFFLINE_COPY", captured_commit=revision, verified_batches=batches,
                          captured_unique_events=len(seen), added_events=added, repeated_occurrences=duplicates,
                          referenced_objects=len(referenced), added_objects=objects_added, indexed_events=indexed,
                          indexed_events_before=len(indexed_metadata), indexed_events_added=index_added,
                          existing_index_rows_preserved=True,
                          indexed_events_without_payload=0, archived_events_not_indexed=unindexed,
                          browsing_coverage_complete=unindexed == 0, original_database_modified=False,
                          unrelated_content_preserved=True, device_migrated=False, transport_retired=False,
                          signature_scope="integrity under embedded keys; device origin not independently authenticated",
                          output_sha256=digest(stage))
            proof = Path(directory) / "validation.json"
            proof.write_text(json.dumps(report, indent=2) + "\n")
            proof.chmod(0o600)
            for path in (stage, proof):
                with path.open("rb") as stream:
                    os.fsync(stream.fileno())
            os.link(stage, output)  # Atomic no-overwrite publication on the same filesystem.
            try:
                os.link(proof, receipt)
            except BaseException:
                output.unlink()
                raise
            fd = os.open(output.parent, os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(fd)
            finally:
                os.close(fd)
            return report
    finally:
        mirror.close()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--database", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--repository", required=True, type=Path)
    parser.add_argument("--revision", required=True)
    args = parser.parse_args()
    try:
        print(json.dumps(materialize(args.database, args.output, args.repository, args.revision)))
        return 0
    except Exception as error:
        # Do not expose event content, SQL values or arbitrary repository error text.
        print(json.dumps({"status": "FAILED", "error_type": type(error).__name__}))
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
