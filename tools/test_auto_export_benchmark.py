"""Small, deterministic fixtures for the benchmark's replay and CSV reports."""

import csv
import json
from pathlib import Path
import subprocess
from runpy import run_path
import sys
import tempfile
import unittest

SCRIPTS = Path(__file__).parent / "profiling" / "auto_export"
replay_module = run_path(str(SCRIPTS / "replay.py"))
LOADS = replay_module["LOADS"]
replay = replay_module["replay"]


class AutoExportBenchmarkTest(unittest.TestCase):
    def test_deadline_bounds_the_wait_for_continuous_writes(self):
        times = list(range(0, 141, 20))
        uncapped, _ = replay(times, (30, float("inf")), 1, 100)
        capped, visible = replay(times, (30, 120), 1, 100)
        self.assertEqual(170, uncapped[0][0])
        self.assertEqual(120, capped[0][0])
        self.assertEqual(121, visible[0])
        self.assertEqual(171, visible[-1])

    def test_immediate_policy_queues_one_export_per_commit(self):
        exports, visible = replay([0, 5, 10], (0, 0), 10, 100)
        self.assertEqual([0, 10, 20], [export[0] for export in exports])
        self.assertEqual([10, 20, 20], visible)
        exports, visible = replay([950, 955], (0, 0), 20, 100)
        self.assertEqual(1, len(exports))
        self.assertEqual([None, None], visible)
        self.assertEqual(([], [None]), replay([0], None, 0, 0))

    def test_cli_writes_full_matrix_and_sample_summaries(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            events = []
            for load in LOADS:
                sample = f"5/{load}/baseline/1"
                events.append(dict(kind="baseline", sample=sample, wall_ms=1000))
                for arm in ("plain", "age"):
                    sample = f"5/{load}/{arm}/1"
                    events.append(dict(kind="phase", sample=sample, phase="snapshot", wall_ms=100, cpu_ms=50))
                    events.append(dict(kind="export", sample=sample, wall_ms=200, sqlite_bytes=500, published_bytes=500, validated=True))
            source = root / "samples.jsonl"
            source.write_text("\n".join(json.dumps(event) for event in events) + "\n")
            tables = root / "tables"
            for script in ("replay.py", "summarize.py"):
                subprocess.run([sys.executable, "-B", str(SCRIPTS / script), str(source), str(tables)], check=True)
            with (tables / "matrix-aggregate.csv").open() as stream:
                matrix = list(csv.DictReader(stream))
            with (tables / "samples.csv").open() as stream:
                samples = list(csv.DictReader(stream))
            self.assertEqual(24, len(matrix))
            self.assertEqual(9, len(samples))
            self.assertTrue(all(float(row["visible"]) == 0 for row in matrix if row["policy"] == "baseline"))


if __name__ == "__main__":
    unittest.main()
