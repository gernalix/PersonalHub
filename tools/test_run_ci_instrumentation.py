"""Exercise the actual CI app-test function with a host-only fake adb."""
from pathlib import Path
import os
import re
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]


class CiAppInstrumentationTests(unittest.TestCase):
    def test_widget_baseline_is_the_previous_release_not_its_last_development_commit(self):
        source = (ROOT / "tools/build_ci_widget_upgrade.sh").read_text()
        select = re.search(r"(?ms)^widget_releases\(\) \{\n.*?^\}", source)[0]
        with tempfile.TemporaryDirectory() as work:
            def git(*args):
                return subprocess.check_output(["git", *args], cwd=work, text=True, timeout=10).strip()

            def commit(version):
                Path(work, "NV.txt").write_text(f"{version}\n")
                git("add", "NV.txt")
                git("commit", "-qm", "Synthetic release", "--allow-empty")
                return git("rev-parse", "HEAD")

            def baseline(route="widget-upgrade"):
                return subprocess.run(["bash", "-c", "set -euo pipefail\n" + select + "\nwidget_releases " + route],
                                      cwd=work, capture_output=True, text=True, timeout=10)

            git("init", "--quiet")
            git("config", "user.name", "Fixture")
            git("config", "user.email", "fixture@example.invalid")
            first = commit(42)
            self.assertNotEqual(0, baseline().returncode)
            commit(42)
            second = commit(43)
            commit(43)
            self.assertEqual(first, baseline().stdout.strip())
            self.assertEqual([first, second], baseline("widget-retained").stdout.split())
            third = commit(44)
            self.assertEqual(second, baseline().stdout.strip())
            self.assertEqual([first, second], baseline("widget-retained").stdout.split())
            commit(45)
            self.assertEqual(third, baseline().stdout.strip())
            self.assertEqual([first, third], baseline("widget-retained").stdout.split())
            self.assertNotEqual(0, baseline("unknown").returncode)
            commit(47)
            self.assertNotEqual(0, baseline().returncode)
            self.assertNotEqual(0, baseline("widget-retained").returncode)
            commit(46)
            self.assertNotEqual(0, baseline().returncode)

    def test_widget_setup_is_frozen_at_first_release_and_missing_later_fixtures_fail(self):
        source = (ROOT / "tools/build_ci_widget_upgrade.sh").read_text()
        supply = re.search(r"(?ms)^supply_early_fixture\(\) \{\n.*?^\}", source)[0]
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            old = root / "old"
            old.mkdir()

            def git(*args):
                return subprocess.check_output(["git", *args], cwd=work, text=True, timeout=10).strip()

            def release(nv, fixture):
                (root / "NV.txt").write_text(str(nv))
                if fixture:
                    (root / "test.kt").write_text(fixture)
                else:
                    (root / "test.kt").unlink(missing_ok=True)
                git("add", "NV.txt")
                if fixture:
                    git("add", "test.kt")
                git("commit", "-qam", "Synthetic release")
                return git("rev-parse", "HEAD")

            def prepare(baseline):
                return subprocess.run(["bash", "-c", "set -euo pipefail\n" + supply +
                                       '\nsupply_early_fixture "$1" old test.kt', "bash", baseline],
                                      cwd=work, capture_output=True, text=True, timeout=10)

            git("init", "--quiet")
            git("config", "user.name", "Fixture")
            git("config", "user.email", "fixture@example.invalid")
            early = release(41, None)
            release(42, "first")
            missing = release(43, None)
            release(44, "current")
            self.assertEqual(0, prepare(early).returncode)
            self.assertEqual("first", (old / "test.kt").read_text())
            (old / "test.kt").write_text("original")
            self.assertEqual(0, prepare(early).returncode)
            self.assertEqual("original", (old / "test.kt").read_text())
            (old / "test.kt").unlink()
            self.assertNotEqual(0, prepare(missing).returncode)

    def test_widget_upgrade_is_in_place_and_stops_before_readback_on_failure(self):
        source = (ROOT / "tools/run_ci_instrumentation.sh").read_text()
        function = re.search(r"(?ms)^run_widget_upgrade\(\) \{\n.*?^\}", source)[0]
        script = """set -euo pipefail
adb() {
    if [[ "$3" == shell && "$4" == pm ]]; then printf '%s' "$present"; else echo "adb $*"; fi
}
wait_for_broadcast_idle() { echo "idle $1"; }
prepare_qa_compilation() { true; }
assert_clean_boot() { true; }
run_app_test() { echo "$*"; [[ "$1" != *"#$fail_at" ]]; }
""" + function + "\nrun_widget_upgrade\n"
        with tempfile.TemporaryDirectory() as work:
            (Path(work) / "widget-previous").mkdir()
            (Path(work) / "widget-previous/NV.txt").write_text("48\n")
            for hosted, serial, present, fail_at, route in [
                ("github-hosted", "emulator-test", "", "none", "widget-upgrade"),
                ("github-hosted", "emulator-test", "", "none", "widget-retained"),
                ("github-hosted", "emulator-test", "", "bindOnPreviousVersion", "widget-retained"),
                ("github-hosted", "emulator-test", "", "existingWidgetsWorkAfterUpgrade", "widget-upgrade"),
                ("self-hosted", "emulator-test", "", "none", "widget-upgrade"),
                ("github-hosted", "physical", "", "none", "widget-upgrade"),
                ("github-hosted", "emulator-test", "package:com.gernalix.personalhub.qa", "none", "widget-upgrade"),
            ]:
                with self.subTest(serial=serial, host=hosted, present=present, fail=fail_at):
                    result = subprocess.run(
                        ["bash", "-c", script], cwd=work, timeout=10, text=True, capture_output=True,
                        env=dict(os.environ, GITHUB_ACTIONS="true", RUNNER_ENVIRONMENT=hosted, serial=serial, WIDGET_ROUTE=route,
                                 RUNNER_TEMP=work, GITHUB_STEP_SUMMARY=work + "/summary", present=present, fail_at=fail_at),
                    )
                    if hosted != "github-hosted" or serial == "physical" or present:
                        self.assertNotEqual(0, result.returncode)
                        self.assertEqual("", result.stdout)
                        continue
                    self.assertNotIn("uninstall", result.stdout)
                    self.assertNotIn("pm clear", result.stdout)
                    self.assertIn("install " + work + "/widget-previous/app/build/outputs/apk/qa/app-qa.apk", result.stdout)
                    if fail_at == "bindOnPreviousVersion":
                        self.assertNotEqual(0, result.returncode)
                        self.assertNotIn("install -r", result.stdout)
                        continue
                    order = ["#bindOnPreviousVersion"]
                    if route == "widget-retained":
                        order.extend(["install -r " + work + "/widget-through/app/build/outputs/apk/qa/app-qa.apk",
                                      "idle widget_intermediate_upgrade"])
                    else:
                        self.assertNotIn("widget-through", result.stdout)
                    order.extend(["install -r app/build/outputs/apk/qa/app-qa.apk", "idle widget_upgrade",
                                  "#existingWidgetsWorkAfterUpgrade -e widgetSource 48"])
                    if fail_at == "none":
                        self.assertEqual(0, result.returncode, result.stderr)
                        order.extend(["force-stop com.gernalix.personalhub.qa", "#actionsSurviveProcessRestart"])
                    else:
                        self.assertNotEqual(0, result.returncode)
                        self.assertNotIn("force-stop", result.stdout)
                    indexes = [result.stdout.index(part) for part in order]
                    self.assertEqual(sorted(indexes), indexes)

    def test_selected_app_methods_exist_in_android_test_sources(self):
        source = (ROOT / "tools/run_ci_instrumentation.sh").read_text()
        selected = set(re.findall(r"'(\w+)#(\w+)'", source))
        self.assertTrue(selected)
        android_tests = ROOT / "app/src/androidTest/java/com/gernalix/personalhub"
        files = [path.read_text() for path in android_tests.glob("*.kt")]
        for name, method in sorted(selected):
            with self.subTest(name=name, method=method):
                matches = [file for file in files if re.search(rf"\bclass\s+{name}\b", file)]
                self.assertEqual(len(matches), 1)
                # The Places emulator class inherits tests in the same Kotlin file.
                self.assertRegex(matches[0], rf"\bfun\s+{method}\s*\(")

    def run_preparation_function(self, function_name, response="Success", exit_code=0):
        source = (ROOT / "tools/run_ci_instrumentation.sh").read_text()
        function = re.search(r"(?ms)^" + re.escape(function_name) + r"\(\) \{\n.*?^\}", source)
        self.assertIsNotNone(function)
        with tempfile.TemporaryDirectory() as directory:
            calls = Path(directory) / "calls"
            adb = Path(directory) / "adb"
            adb.write_text(
                "#!/usr/bin/python3\nimport sys\nfrom pathlib import Path\n"
                + "with Path(" + repr(str(calls)) + ").open('a') as output: output.write(' '.join(sys.argv[1:]) + '\\n')\n"
                + "response = " + repr(response) + "\n"
                + "print(response.get(sys.argv[-1], '') if isinstance(response, dict) else response)\n"
                + "raise SystemExit(" + str(exit_code) + ")\n"
            )
            adb.chmod(0o700)
            environment = dict(os.environ, PATH=directory + os.pathsep + os.environ["PATH"])
            result = subprocess.run(
                ["bash", "-c", "set -euo pipefail\nserial=emulator-host-fixture\n"
                 + "capture_failure() { printf 'CAPTURE %s\\n' \"$1\"; }\n"
                 + function[0] + "\n" + function_name + "\n"],
                cwd=ROOT, env=environment, text=True, capture_output=True, timeout=10,
            )
            return result, calls.read_text().splitlines()

    def run_boot_recovery(self, initially_clean, clean_after_reboot, ci=True):
        source = (ROOT / "tools/run_ci_instrumentation.sh").read_text()
        check = re.search(r"(?ms)^assert_clean_boot\(\) \{\n.*?^\}", source)[0]
        recovery = re.search(r"(?ms)^if ! assert_clean_boot; then\n.*?^fi\n", source)[0]
        self.assertLess(source.index(recovery), source.index('adb -s "$serial" install'))
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            calls = folder / "calls"
            state = folder / "rebooted"
            fake = folder / "adb"
            fake.write_text(
                "#!/usr/bin/python3\nimport sys\nfrom pathlib import Path\n"
                + f"state=Path({str(state)!r}); calls=Path({str(calls)!r})\n"
                + "with calls.open('a') as output: output.write(' '.join(sys.argv[1:])+'\\n')\n"
                + "args=sys.argv[1:]\n"
                + "if args[-1]=='reboot': state.touch()\n"
                + "elif args[-1]=='lastanr':\n"
                + f" clean={clean_after_reboot!r} if state.exists() else {initially_clean!r}\n"
                + " print('<no ANR has occurred since boot>' if clean else 'ANR com.android.launcher3')\n"
                + "elif args[-1]=='/proc/sys/kernel/random/boot_id': print('new' if state.exists() else 'old')\n"
                + "elif args[-1]=='sys.boot_completed': print('1')\n"
                + "else: raise SystemExit(1)\n"
            )
            fake.chmod(0o700)
            script = ("set -euo pipefail\nserial=emulator-host-fixture\n"
                      "capture_failure() { echo CAPTURE; }\n"
                      "wait_for_broadcast_idle() { true; }\n"
                      "assert_ci_display() { true; }\n"
                      + check + "\n" + recovery + "\necho BOOT_READY\n")
            result = subprocess.run(
                ["bash", "-c", script], cwd=ROOT,
                env=dict(os.environ, PATH=directory + os.pathsep + os.environ["PATH"], GITHUB_ACTIONS="true" if ci else "false"),
                text=True, capture_output=True, timeout=10,
            )
            return result, calls.read_text().splitlines()

    def test_first_boot_recovers_once_before_any_package_installation(self):
        result, calls = self.run_boot_recovery(False, True)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(1, sum(call.endswith(" reboot") for call in calls))
        self.assertIn("BOOT_READY", result.stdout)

    def test_second_boot_anr_still_fails_without_another_retry(self):
        result, calls = self.run_boot_recovery(False, False)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(1, sum(call.endswith(" reboot") for call in calls))
        self.assertNotIn("BOOT_READY", result.stdout)

    def test_boot_recovery_is_disabled_outside_ci(self):
        result, calls = self.run_boot_recovery(False, True, ci=False)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(0, sum(call.endswith(" reboot") for call in calls))
        self.assertNotIn("BOOT_READY", result.stdout)

    def test_clean_boot_is_never_rebooted(self):
        result, calls = self.run_boot_recovery(True, True)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(0, sum(call.endswith(" reboot") for call in calls))

    def run_compilation_function(self, response="Success", exit_code=0):
        return self.run_preparation_function("prepare_qa_compilation", response, exit_code)

    def test_clean_boot_accepts_explicit_anr_free_baseline(self):
        result, calls = self.run_preparation_function(
            "assert_clean_boot", "ACTIVITY MANAGER LAST ANR\n  <no ANR has occurred since boot>",
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["-s emulator-host-fixture shell dumpsys activity lastanr"], calls)

    def test_existing_or_unknown_boot_anr_is_captured(self):
        for response in ["ANR time: Oct 19; com.android.launcher3", "unknown result"]:
            with self.subTest(response=response):
                result, calls = self.run_preparation_function("assert_clean_boot", response)
                self.assertNotEqual(0, result.returncode)
                self.assertEqual(1, len(calls))
                self.assertIn("CAPTURE emulator_first_boot_system_anr", result.stdout)

    def test_boot_anr_readback_error_is_captured(self):
        result, _ = self.run_preparation_function("assert_clean_boot", "", 1)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("CAPTURE emulator_boot_anr_readback", result.stdout)

    def test_prelaunch_display_preserves_logical_viewport_and_other_configuration(self):
        source = (ROOT / ".github/workflows/android-instrumentation-ci.yml").read_text()
        hook = re.search(r"(?m)^ {10}pre-emulator-launch-script: (.+)$", source)
        self.assertIsNotNone(hook)
        with tempfile.TemporaryDirectory() as directory:
            avd = Path(directory) / "test.avd"
            avd.mkdir()
            config = avd / "config.ini"
            config.write_text("hw.lcd.width=1080\nhw.lcd.height=2400\nhw.lcd.density=420\n"
                              "skin.name=1080x2400\nhw.cpu.ncore=4\nhw.ramSize=4096M\n")
            # Match the action's separate-shell-per-line execution, not a
            # hypothetical shared shell that would incorrectly accept heredocs.
            subprocess.run(["sh", "-c", hook[1]], cwd=ROOT,
                           env=dict(os.environ, ANDROID_AVD_HOME=directory, GITHUB_ACTIONS="true"),
                           check=True, timeout=10, capture_output=True)
            lines = config.read_text().splitlines()
            values = dict(line.split("=", 1) for line in lines)
            self.assertEqual(720, int(values["hw.lcd.width"]))
            self.assertEqual(1600, int(values["hw.lcd.height"]))
            self.assertEqual(280, int(values["hw.lcd.density"]))
            self.assertEqual(1080 / 420, int(values["hw.lcd.width"]) / int(values["hw.lcd.density"]))
            self.assertEqual(2400 / 420, int(values["hw.lcd.height"]) / int(values["hw.lcd.density"]))
            self.assertEqual("4", values["hw.cpu.ncore"])
            self.assertEqual("4096M", values["hw.ramSize"])
            self.assertEqual("720x1600", values["skin.name"])
            self.assertEqual(len(values), len(lines))

    def test_display_preparation_refuses_non_ci_environment(self):
        with tempfile.TemporaryDirectory() as directory:
            avd = Path(directory) / "test.avd"
            avd.mkdir()
            config = avd / "config.ini"
            original = "hw.lcd.width=1080\n"
            config.write_text(original)
            result = subprocess.run(["python3", str(ROOT / "tools/configure_ci_emulator.py")],
                                    env=dict(os.environ, ANDROID_AVD_HOME=directory, GITHUB_ACTIONS="false"),
                                    text=True, capture_output=True, timeout=10)
            self.assertNotEqual(0, result.returncode)
            self.assertEqual(original, config.read_text())

    def test_display_baseline_requires_actual_scaled_size_and_density(self):
        result, calls = self.run_preparation_function("assert_ci_display", {
            "size": "Physical size: 720x1600", "density": "Physical density: 280",
        })
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["-s emulator-host-fixture shell wm size",
                          "-s emulator-host-fixture shell wm density"], calls)

    def test_unapplied_display_or_readback_error_cannot_pass(self):
        for response, exit_code in [
            ({"size": "Physical size: 1080x2400", "density": "Physical density: 420"}, 0),
            ({"size": "Physical size: 720x1600", "density": "Physical density: 420"}, 0),
            ("", 1),
        ]:
            with self.subTest(response=response, exit_code=exit_code):
                result, _ = self.run_preparation_function("assert_ci_display", response, exit_code)
                self.assertNotEqual(0, result.returncode)
                self.assertIn("CAPTURE emulator_display_", result.stdout)

    def test_compilation_prepares_only_both_qa_packages(self):
        result, calls = self.run_compilation_function()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([
            "-s emulator-host-fixture shell cmd package compile -m speed -f com.gernalix.personalhub.qa",
            "-s emulator-host-fixture shell cmd package compile -m speed -f com.gernalix.personalhub.qa.test",
        ], calls)

    def test_compilation_failure_is_captured_without_retry(self):
        for response, exit_code in [("Failure", 0), ("Success", 1)]:
            with self.subTest(response=response, exit_code=exit_code):
                result, calls = self.run_compilation_function(response, exit_code)
                self.assertNotEqual(0, result.returncode)
                self.assertEqual(1, len(calls))
                self.assertIn("CAPTURE compile_com.gernalix.personalhub.qa", result.stdout)

    def run_ci_function(self, marker: str = ""):
        source = (ROOT / "tools/run_ci_instrumentation.sh").read_text()
        function = re.search(r"(?ms)^run_app_test\(\) \{\n.*?^\}", source)
        self.assertIsNotNone(function)
        with tempfile.TemporaryDirectory() as directory:
            adb = Path(directory) / "adb"
            adb.write_text("#!/usr/bin/python3\nprint('OK (1 test)')\nprint(" + repr(marker) + ")\n")
            adb.chmod(0o700)
            environment = dict(os.environ, PATH=directory + os.pathsep + os.environ["PATH"])
            return subprocess.run(
                ["bash", "-c", "set -euo pipefail\nserial=emulator-host-fixture\nrunner=fixture/runner\n"
                 + function[0] + "\nrun_app_test Fixture#case\n"],
                cwd=ROOT, env=environment, text=True, capture_output=True, timeout=10,
            )

    def test_import_cycles_keep_qa_data_and_stop_on_first_failure(self):
        source = (ROOT / "tools/run_ci_instrumentation.sh").read_text()
        function = re.search(r"(?ms)^run_import_cycles\(\) \{\n.*?^\}", source)[0]
        self.assertIn('run_import_cycles "$test_name"', source)
        stop = "adb -s emulator-test shell am force-stop com.gernalix.personalhub.qa"
        script = """set -euo pipefail
serial=emulator-test
adb() { echo "adb $*"; }
run_app_test() { echo "case $1"; [[ "$cycle" != "$fail_at" ]]; }
""" + function + "\nrun_import_cycles 'Fixture#restore'\n"
        for fail_at in (0, 1, 2, 3):
            with self.subTest(fail_at=fail_at):
                result = subprocess.run(
                    ["bash", "-c", script], cwd=ROOT, env=dict(os.environ, fail_at=str(fail_at)),
                    text=True, capture_output=True, timeout=10,
                )
                self.assertEqual(fail_at == 0, result.returncode == 0, result.stderr)
                expected = []
                for cycle in range(1, (fail_at or 3) + 1):
                    if cycle > 1:
                        expected.append(stop)
                    expected.extend([f"QA import cycle {cycle}/3", "case Fixture#restore"])
                self.assertEqual(expected, result.stdout.splitlines())

    def test_only_the_physical_pixel_fixture_is_excluded_from_library_discovery(self):
        source = (ROOT / "tools/run_ci_instrumentation.sh").read_text()
        excluded = re.findall(r"testInstrumentationRunnerArguments.notClass=(\S+)", source)
        self.assertEqual(["com.gernalix.luoghi.capsules.geofence.PlaceGeofenceAtomicPixelDeviceTest"], excluded)
        self.assertNotIn("physicalQaAuthorized", source)

    def test_connected_reports_preserve_failures_and_hide_private_diagnostics(self):
        source = (ROOT / "tools/run_ci_instrumentation.sh").read_text()
        function = re.search(r"(?ms)^run_library_tests\(\) \{\n.*?^\}", source)[0]
        for gate_status, kind, expected in [(0, "pass", 0), (7, "pass", 7), (0, "failure", 1),
                                             (0, "skipped", 1), (0, "empty", 1), (0, "suite_error", 1)]:
            with self.subTest(kind=kind, gate=gate_status), tempfile.TemporaryDirectory() as work:
                gate = Path(work, "tools/android_connected_test_gate.py")
                gate.parent.mkdir()
                gate.write_text(f"raise SystemExit({gate_status})")
                directory = Path(work, "feature/sample/build/outputs/androidTest-results/connected/debug/emulator")
                directory.mkdir(parents=True)
                problem = {"failure": '<failure>java.lang.AssertionError: PRIVATE_VALUE at FixtureTest.kt:14</failure>',
                           "skipped": "<skipped/>"}.get(kind, "")
                if kind != "empty":
                    (directory / "TEST-sample.xml").write_text(
                        f'<testsuite errors="{int(kind == "suite_error")}">'
                        f'<testcase classname="sample.FixtureTest" name="check">{problem}</testcase></testsuite>')
                result = subprocess.run(
                    ["bash", "-c", "set -euo pipefail\n" + function +
                     "\nrun_library_tests :feature:sample:connectedDebugAndroidTest\n"],
                    cwd=work, text=True, capture_output=True, timeout=10,
                )
                self.assertEqual(expected, result.returncode, result.stderr)
                self.assertNotIn("PRIVATE_VALUE", result.stdout + result.stderr)
                if kind == "failure":
                    self.assertIn("FAILED sample.FixtureTest#check java.lang.AssertionError FixtureTest.kt:14", result.stdout)

    def test_timer_undo_requires_a_fresh_hosted_emulator_and_its_own_runner(self):
        source = (ROOT / "tools/run_ci_instrumentation.sh").read_text()
        function = re.search(r"(?ms)^run_timer_undo\(\) \{\n.*?^\}", source)[0]
        script = """set -euo pipefail
runner=original
adb() {
    if [[ "$3" == shell && "$4" == pm ]]; then printf '%s' "$present"; else echo "adb $*"; fi
}
timeout() { echo "build $*"; }
wait_for_broadcast_idle() { echo "idle $1"; }
run_app_test() { echo "test $runner $1"; }
""" + function + "\nrun_timer_undo\necho $runner\n"
        for hosted, serial, present in [
            ("true", "emulator-test", ""), ("false", "emulator-test", ""),
            ("true", "physical", ""), ("true", "emulator-test", "package:com.gernalix.personalhub.qa20"),
        ]:
            with self.subTest(hosted=hosted, serial=serial, installed=bool(present)):
                result = subprocess.run(
                    ["bash", "-c", script], cwd=ROOT, timeout=10, text=True, capture_output=True,
                    env=dict(os.environ, GITHUB_ACTIONS=hosted, serial=serial, present=present),
                )
                if hosted == "true" and serial == "emulator-test" and not present:
                    self.assertEqual(0, result.returncode, result.stderr)
                    self.assertIn("-Ppersonalhub.qaSuffix=.qa20", result.stdout)
                    self.assertIn("test com.gernalix.personalhub.qa20.test/", result.stdout)
                    self.assertIn("TimerSessionUndoDeviceTest#foregroundUndo", result.stdout)
                    self.assertEqual("original", result.stdout.splitlines()[-1])
                else:
                    self.assertNotEqual(0, result.returncode)
                    self.assertEqual("", result.stdout)

    def test_successful_single_case_passes(self):
        result = self.run_ci_function()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("PASS Fixture#case", result.stdout)

    def test_skipped_or_ignored_case_is_not_evidence(self):
        for marker in ("INSTRUMENTATION_STATUS_CODE: -3", "INSTRUMENTATION_STATUS_CODE: -4"):
            result = self.run_ci_function(marker)
            self.assertNotEqual(0, result.returncode)
            self.assertNotIn("PASS Fixture#case", result.stdout)

    def test_cleanup_failure_after_ok_cannot_pass(self):
        result = self.run_ci_function("DELETE_FAILED_INTERNAL_ERROR")
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn("PASS Fixture#case", result.stdout)
        self.assertIn("FAIL-CLOSED", result.stderr)

    def test_runner_failure_after_ok_cannot_pass(self):
        result = self.run_ci_function("INSTRUMENTATION_FAILED: fixture crash")
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn("PASS Fixture#case", result.stdout)
        self.assertIn("FAIL-CLOSED", result.stderr)


if __name__ == "__main__":
    unittest.main()
