from pathlib import Path
from contextlib import closing, redirect_stdout, redirect_stderr
import io
import json
import os
import sqlite3
import sys
import tempfile
import unittest
from unittest.mock import patch

import android_test_history as history


SUCCESS = """INSTRUMENTATION_STATUS: class=Example
INSTRUMENTATION_STATUS: test=liveFlow
INSTRUMENTATION_STATUS_CODE: 1
INSTRUMENTATION_STATUS: class=Example
INSTRUMENTATION_STATUS: test=liveFlow
INSTRUMENTATION_STATUS_CODE: 0
OK (1 test)
INSTRUMENTATION_CODE: -1
"""


class TestHistoryTests(unittest.TestCase):
    def test_host_runner_refuses_device_context_before_launch(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with patch.object(history.subprocess, "Popen") as launch:
                with self.assertRaises(ValueError):
                    history.run_junit(["unused"], [root / "report.xml"], root / "run.log",
                                      root / "history.db", {"device_kind": "pixel"})
                launch.assert_not_called()
            self.assertFalse((root / "run.log").exists())

    def test_cli_run_junit_accepts_command_after_separator(self):
        with tempfile.TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()) as output:
            root = Path(tmp); report = root / "TEST-cli.xml"
            script = f'from pathlib import Path; Path({str(report)!r}).write_text(\'<testsuite><testcase classname="C" name="ok"/></testsuite>\')'
            self.assertEqual(0, history.main(["run-junit", "--db", str(root / "history.db"),
                "--report", str(report), "--log", str(root / "run.log"), "--", sys.executable, "-c", script]))
            self.assertEqual("PASS", json.loads(output.getvalue().splitlines()[-1])["status"])

    def test_recording_error_does_not_replace_original_build_failure(self):
        with tempfile.TemporaryDirectory() as tmp, redirect_stderr(io.StringIO()):
            root = Path(tmp)
            with patch.object(history, "record", side_effect=sqlite3.OperationalError("unavailable")):
                self.assertEqual(9, history.run_junit([sys.executable, "-c", "raise SystemExit(9)"],
                    [root / "missing.xml"], root / "run.log", root / "history.db", {"device_kind": "host"}))

    def run_build(self, root, script, reports):
        output = io.StringIO()
        with redirect_stdout(output):
            code = history.run_junit([sys.executable, "-c", script], reports,
                                     root / "build.log", root / "history.db", {"device_kind": "host"})
        return code, json.loads(output.getvalue().splitlines()[-1])

    def test_build_failure_with_old_xml_preserves_failure_and_imports_no_cases(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); report = root / "TEST-old.xml"
            report.write_text('<testsuite><testcase classname="C" name="old"/></testsuite>')
            code, result = self.run_build(root, 'print("compilation failed"); raise SystemExit(7)', [report])
            self.assertEqual(7, code)
            self.assertEqual("FAIL", result["status"])
            self.assertEqual("unchanged", result["reports"][0]["state"])
            with closing(sqlite3.connect(root / "history.db")) as db:
                self.assertEqual([("junit-run", "FAIL")], db.execute("select category,status from runs").fetchall())
                self.assertEqual(0, db.execute("select count(*) from test_results").fetchone()[0])

    def test_build_failure_without_xml_is_recorded_without_import_traceback(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            code, result = self.run_build(root, 'raise SystemExit(8)', [root / "missing.xml"])
            self.assertEqual(8, code)
            self.assertEqual("missing", result["reports"][0]["state"])
            self.assertEqual("FAIL", result["status"])

    def test_passing_suite_does_not_hide_a_later_build_failure(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); report = root / "TEST-new.xml"
            xml = '<testsuite><testcase classname="C" name="ok"/></testsuite>'
            script = f'from pathlib import Path; Path({str(report)!r}).write_text({xml!r}); raise SystemExit(6)'
            code, result = self.run_build(root, script, [report])
            self.assertEqual(6, code)
            self.assertEqual("FAIL", result["status"])
            self.assertEqual("PASS", result["reports"][0]["status"])
            with closing(sqlite3.connect(root / "history.db")) as db:
                self.assertEqual([("junit", "PASS"), ("junit-run", "FAIL")], db.execute("select category,status from runs order by id").fetchall())

    def test_invalid_new_report_is_incomplete_and_missing_command_is_failure(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); report = root / "TEST-broken.xml"
            code, result = self.run_build(root, f'from pathlib import Path; Path({str(report)!r}).write_text("<broken")', [report])
            self.assertEqual(3, code)
            self.assertEqual("invalid", result["reports"][0]["state"])
        with tempfile.TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()) as output:
            root = Path(tmp)
            code = history.run_junit([str(root / "missing-command")], [root / "missing.xml"],
                                     root / "run.log", root / "history.db", {"device_kind": "host"})
            self.assertEqual(127, code)
            self.assertEqual("FAIL", json.loads(output.getvalue().splitlines()[-1])["status"])

    def test_unchanged_cached_success_is_incomplete_not_a_new_test_execution(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); report = root / "TEST-cache.xml"
            report.write_text('<testsuite><testcase classname="C" name="cached"/></testsuite>')
            code, result = self.run_build(root, 'print("UP-TO-DATE")', [report])
            self.assertEqual(3, code)
            self.assertEqual("INCOMPLETE", result["status"])
            self.assertEqual("unchanged", result["reports"][0]["state"])

    def test_fresh_failure_lists_failed_and_skipped_names_without_assertion_values(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); report = root / "TEST-new.xml"
            xml = '<testsuite><testcase classname="C" name="bad"><failure>private assertion</failure></testcase><testcase classname="C" name="skip"><skipped/></testcase></testsuite>'
            script = f'from pathlib import Path; Path({str(report)!r}).write_text({xml!r}); raise SystemExit(1)'
            code, result = self.run_build(root, script, [report])
            self.assertEqual(1, code)
            self.assertEqual(["C#bad"], result["reports"][0]["failed_tests"])
            self.assertEqual(["C#skip"], result["reports"][0]["skipped_tests"])
            self.assertNotIn("private assertion", json.dumps(result))
            with closing(sqlite3.connect(root / "history.db")) as db:
                self.assertEqual([("junit", "FAIL"), ("junit-run", "FAIL")], db.execute("select category,status from runs order by id").fetchall())
                self.assertNotIn("private assertion", str(db.execute("select context_json from runs").fetchall()))

    def test_fresh_identical_xml_is_a_new_run_and_parent_requires_every_report(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); report = root / "TEST-new.xml"
            xml = '<testsuite><testcase classname="C" name="ok"/></testsuite>'
            report.write_text(xml); os.utime(report, (1000000, 1000000))
            script = f'from pathlib import Path; Path({str(report)!r}).write_text({xml!r})'
            code, result = self.run_build(root, script, [report, root / "missing.xml"])
            self.assertEqual(3, code)
            self.assertEqual("INCOMPLETE", result["status"])
            self.assertEqual("PASS", result["reports"][0]["status"])
            self.assertEqual("fresh", result["reports"][0]["state"])

    def test_valid_fresh_report_passes_and_existing_log_prevents_command_launch(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); report = root / "TEST-new.xml"
            script = f'from pathlib import Path; Path({str(report)!r}).write_text(\'<testsuite><testcase classname="C" name="ok"/></testsuite>\')'
            code, result = self.run_build(root, script, [report])
            self.assertEqual(0, code)
            self.assertEqual("PASS", result["status"])
            self.assertEqual(0o600, (root / "build.log").stat().st_mode & 0o777)
            with self.assertRaises(FileExistsError):
                self.run_build(root, f'from pathlib import Path; Path({str(root / "should-not-exist")!r}).touch()', [report])
            self.assertFalse((root / "should-not-exist").exists())

    def test_cli_missing_evidence_reports_error_without_traceback(self):
        with tempfile.TemporaryDirectory() as tmp, redirect_stderr(io.StringIO()) as output:
            self.assertEqual(3, history.main(["junit", "--source", str(Path(tmp) / "missing.xml")]))
            self.assertIn("FAIL-CLOSED", output.getvalue())
            self.assertNotIn("Traceback", output.getvalue())

    def test_instrumentation_duration_is_retained_even_when_the_suite_fails(self):
        source = SUCCESS + "Time: 6.302\nFAILURES!!!\n"
        status, _, measurements = history.instrumentation(source)
        self.assertEqual("FAIL", status)
        self.assertEqual([("@suite", "test_suite_duration", 6302., "ms", "INSTRUMENTATION")], measurements)

    def test_python_suite_uses_its_terminal_summary_not_expected_failure_output(self):
        log = "FAIL-CLOSED: expected negative test\nRan 17 tests in 0.090s\n\nOK\n"
        status, rows, _ = history.unittest_result(log)
        self.assertEqual("PASS", status)
        self.assertEqual(90., rows[0][2])
        self.assertEqual("FAIL", history.unittest_result("Ran 2 tests in 0.010s\nFAILED (failures=1)\n")[0])
        self.assertEqual("INCOMPLETE", history.unittest_result("Ran 0 tests in 0.000s\nOK\n")[0])
        self.assertEqual("INCOMPLETE", history.unittest_result("Ran 2 tests in 0.000s\nOK (skipped=2)\n")[0])

    def test_crashes_and_incomplete_streams_never_become_pass(self):
        self.assertEqual("PASS", history.instrumentation(SUCCESS)[0])
        self.assertEqual("FAIL", history.instrumentation(SUCCESS + "INSTRUMENTATION_RESULT: shortMsg=Process crashed.")[0])
        self.assertEqual("INCOMPLETE", history.instrumentation(SUCCESS.replace("INSTRUMENTATION_CODE: -1", ""))[0])
        self.assertEqual("INCOMPLETE", history.instrumentation("OK (1 test)\nINSTRUMENTATION_CODE: -1")[0])

    def test_reimport_is_idempotent_but_later_identical_execution_is_preserved(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "test.log"
            source.write_text(SUCCESS)
            db = root / "history.sqlite3"
            context = {"device_kind": "pixel", "apk_sha256": "a" * 64}
            first = history.record(db, source, "instrumentation", context)
            self.assertEqual(first, history.record(db, source, "instrumentation", context))
            stamp = source.stat().st_mtime + 10
            os.utime(source, (stamp, stamp))
            second = history.record(db, source, "instrumentation", context)
            self.assertNotEqual(first["run_id"], second["run_id"])
            with closing(sqlite3.connect(db)) as connection:
                self.assertEqual(2, connection.execute("SELECT count(*) FROM runs").fetchone()[0])
                self.assertEqual(2, connection.execute("SELECT count(*) FROM test_results").fetchone()[0])
                self.assertEqual("ok", connection.execute("PRAGMA integrity_check").fetchone()[0])
            self.assertEqual(0o600, db.stat().st_mode & 0o777)

    def test_startup_samples_preserve_phase_and_do_not_claim_functional_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "startup.log"
            source.write_text("Status: ok\nActivity: app.qa/Main\nLaunchState: COLD\nTotalTime: 1238\nWaitTime: 1240\nComplete\n")
            db = root / "history.sqlite3"
            result = history.record(db, source, "am-start", {"device_kind": "pixel", "app_id": "app.qa"}, module="home")
            self.assertEqual("MEASURED", result["status"])
            with closing(sqlite3.connect(db)) as connection:
                self.assertEqual([("activity_total_time", 1238., "COLD"), ("activity_wait_time", 1240., "COLD")],
                                 connection.execute("SELECT metric,value,phase FROM startup_history ORDER BY metric").fetchall())
            with self.assertRaises(ValueError):
                history.startup(source.read_text(), "home", "other.app")
            with self.assertRaises(ValueError):
                history.startup(source.read_text().replace("TotalTime: 1238\n", ""), "home", "app.qa")

    def test_junit_import_preserves_failures_skips_and_durations(self):
        source = '<testsuite><testcase classname="C" name="ok" time="0.125"/><testcase classname="C" name="bad"><failure>private assertion text</failure></testcase><testcase classname="C" name="skip"><skipped/></testcase></testsuite>'
        status, cases, _ = history.junit(source)
        self.assertEqual("FAIL", status)
        self.assertEqual([("C#ok", "PASS", 125.), ("C#bad", "FAIL", None), ("C#skip", "SKIP", None)], cases)
        self.assertNotIn("private", str(cases))


if __name__ == "__main__":
    unittest.main()
