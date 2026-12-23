#!/usr/bin/env python3
"""Linux reference for file-backed WAL and age, independent of Android and SAF."""
import argparse
from contextlib import closing, contextmanager
import hashlib
import json
import os
from pathlib import Path
import random
import resource
import shutil
import sqlite3
from statistics import mean
import subprocess
import tempfile
import threading
import time

from replay import LOADS

BUFFER = 1024 * 1024
CADENCE = dict(zip(LOADS, (1.0, .25, .05)))


def connect(path):
    db = sqlite3.connect(path)
    db.execute("PRAGMA foreign_keys=ON")
    return db


def query(db, sql):
    return db.execute(sql).fetchone()[0]


def sync_copy(source, destination):
    with source.open("rb") as src, destination.open("wb") as dst:
        shutil.copyfileobj(src, dst, BUFFER)
        dst.flush()
        os.fsync(dst.fileno())


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def validate(path):
    with closing(connect(path)) as db:
        assert query(db, "PRAGMA integrity_check") == "ok"
        assert not db.execute("PRAGMA foreign_key_check").fetchall()
        count, last = db.execute("SELECT count(*), coalesce(max(id), 0) FROM quick_event_entries").fetchone()
        assert count == last
        return last


def age_io(argv, source, target):
    with source.open("rb") as src, target.open("wb") as dst:
        subprocess.run(argv, stdin=src, stdout=dst, check=True)
        dst.flush()
        os.fsync(dst.fileno())


def io_counters():
    return {key: int(value) for key, value in
            (line.split(":") for line in Path("/proc/thread-self/io").read_text().splitlines())}


def children():
    ru = resource.getrusage(resource.RUSAGE_CHILDREN)
    return ru.ru_utime + ru.ru_stime, ru.ru_inblock * 512, ru.ru_oublock * 512


