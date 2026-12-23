"""Read back SQLite integrity, session manifests and every registered evidence hash."""
import argparse
from contextlib import closing
from pathlib import Path
import sqlite3

from history import DEFAULT_DB, digest


def verify(database, experiment=None, relocate=None):
    def evidence_path(path):
        original = Path(path)
        if relocate:
            source, restored = relocate
            return restored / original.relative_to(source)
        return original

    with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        if db.execute("PRAGMA integrity_check").fetchall() != [("ok",)]:
            raise ValueError("SQLite integrity check failed")
        if db.execute("PRAGMA foreign_key_check").fetchone():
            raise ValueError("SQLite foreign key check failed")
        sessions = db.execute("""SELECT p.run_id,r.source_path,r.source_sha256
            FROM profile_sessions p JOIN runs r ON r.id=p.run_id
            WHERE ? IS NULL OR p.experiment=?""", (experiment, experiment)).fetchall()
        if experiment and not sessions:
            raise ValueError("Experiment not found")
        evidence_count = 0
        sample_count = 0
        for run_id, manifest, manifest_hash in sessions:
            if digest(evidence_path(manifest)) != manifest_hash:
                raise ValueError(f"Manifest mismatch in QA run {run_id}")
            for path, expected, size in db.execute(
                    "SELECT path,sha256,bytes FROM profile_evidence WHERE run_id=?", (run_id,)):
                file = evidence_path(path)
                if file.stat().st_size != size or digest(file) != expected:
                    raise ValueError(f"Evidence mismatch in QA run {run_id}: {file.name}")
                evidence_count += 1
            sample_count += db.execute("SELECT count(*) FROM profile_samples WHERE run_id=?", (run_id,)).fetchone()[0]
        return dict(sessions=len(sessions), evidence=evidence_count, samples=sample_count)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db", type=Path, default=DEFAULT_DB)
    parser.add_argument("--experiment")
    parser.add_argument("--relocate", type=Path, nargs=2, metavar=("ORIGINAL", "RESTORED"))
    args = parser.parse_args()
    print(verify(args.db, args.experiment, args.relocate))
