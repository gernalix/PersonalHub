from contextlib import closing, redirect_stdout, redirect_stderr
import io
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import android_connected_test_gate as gate
import android_emulator_control as control
import android_journeys as journeys
import android_test_history as history
from test_check_play_listing import fixture_png


class IsolatedTargetTests(unittest.TestCase):
    def test_no_physical_or_unverified_serial_even_with_install(self):
        with patch.object(control, "status") as status, redirect_stderr(io.StringIO()):
            self.assertEqual(2, gate.main(["journey", "--serial", "Pixel", "--apk", "app.apk",
                                           "--apk-commit", "a" * 40, "--install"]))
            status.assert_not_called()
            status.return_value = dict(status="ready", target={"serial": "emulator-1234", "kind": "emulator"})
            with self.assertRaisesRegex(ValueError, "ready"):
                journeys.private_avd("emulator-5678")

    def test_reuse_of_regular_avd_does_not_prove_private_image(self):
        serial = "emulator-5678"
        state = dict(status="ready", adb="adb", target={"serial": serial, "kind": "emulator"})
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, PERSONALHUB_EMULATOR_DATA_DIR=tmp), \
                patch.object(control, "status", return_value=state), \
                patch.object(control.preflight, "pixel_8a_pids", return_value=[42]), \
                patch.object(Path, "read_bytes", return_value=b"qemu\0-data\0/other/userdata.img\0"):
            with self.assertRaisesRegex(ValueError, "userdata"):
                journeys.private_avd(serial)

    def test_production_wrong_version_and_test_target_are_rejected(self):
        with tempfile.TemporaryDirectory() as tmp, patch("verify_apk_version._apkanalyzer", return_value="apk"), \
                patch.object(subprocess, "check_output") as analyze:
            apk = Path(tmp) / "app.apk"
            apk.touch()
            for package, runner in (("com.gernalix.personalhub", ""), (journeys.QA, ""),
                                    (journeys.QA + ".test", '<instrumentation android:name="androidx.test.runner.AndroidJUnitRunner" android:targetPackage="com.gernalix.personalhub"/>')):
                analyze.return_value = (f'<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
                                        f'package="{package}" android:versionCode="12" android:versionName="12">{runner}</manifest>')
                with self.assertRaises(ValueError):
                    journeys.check_manifest(apk, "13" if package == journeys.QA else "12", test=bool(runner))

    def test_existing_production_or_qa_blocks_install(self):
        for package in ("com.gernalix.personalhub", journeys.QA, "Error: unknown user"):
            with patch.object(journeys, "private_avd", return_value="adb"), \
                    patch.object(journeys, "check_manifest"), patch.object(journeys, "git_file", return_value=b"1"), \
                    patch.object(subprocess, "check_output", side_effect=["1", "0", "package:" + package]), \
                    patch.object(subprocess, "run") as installer:
                with self.assertRaisesRegex(ValueError, "Existing"):
                    journeys.checked_target("emulator-5678", Path(__file__), "a" * 40, None, True)
                installer.assert_not_called()

    def test_install_only_uses_scoped_nonreplacing_command_and_checks_bytes(self):
        apk = Path(__file__)
        with patch.object(journeys, "private_avd", return_value="adb"), \
                patch.object(journeys, "check_manifest"), patch.object(journeys, "git_file", return_value=b"1"), \
                patch.object(subprocess, "check_output", side_effect=["1", "0", "", "fs 100000 5 99995", "sdk", "36"]), \
                patch.object(subprocess, "run") as installer, \
                patch("android_shortcut_alias_smoke.require_installed_artifact", return_value=history.digest(apk)) as verify:
            context = journeys.checked_target("emulator-5678", apk, "a" * 40, None, True)
            self.assertEqual(["adb", "-s", "emulator-5678", "install", "-t", "-R", str(apk)], installer.call_args.args[0])
            verify.assert_called_once_with("adb", "emulator-5678", journeys.QA, apk)
            self.assertEqual(context["apk_sha256"], history.digest(apk))
            self.assertEqual("emulator-5678", context["serial"])

    def test_guest_space_must_be_known_and_sufficient_before_any_install(self):
        for response in ("", "unknown", "fs 10000 9999 1"):
            with patch.object(journeys, "private_avd", return_value="adb"), \
                    patch.object(journeys, "check_manifest"), patch.object(journeys, "git_file", return_value=b"1"), \
                    patch.object(subprocess, "check_output", side_effect=["1", "0", "", response]), \
                    patch.object(subprocess, "run") as installer:
                with self.assertRaisesRegex(ValueError, "guest space"):
                    journeys.checked_target("emulator-5678", Path(__file__), "a" * 40, None, True)
                installer.assert_not_called()


