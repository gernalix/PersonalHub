"""Checks for the opt-in Android runner and individual instrumentation receipts."""
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, call, patch

import ci_optional_android as driver
import ci_optional_addresses as addresses
import ci_optional_restore as restore


class Guards(unittest.TestCase):
    def test_require_one_online_emulator(self):
        devices = "List of devices attached\nemulator-5554\tdevice\n"
        self.assertEqual(driver.serial_for(devices), "emulator-5554")
        for value in (devices + "usb\tdevice", devices + "emulator-5556\toffline",
                      devices.replace("emulator-5554", "usb"), devices.replace("device\n", "offline\n"), ""):
            with self.subTest(value=value), self.assertRaises(RuntimeError):
                driver.serial_for(value)

    def test_never_select_a_device_elsewhere(self):
        with patch.dict(os.environ, {"RUNNER_ENVIRONMENT": "self-hosted"}), patch.object(driver, "run") as run:
            with self.assertRaises(RuntimeError):
                driver.Guest(None)
            run.assert_not_called()

    def test_map_wizard_blocks_the_underlying_menu_and_only_allows_dismissal(self):
        from ci_optional_map import onboarding

        def node(name, label="", package="net.osmand"):
            return {"package": package, "resource-id": package + ":id/" + name, "text": label, "enabled": "true"}

        menu = node("map_menu_button")
        terms = node("terms_of_service_description")
        skip = node("skip_button", "SKIP DOWNLOAD")
        self.assertEqual(onboarding([menu]), (None, True))
        self.assertEqual(onboarding([menu, terms, skip]), (skip, False))
        for button in (node("skip_button", "Continue"), node("skip_button", "Download"),
                       node("actions_button", "Accept"), node("skip_button", "Skip", "other")):
            self.assertEqual(onboarding([menu, terms, button]), (None, False))
        controller = "com.android.permissioncontroller"
        self.assertEqual(onboarding([menu, node("permission_allow_button", "Allow", controller)]), (None, False))

    def test_home_recovery_can_only_precede_install_on_a_fresh_emulator(self):
        guest = Mock(contexts={}, serial="emulator-5554")
        restore.prepare_home(guest, ["stall/test", "stall/other"])
        guest.shell.assert_not_called()
        with patch.object(restore, "hosted", return_value=False), self.assertRaises(RuntimeError):
            restore.prepare_home(guest, ["stall/launcher"])
        with patch.object(restore, "hosted", return_value=True):
            for serial, contexts in [("usb", {}), ("emulator-5554", {"test": 1})]:
                guest.serial, guest.contexts = serial, contexts
                with self.assertRaises(RuntimeError):
                    restore.prepare_home(guest, ["stall/launcher"])
        guest.shell.assert_not_called()

    def test_home_restart_waits_for_a_new_process_without_restarting_it_twice(self):
        guest = Mock(contexts={}, serial="emulator-5554")
        snapshots = iter(["1234", "1234", "", "", "5678"])

        def command(value, **kwargs):
            if value == "pidof com.android.launcher3 || true":
                return next(snapshots)
            if value.startswith("am start -W "):
                return "Status: ok"
            return {"getprop ro.kernel.qemu": "1", "getprop ro.hardware": "ranchu",
                    "getprop ro.build.version.sdk": "35", "am get-current-user": "0"}.get(value, "")

        guest.shell.side_effect = command
        with patch.object(restore, "hosted", return_value=True), patch.object(restore.time, "sleep") as pause:
            with patch("builtins.print"):
                restore.prepare_home(guest, ["stall/launcher"])
        commands = [call.args[0] for call in guest.shell.call_args_list]
        self.assertEqual(commands.count("am force-stop --user 0 com.android.launcher3"), 1)
        self.assertEqual(sum(cmd.startswith("am start -W ") for cmd in commands), 1)
        self.assertEqual(pause.call_count, 2)
        self.assertEqual(list(snapshots), [])

    def test_alarm_restart_waits_for_exit_without_cancelling_the_alarm(self):
        guest = Mock(contexts={driver.APP: object()})
        guest.shell.side_effect = ["", "222", "222", ""]
        with patch.object(driver.time, "monotonic", side_effect=[0, 1, 4]), patch.object(driver.time, "sleep"):
            driver.stop_alarm_owner(guest, driver.APP)
        probe = call(f"pidof {driver.APP} || true", timeout=5)
        self.assertEqual(guest.shell.call_args_list, [call("am kill " + driver.APP), probe, probe, probe])

    def test_alarm_restart_requires_an_owned_qa_process_and_observed_exit(self):
        guest = Mock(contexts={"other": object()})
        for package in (driver.APP, "other"):
            with self.assertRaises(RuntimeError):
                driver.stop_alarm_owner(guest, package)
        guest.shell.assert_not_called()
        guest.contexts = {driver.APP: object()}
        guest.shell.side_effect = ["", "222", "222"]
        with patch.object(driver.time, "monotonic", side_effect=[0, 1, 10]), patch.object(driver.time, "sleep"):
            with self.assertRaisesRegex(RuntimeError, "Alarm owner still running"):
                driver.stop_alarm_owner(guest, driver.APP)

    def test_bundle_event_owner_excludes_free_text(self):
        launcher = f"I/am_anr  (  584): [0,42,com.android.launcher3,0,waiting on {driver.MESSAGES}]\n"
        test = f"I/am_crash(  584): [0,55,{driver.MESSAGES}:aux,0,com.android.launcher3,private]\n"
        self.assertEqual(["stall/launcher"], restore.process_events(launcher))
        self.assertEqual(["crash/test", "stall/launcher"], restore.process_events(launcher + test))
        self.assertEqual(["stall/other"], restore.process_events("I/am_anr: [0,123,example,0,private]"))

    def test_exact_passing_case_required(self):
        output = ("INSTRUMENTATION_STATUS: class=Example\nINSTRUMENTATION_STATUS: test=sample\n"
                  "INSTRUMENTATION_STATUS_CODE: 0\nOK (1 test)\nINSTRUMENTATION_CODE: -1\n")
        driver.verify_case(output, "Example#sample")
        for bad in (output.replace("sample", "another"), output.replace("CODE: 0", "CODE: -3"),
                    output.replace("CODE: 0", "CODE: -4"), output.replace("CODE: 0", "CODE: -2"),
                    output + output,
                    output.replace("1 test", "0 tests"), output.split("OK")[0], ""):
            with self.assertRaises(RuntimeError):
                driver.verify_case(bad, "Example#sample")

    def test_selectors_exist_and_are_emulator_only(self):
        root = Path(__file__).resolve().parents[1]
        sources = list(root.glob("**/src/androidTest/java/**/*.kt")) + list(root.glob("**/src/androidTest/java/**/*.java"))
        classes = {}
        for file in sources:
            code = file.read_text()
            for cls in re.findall(r"\bclass (\w+)", code):
                classes.setdefault(cls, []).append(code)
        cases = [case for group in driver.CASES.values() for case in group]
        self.assertEqual(len(set(cases)), len(cases))
        for case in cases:
            with self.subTest(case=case):
                cls, method = case.split("#")
                self.assertNotIn("Pixel", cls)
                self.assertNotIn("Physical", method)
                self.assertEqual(len(classes.get(cls, [])), 1)
                self.assertRegex(classes[cls][0], rf"\b(?:void|fun)\s+{method}\s*\(")

    def test_conditional_suites_have_a_hosted_runner_or_explicit_device_boundary(self):
        root = Path(__file__).resolve().parents[1]
        runners = [root / ".github/workflows/backup-compatibility.yml"]
        runners.extend((root / "tools").glob("ci_optional_*.py"))
        selections = "\n".join(path.read_text() for path in runners)
        # Keep new opt-ins visible for review without ever auto-running a class.
        restricted = {
            "DataBridgeTransportSetup": 'Build.DEVICE == "akita"',
            "GoogleServicesCutoverDeviceTest": '"Canonical application required"',
        }
        guard = re.compile(r"\b(?:assumeTrue|assumeFalse|assumeNotNull|assumeThat|assumeNoException)\s*\(|@(?:Ignore|Disabled)\b")
        for source_set in ("androidTest", "test"):
            for path in root.glob(f"**/src/{source_set}/**/*"):
                if path.suffix not in (".kt", ".java"):
                    continue
                code = path.read_text()
                if not guard.search(code):
                    continue
                with self.subTest(path=path.relative_to(root)):
                    if path.stem in restricted:
                        self.assertIn(restricted[path.stem], code)
                        self.assertNotIn(path.stem, selections)
                    else:
                        name = "SyntheticStorageFixture" if path.stem == "SyntheticAttachmentFolder" else path.stem
                        self.assertIn(name, selections, "Classify the new conditional test and verify how it runs")

    def test_export_observations_must_be_complete_and_verified(self):
        import ci_optional_exports as exports

        rows = [dict(kind="baseline" if arm == "baseline" else "export", sample=f"{size}/{load}/{arm}/{rep}",
                     wall_ms=2, published_bytes=32, validated=True)
                for size in (50, 150, 500) for load in ("light", "moderate", "intensive")
                for arm in ("plain", "age", "baseline") for rep in (1, 2, 3)]
        with tempfile.TemporaryDirectory() as folder, patch.object(exports, "run") as run:
            source = Path(folder) / "measurements.jsonl"
            for bad in (rows[:-1], [rows[1], *rows[1:]], [dict(rows[0], validated=False), *rows[1:]]):
                source.write_text("".join(json.dumps(row) + "\n" for row in bad))
                with self.assertRaises(RuntimeError):
                    exports.verify_matrix(source, "QA")
            run.assert_not_called()

    def test_only_plugin_lookup_uses_the_longer_retry(self):
        from unittest.mock import MagicMock

        def process(output, status=1):
            child = MagicMock()
            child.__enter__.return_value = child
            child.stdout = [output]
            child.returncode = status
            return child

        missing = "could not resolve plugin artifact"
        with patch.object(driver.subprocess, "Popen") as start, patch.object(driver.time, "sleep") as pause, \
                patch("builtins.print"):
            start.side_effect = [process(missing), process(missing), process("BUILD SUCCESSFUL", 0)]
            driver.assemble(["./gradlew", ":app:assembleQa"], Path("."))
            self.assertEqual(3, start.call_count)
            direct = "-Dpersonalhub.directCentral=true"
            self.assertEqual([False, True, False],
                             [direct in call.args[0] for call in start.call_args_list])
            self.assertEqual(2, pause.call_count)
            self.assertGreaterEqual(pause.call_args.args[0], 180)
            start.reset_mock()
            pause.reset_mock()
            start.side_effect = [process("Kotlin compilation error")]
            with self.assertRaises(RuntimeError):
                driver.assemble(["./gradlew", ":app:assembleQa"], Path("."))
            start.assert_called_once()
            pause.assert_not_called()

    def test_workflow_and_registry_are_wired_to_executable_cases(self):
        root = Path(__file__).resolve().parents[1]
        workflow = (root / ".github/workflows/optional-tests.yml").read_text()
        choices = re.findall(r"^          - ([\w-]+)$", workflow, re.M)
        groups = ["addresses", *driver.SUITES, *driver.GEO, *driver.CASES, *driver.DRILLS]
        self.assertCountEqual(choices, ["all", *groups])
        matrix = next(line for line in workflow.splitlines() if line.startswith("        suite: ${{ fromJSON("))
        all_groups = json.loads(matrix.rsplit("|| '", 1)[1].split("'", 1)[0])
        self.assertCountEqual(all_groups, groups)
        self.assertEqual(len(set(groups)), len(groups))
        required = (root / "tools/run_ci_instrumentation.sh").read_text()
        selected = {case for group in driver.CASES.values() for case in group}
        table_map = root / "app/src/androidTest/assets/persistence_table_registry.tsv"
        rows = [line.split("\t") for line in table_map.read_text().splitlines() if line and not line.startswith("#")]
        self.assertGreater(len(rows), 0)
        self.assertEqual(len({name for name, _ in rows}), len(rows))
        for table, probe in rows:
            with self.subTest(table=table):
                self.assertRegex(probe, r"^\w+#\w+$")
                self.assertTrue(probe in selected or probe in required, probe)

    def test_must_distinguish_restarts_from_ordinary_failures(self):
        output = ("INSTRUMENTATION_STATUS: test=phase\nINSTRUMENTATION_STATUS_CODE: 1\n"
                  "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\n")
        with patch("builtins.print"):
            restore.interrupted(subprocess.CompletedProcess([], 2, output), "phase")
        for code, text in [(0, output), (124, output), (2, ""), (2, output + "FAILURES!!!"),
                           (2, output + "INSTRUMENTATION_STATUS_CODE: -2")]:
            with self.assertRaises(RuntimeError):
                restore.interrupted(subprocess.CompletedProcess([], code, text), "phase")

    def test_jvm_report_must_include_the_address_import(self):
        cases = "".join(f'<testcase classname="{addresses.CLASS}" name="{name}"></testcase>'
                        for name in addresses.EXPECTED)
        with tempfile.TemporaryDirectory() as folder:
            report = Path(folder) / "report.xml"
            report.write_text(f"<testsuite>{cases}</testsuite>")
            with patch("builtins.print"):
                addresses.check_report(report)
            for bad in ("", cases + cases, cases.replace("</testcase>", "<skipped/></testcase>", 1),
                        cases.replace(addresses.CLASS, "WrongClass"), cases.replace("</testcase>", "<error/></testcase>")):
                report.write_text(f"<testsuite>{bad}</testsuite>")
                with self.assertRaises(RuntimeError):
                    addresses.check_report(report)
