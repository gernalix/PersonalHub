from contextlib import closing
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

from history import record


class HistoryTest(unittest.TestCase):
    def test_append_and_preserve(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "cycle").write_text("fixture")
            database = root / "test.db"
            manifest = root / "manifest.json"
            data = dict(status="PARTIAL", evidence=["cycle"],
                        samples=[dict(value=None, note="unavailable", phase="test", repetition=1,
                                      metric="pss", unit="KiB", tool="fixture")],
                        scenario=dict(file="cycle", name="cycle", version=1), device=dict(kind="fixture"),
                        session_id="test", experiment="test", arm="test", observed_at_utc="2000-01-01T00:00:00Z",
                        conditions={}, findings={})
            manifest.write_text(json.dumps(data))
            first = record(database, manifest)
            self.assertEqual(first, record(database, manifest))
            (root / "cycle").write_text("changed")
            with self.assertRaises(ValueError):
                record(database, manifest)
            data["session_id"] = "other"
            manifest.write_text(json.dumps(data))
            with self.assertRaises(ValueError):
                record(database, manifest)
            with closing(sqlite3.connect(database)) as db:
                self.assertEqual(db.execute("select value from profile_samples").fetchall(), [(None,)])
                self.assertEqual(db.execute("select count(*) from runs").fetchone(), (1,))
                self.assertFalse(db.execute("pragma foreign_key_check").fetchall())


if __name__ == "__main__":
    unittest.main()