class PilotEvidenceTests(unittest.TestCase):
    def setUp(self):
        self.db = self.enterContext(closing(sqlite3.connect(":memory:")))
        self.db.row_factory = sqlite3.Row

    def query(self, module):
        sql = (journeys.ROOT / "tools/fixtures/journeys" / f"{module}.sql").read_text()
        rows = self.db.execute(sql).fetchall()
        self.assertEqual(1, len(rows))
        return dict(rows[0])

    def test_timer_query_checks_the_exact_source_and_timestamp(self):
        self.db.executescript("""
            CREATE TABLE quick_event_entries(id, title, timestamp_ms, deleted_at_ms);
            CREATE TABLE hub_entities(local_table, local_key, lifecycle, canonical_id);
            CREATE TABLE since_when_counters(title, source_entity_id, source_entity_type,
                initial_timestamp, source_timestamp_field, mode);
            INSERT INTO quick_event_entries VALUES (3, 'RabbitEvent41', 1234, NULL);
            INSERT INTO hub_entities VALUES ('quick_event_entries', '3', 'ACTIVE', 'event-3');
            INSERT INTO since_when_counters VALUES
                ('RabbitEvent41', 'event-3', 'timer/quick_event_entry', 1234, 'event_date', 'SINCE_WHEN');
        """)
        self.assertEqual(journeys.DATA_CHECKS["timer-event-since-when"]["oracle.json"], self.query("timer"))
        self.db.execute("UPDATE since_when_counters SET initial_timestamp=1235")
        self.assertEqual(0, self.query("timer")["exact_links"])
        self.db.execute("UPDATE since_when_counters SET initial_timestamp=1234, source_entity_id='event-4'")
        self.assertEqual(0, self.query("timer")["exact_links"])

    def test_places_query_checks_open_closed_and_wrong_session(self):
        self.db.executescript("""
            CREATE TABLE places(uuid, nickname);
            CREATE TABLE place_events(id, place_id, session_uuid NOT NULL, event_type, timestamp, lat, lon);
            INSERT INTO places VALUES ('p', 'RabbitPlace42');
            INSERT INTO place_events VALUES (1, 'p', 's', 'CHECK_IN', 120, NULL, NULL);
        """)
        checks = journeys.DATA_CHECKS["places-manual-visit"]
        self.assertEqual(checks["open.json"], self.query("places"))
        self.db.execute("INSERT INTO place_events VALUES (2, 'p', 's', 'CHECK_OUT', 240, NULL, NULL)")
        self.assertEqual(checks["oracle.json"], self.query("places"))
        self.db.execute("UPDATE place_events SET session_uuid='other', timestamp=100 WHERE id=2")
        self.assertEqual({**checks["oracle.json"], "sessions": 2, "ordered": 0}, self.query("places"))


class JourneyHistoryTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        directory = Path(tmp.name)
        self.db = directory / "history.sqlite3"
        self.source = directory / "run.json"
        self.report = directory / "report.md"
        self.report.write_text("# Journey: Study\n## Results\n### Action: Open ✅\n- **Commands**: private-value\n"
                               "### Action: Verify status ✅\n- **Screenshot**: [status](step-02.png)\n")
        self.picture = directory / "step-02.png"
        fixture_png(self.picture, 2, 2)
        (directory / "commands.log").write_text("private-value")
        self.run_data = dict(scenario="timer-study", app_id=journeys.QA, variant="qa", app_version="1",
                             git_sha="a"*40, apk_commit="b"*40, apk_sha256="1"*64, device_kind="emulator",
                             android_api="36", device_model="sdk", serial="emulator-5678", provider="test", model="example",
                             environment="Fedora", duration_ms=321, status="PASS", tokens=42, cost_usd=0)
        self.xml = b'<journey name="Study"><description>Test</description><actions><action>Open</action><action>Verify status</action></actions></journey>'
        self.enterContext(patch.object(journeys, "git_file", side_effect=lambda sha, p: b"1" if p == "NV.txt" else self.xml))
        self.enterContext(redirect_stderr(io.StringIO()))
        self.enterContext(redirect_stdout(io.StringIO()))

    def record(self):
        return history.main(["journey", "--source", str(self.source), "--db", str(self.db)])

    def test_idempotent_import_with_metrics_and_no_private_text(self):
        self.source.write_text(json.dumps(self.run_data))
        self.assertEqual(0, self.record())
        self.assertEqual(0, self.record())
        with closing(sqlite3.connect(self.db)) as db:
            self.assertEqual(1, db.execute("SELECT count(*) FROM runs WHERE category='journey' AND status='PASS'").fetchone()[0])
            self.assertEqual(2, db.execute("SELECT count(*) FROM test_results WHERE status='PASS'").fetchone()[0])
            self.assertEqual([0, 42, 321], [r[0] for r in db.execute("SELECT value FROM measurements ORDER BY value")])
            self.assertNotIn("private-value", "\n".join(db.iterdump()))

    def test_unfinished_reordered_or_missing_proof_cannot_pass(self):
        self.source.write_text(json.dumps(self.run_data))
        original = self.report.read_text()
        for text in ("", original.replace("Verify status", "Verify other"), original.replace("Open ✅", "Open"),
                     original + "### Action: Open ✅\n"):
            self.report.write_text(text)
            self.assertEqual(3, self.record())
        self.report.write_text(original)
        self.picture.unlink()
        self.assertEqual(3, self.record())
        self.picture.symlink_to(self.report)
        self.assertEqual(3, self.record())

    def test_corrupt_or_truncated_capture_is_incomplete(self):
        png = self.picture.read_bytes()
        self.source.write_text(json.dumps(self.run_data))
        for data in (png[:12], png[:40] + bytes(30), png[:-1], png[:42] + b"!" + png[43:]):
            self.picture.write_bytes(data)
            self.assertEqual(3, self.record())

    def test_timer_cannot_pass_on_matching_titles_alone(self):
        self.source.write_text(json.dumps(dict(self.run_data, scenario="timer-event-since-when")))
        result = self.source.with_name("oracle.json")
        self.assertEqual(3, self.record())
        result.write_text("truncated")
        self.assertEqual(3, self.record())
        result.write_text('[{"events":1,"counters":1,"exact_links":0}]')
        self.assertEqual(2, self.record())
        result.write_text('[{"events":1,"counters":1,"exact_links":1}]')
        self.assertEqual(0, self.record())

    def test_places_needs_the_same_visit_open_then_closed_without_location(self):
        self.source.write_text(json.dumps(dict(self.run_data, scenario="places-manual-visit",
                                               token_scope="session_window", cached_input_tokens=40, font_scale=1.1)))
        start = dict(places=1, events=1, sessions=1, arrivals=1, departures=0, ordered=None, locations=0)
        end = dict(start, events=2, departures=1, ordered=1)
        result = self.source.with_name("oracle.json")
        result.write_text(json.dumps([end]))
        self.assertEqual(3, self.record())
        self.source.with_name("open.json").write_text(json.dumps([start]))
        self.assertEqual(0, self.record())
        for change in (dict(sessions=2), dict(ordered=0), dict(locations=1), dict(departures=0)):
            result.write_text(json.dumps([{**end, **change}]))
            self.assertEqual(2, self.record())
        with closing(sqlite3.connect(self.db)) as db:
            saved, = db.execute("SELECT context_json FROM runs WHERE status='PASS'").fetchone()
            context = json.loads(saved)
            self.assertEqual("session_window", context["token_scope"])
            self.assertEqual(40, context["cached_input_tokens"])
            self.assertEqual(1.1, context["font_scale"])
            self.assertEqual({"open.json": "PASS", "oracle.json": "PASS"}, context["data_checks"])

    def test_failure_incomplete_and_unknown_costs_are_preserved(self):
        del self.run_data["cost_usd"], self.run_data["tokens"]
        self.source.write_text(json.dumps(self.run_data))
        self.report.write_text(self.report.read_text().replace("Open ✅", "Open ❌"))
        self.assertEqual(2, self.record())
        self.report.unlink()
        for status, code in (("FAIL", 2), ("INCOMPLETE", 3)):
            self.source.write_text(json.dumps(dict(self.run_data, status=status)))
            self.assertEqual(code, self.record())
        with closing(sqlite3.connect(self.db)) as db:
            self.assertEqual(["FAIL", "FAIL", "INCOMPLETE"], [r[0] for r in db.execute("SELECT status FROM runs ORDER BY id")])
            self.assertEqual({"journey_duration_ms"}, {r[0] for r in db.execute("SELECT metric FROM measurements")})

    def test_invalid_context_or_nonfinite_measurement_is_rejected(self):
        for key, value in (("duration_ms", float("nan")), ("tokens", -1), ("cost_usd", True),
                           ("cached_input_tokens", 43), ("serial", "physical"), ("font_scale", 0),
                           ("token_scope", "unknown"), ("tokens", 10**500),
                           ("app_id", "com.gernalix.personalhub"), ("device_kind", "pixel"),
                           ("scenario", "../places"), ("apk_sha256", "abc"), ("app_version", "2")):
            self.source.write_text(json.dumps(dict(self.run_data, **{key: value})))
            self.assertEqual(3, self.record())
        self.assertFalse(self.db.exists())


if __name__ == "__main__":
    unittest.main()
