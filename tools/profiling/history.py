"""Append an artifact-backed profiling manifest to the existing PersonalHub QA history."""
import argparse
from contextlib import closing
import hashlib
import json
import math
import os
from pathlib import Path
import sqlite3
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from android_test_history import DEFAULT_DB, SCHEMA, digest, utc


def record(db_path, manifest):
    manifest = manifest.resolve(strict=True)
    data = json.loads(manifest.read_bytes())
    base = manifest.parent
    if data["status"] not in {"MEASURED", "PARTIAL", "FAILED", "INCONCLUSIVE"}:
        raise ValueError("Unsupported profiling result")
    paths = {}
    for name in data["evidence"]:
        path = (base / name).resolve(strict=True)
        if not path.is_relative_to(base) or not path.is_file():
            raise ValueError("Evidence must be a file inside the manifest directory")
        paths[name] = (str(path), digest(path), path.stat().st_size)
    samples = []
    for ordinal, item in enumerate(data["samples"]):
        value = item["value"]
        if value is not None and (type(value) not in (int, float) or not math.isfinite(value)):
            raise ValueError("A sample must be numeric or null")
        evidence = item.get("evidence")
        if value is None and not item.get("note"):
            raise ValueError("Missing values require an explanation")
        if value is not None and evidence is None:
            raise ValueError("Measured values require evidence")
        samples.append((ordinal, item["phase"], item["repetition"], item["metric"],
                        value, item["unit"], item["tool"], paths[evidence][0] if evidence else None,
                        item.get("note")))
    scenario = data["scenario"]
    definition = (base / scenario["file"]).resolve(strict=True)
    if scenario["file"] not in paths:
        raise ValueError("Include the frozen scenario as evidence")
    content = definition.read_text()
    scenario_hash = paths[scenario["file"]][1]
    source_hash = digest(manifest)
    fingerprint = hashlib.sha256(json.dumps([source_hash, sorted(paths.items())]).encode()).hexdigest()
    db_path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    fd = os.open(db_path, os.O_CREAT | os.O_WRONLY, 0o600)
    os.close(fd)
    with closing(sqlite3.connect(db_path, timeout=20)) as db, db:
        db.execute("PRAGMA foreign_keys=ON")
        if db.execute("PRAGMA user_version").fetchone()[0] not in (0, 1):
            raise ValueError("Unsupported QA history database version")
        migration = Path(__file__).with_name("001.sql").read_text()
        db.executescript("BEGIN IMMEDIATE;\n" + SCHEMA + migration + "\nPRAGMA user_version=1;")
        previous = db.execute("""SELECT p.run_id, r.fingerprint FROM profile_sessions p
            JOIN runs r ON r.id=p.run_id WHERE p.session_id=?""", (data["session_id"],)).fetchone()
        if previous:
            if previous[1] != fingerprint:
                raise ValueError("Session already exists with different evidence")
            return previous[0]
        key = scenario["name"], scenario["version"]
        db.execute("INSERT INTO profile_scenarios VALUES(?,?,?,?) ON CONFLICT(name,version) DO NOTHING",
                   (*key, content, scenario_hash))
        if db.execute("SELECT sha256 FROM profile_scenarios WHERE name=? AND version=?", key).fetchone()[0] != scenario_hash:
            raise ValueError("Scenario definition changed; increment its version")
        device = data["device"]
        run_id = db.execute("""INSERT INTO runs(fingerprint,observed_at_utc,imported_at_utc,category,status,
            device_kind,device_model,android_api,app_id,app_version,variant,apk_sha256,source_path,source_sha256,context_json)
            VALUES(?,?,?,'profiling',?,?,?,?,?,?,?,?,?,?,?)""",
            (fingerprint, data["observed_at_utc"], utc(), data["status"], device["kind"], device.get("model"),
             device.get("api"), data.get("app_id"), data.get("app_version"), data.get("variant"), data.get("apk_sha256"),
             str(manifest), source_hash, json.dumps(data.get("context", {})))).lastrowid
        db.execute("INSERT INTO profile_sessions VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                   (run_id, data["session_id"], data["experiment"], data["arm"], *key, data.get("reference_commit"),
                    data.get("apk_commit"), device.get("android"), data.get("model"), data.get("reasoning"),
                    data.get("skill"), data.get("skill_revision"), json.dumps(data["conditions"]), json.dumps(data["findings"])))
        db.executemany("INSERT INTO profile_evidence VALUES(?,?,?,?)", [(run_id, *row) for row in paths.values()])
        db.executemany("INSERT INTO profile_samples VALUES(?,?,?,?,?,?,?,?,?,?)", [(run_id, *s) for s in samples])
        return run_id


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("--db", type=Path, default=DEFAULT_DB)
    args = parser.parse_args()
    print(record(args.db, args.manifest))