class Benchmark:
    def __init__(self, path, age, key, recipient, output):
        self.path, self.age, self.key, self.recipient = path, age, key, recipient
        self.output = output
        self.db = path / "live.db"
        self.lock = threading.Lock()
        self.photos = 0

    def record(self, kind, **fields):
        print(json.dumps(dict(kind=kind, **fields), separators=(",", ":")), file=self.output, flush=True)

    @contextmanager
    def phase(self, sample, name, logical_bytes=None):
        io = io_counters()
        cpu, child_read, child_write = children()
        thread_cpu = time.thread_time_ns()
        start = time.monotonic_ns()
        yield
        wall = (time.monotonic_ns() - start) / 1e6
        thread_ms = (time.thread_time_ns() - thread_cpu) / 1e6
        after_cpu, after_read, after_write = children()
        current_io = io_counters()
        change = {key: current_io[key] - io[key] for key in ("rchar", "wchar", "read_bytes", "write_bytes")}
        # Child logical streaming volumes are known from the input/output files.
        if logical_bytes:
            change["rchar"], change["wchar"] = logical_bytes()
        change["read_bytes"] += after_read - child_read
        change["write_bytes"] += after_write - child_write
        self.record("phase", sample=sample, phase=name, wall_ms=wall,
                    cpu_ms=thread_ms + (after_cpu - cpu) * 1000, **change)

    def seed(self, size):
        rng = random.Random(71000 + size)
        with closing(connect(self.db)) as db:
            db.executescript("""
                PRAGMA journal_mode=WAL;
                CREATE TABLE IF NOT EXISTS contacts (id INTEGER PRIMARY KEY, updated_at INTEGER);
                CREATE TABLE IF NOT EXISTS people_photos (
                    id INTEGER PRIMARY KEY REFERENCES contacts(id), bytes BLOB, sha256 TEXT);
                CREATE TABLE IF NOT EXISTS sessions (id INTEGER PRIMARY KEY, start_ms INTEGER, end_ms INTEGER);
                CREATE TABLE IF NOT EXISTS quick_event_entries (id INTEGER PRIMARY KEY, created_at INTEGER);
            """)
            page_size = query(db, "PRAGMA page_size")
            while query(db, "PRAGMA page_count") * page_size < size * 1_000_000:
                with db:
                    for _ in range(4):
                        self.photos += 1
                        photo = rng.randbytes(BUFFER // 2)
                        db.execute("INSERT INTO contacts VALUES (?, 1)", (-self.photos,))
                        db.execute("INSERT INTO people_photos VALUES (?, ?, ?)",
                                   (-self.photos, photo, hashlib.sha256(photo).hexdigest()))
            assert query(db, "PRAGMA wal_checkpoint(TRUNCATE)") == 0
        self.record("fixture", target_mb=size, bytes=self.db.stat().st_size, photos=self.photos)

    def writer(self, stop, initial, gap, commits, failures):
        try:
            with closing(connect(self.db)) as db:
                last = query(db, "SELECT coalesce(max(id),0) FROM quick_event_entries")
                while not stop.is_set():
                    started = time.monotonic_ns()
                    last += 1
                    with self.lock:
                        with db:
                            if last % 3 == 1:
                                db.execute("INSERT INTO sessions VALUES (?, ?, ?)", (last, last - 1, last))
                            else:
                                db.execute("UPDATE contacts SET updated_at=? WHERE id=-1", (last,))
                            db.execute("INSERT INTO quick_event_entries VALUES (?, ?)", (last, last))
                        done = time.monotonic_ns()
                    commits.append((last, started, done))
                    initial.set()
                    stop.wait(gap)
        except Exception as error:
            failures.append(error)
            initial.set()

    def export(self, sample, encrypted):
        snapshot, stage, target, readback, plaintext = (
            self.path / name for name in ("snapshot.db", "canonical.tmp", "canonical.data", "readback", "restored.db"))
        export_begin = time.monotonic_ns()
        try:
            with self.phase(sample, "snapshot"):
                with self.lock, closing(connect(self.db)) as db:
                    assert query(db, "PRAGMA wal_checkpoint(TRUNCATE)") == 0
                    sync_copy(self.db, snapshot)
                    with closing(connect(snapshot)) as detached:
                        assert query(detached, "PRAGMA journal_mode=DELETE") == "delete"
                    last = validate(snapshot)
            snapshot_end = time.monotonic_ns()
            if encrypted:
                protected = self.path / "protected.age"
                with self.phase(sample, "encrypt", lambda: (snapshot.stat().st_size, protected.stat().st_size)):
                    age_io([self.age, "-e", "-r", self.recipient], snapshot, protected)
            else:
                protected = snapshot
            with self.phase(sample, "hash_source"):
                expected = digest(protected)
            with self.phase(sample, "host_write"):
                sync_copy(protected, stage)
            with self.phase(sample, "verify_staged"):
                assert digest(stage) == expected
            with self.phase(sample, "host_rename"):
                stage.replace(target)
            with self.phase(sample, "verify_canonical_bytes"):
                sync_copy(target, readback)
            with self.phase(sample, "verify_canonical_hash"):
                assert digest(readback) == expected
            if encrypted:
                with self.phase(sample, "verify_decrypt", lambda: (readback.stat().st_size, plaintext.stat().st_size)):
                    age_io([self.age, "-d", "-i", str(self.key)], readback, plaintext)
            else:
                plaintext = readback
            with self.phase(sample, "verify_sqlite"):
                assert validate(plaintext) == last
            published = time.monotonic_ns()
            return dict(wall_ms=(published - export_begin) / 1e6, begin_ns=export_begin,
                        snapshot_end_ns=snapshot_end, published_ns=published, last_commit=last,
                        sqlite_bytes=snapshot.stat().st_size, published_bytes=target.stat().st_size, validated=True)
        finally:
            for name in ("snapshot.db", "canonical.tmp", "canonical.data", "readback", "restored.db", "protected.age"):
                (self.path / name).unlink(missing_ok=True)

    def measure(self, size, load, arm, rep):
        sample = f"{size}/{load}/{arm}/{rep}"
        stop, initial, rss_stop = threading.Event(), threading.Event(), threading.Event()
        commits, failures, rss = [], [], []

        def observe():
            while True:
                values = Path("/proc/self/statm").read_text().split()
                rss.append(int(values[1]) * os.sysconf("SC_PAGE_SIZE") // 1024)
                if rss_stop.wait(.05):
                    break

        writer = threading.Thread(target=self.writer, args=(stop, initial, CADENCE[load], commits, failures))
        observer = threading.Thread(target=observe)
        writer.start()
        observer.start()
        try:
            assert initial.wait(20)
            begin = time.monotonic_ns()
            result = None
            if arm == "baseline":
                time.sleep(2)
            else:
                result = self.export(sample, arm == "age")
            end = time.monotonic_ns()
        finally:
            stop.set()
            rss_stop.set()
            writer.join()
            observer.join()
        if failures:
            raise failures[0]
        memory = dict(mean_rss_kib=mean(rss), peak_rss_kib=max(rss), rss_samples=len(rss),
                      child_rss_highwater_kib=resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss)
        if result is None:
            self.record("baseline", sample=sample, wall_ms=(end - begin) / 1e6, **memory)
        else:
            self.record("export", sample=sample, **result, **memory)
        for id_, started, done in commits:
            visible = result["published_ns"] if result and id_ <= result["last_commit"] else None
            self.record("commit", sample=sample, id=id_, started_ns=started, committed_ns=done,
                        db_ms=(done - started) / 1e6, during_export=bool(result and begin <= started <= end),
                        during_snapshot=bool(result and begin <= started <= result["snapshot_end_ns"]),
                        visible_ns=visible)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--age", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--work-dir", required=True, type=Path)
    parser.add_argument("--sizes", nargs="+", type=int, default=[50, 150, 500])
    parser.add_argument("--repetitions", type=int, default=3)
    args = parser.parse_args()
    args.work_dir.mkdir(parents=True, exist_ok=True)
    age = args.age.resolve()
    with tempfile.TemporaryDirectory(dir=args.work_dir) as folder, args.output.open("x") as output:
        path = Path(folder)
        key = path / "test.key"
        subprocess.run([age.with_name("age-keygen"), "-pq", "-o", key],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True)
        recipient = subprocess.check_output([age.with_name("age-keygen"), "-y", key], text=True).strip()
        assert recipient.startswith("age1pq1")
        benchmark = Benchmark(path, age, key, recipient, output)
        benchmark.record("environment", sqlite=sqlite3.sqlite_version, machine=os.uname().machine,
                         age=subprocess.check_output([age, "--version"], text=True).strip(),
                         provider="posix")
        for size in sorted(args.sizes):
            benchmark.seed(size)
            for rep in range(1, args.repetitions + 1):
                for load in random.Random(7100 + size + rep).sample(LOADS, k=len(LOADS)):
                    arms = ("plain", "age", "baseline")
                    for arm in random.Random(f"{size}/{load}/{rep}").sample(arms, k=len(arms)):
                        benchmark.measure(size, load, arm, rep)


if __name__ == "__main__":
    main()
