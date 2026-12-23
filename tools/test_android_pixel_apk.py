from __future__ import annotations

import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

import android_pixel_apk as installer


class AndroidPixelApkTests(unittest.TestCase):
    def test_resolve_apk_uses_gradle_output_metadata(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            apk = out / "46.apk"
            apk.write_bytes(b"apk")
            metadata = out / "output-metadata.json"
            metadata.write_text(json.dumps({"elements": [{"outputFile": "46.apk"}]}), encoding="utf-8")

            self.assertEqual(apk.resolve(), installer.resolve_apk(metadata))

    def test_resolve_apk_rejects_ambiguous_outputs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            for name in ("a.apk", "b.apk"):
                (out / name).write_bytes(b"apk")
            metadata = out / "output-metadata.json"
            metadata.write_text(
                json.dumps({"elements": [{"outputFile": "a.apk"}, {"outputFile": "b.apk"}]}),
                encoding="utf-8",
            )

            with self.assertRaisesRegex(installer.PixelApkError, "exactly one"):
                installer.resolve_apk(metadata)

    def test_invalid_apk_version_blocks_before_pixel_contact(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            (out / "64.apk").write_bytes(b"apk")
            metadata = out / "output-metadata.json"
            metadata.write_text(json.dumps({"elements": [{"outputFile": "64.apk"}]}), encoding="utf-8")
            with mock.patch.object(
                installer.verify_apk_version,
                "verify_final_apk",
                side_effect=installer.verify_apk_version.ApkVersionError("APK version mismatch"),
            ):
                with mock.patch.object(installer, "resolve_pixel") as resolve_pixel:
                    with mock.patch("sys.stdout", new_callable=io.StringIO) as output:
                        self.assertEqual(2, installer.main(["install", "--metadata", str(metadata)]))
                    resolve_pixel.assert_not_called()
                    self.assertIn("APK version mismatch", output.getvalue())

    def test_preview_requires_private_offline_package(self) -> None:
        version = (installer.ROOT / "NV.txt").read_text().strip()
        app = installer.PREVIEW_PACKAGE
        manifest = f"""<manifest xmlns:android="http://schemas.android.com/apk/res/android"
            package="{app}" android:versionCode="{version}" android:versionName="{version}">
            <application android:name="com.gernalix.personalhub.PreviewApplication" android:allowBackup="false">
            <activity android:name="com.gernalix.personalhub.PreviewActivity" android:exported="true">
              <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
              </intent-filter>
            </activity>
            <provider android:name="Provider" android:authorities="{app}.fileprovider" android:exported="false"/>
            </application></manifest>"""
        with mock.patch.object(installer.verify_apk_version, "_apkanalyzer", return_value="analyzer"), \
                mock.patch.object(installer.subprocess, "run") as run:
            run.return_value.stdout = manifest
            installer.verify_preview_b(Path("demo.apk"))
            for unsafe in (
                manifest.replace(app, "com.gernalix.personalhub"),
                manifest.replace(app, "com.gernalix.personalhub.qa1191220"),
                manifest.replace('allowBackup="false"', 'allowBackup="true"'),
                manifest.replace('application android:', 'application android:debuggable="true" android:'),
                manifest.replace(f'{app}.fileprovider', 'com.gernalix.personalhub.fileprovider'),
                manifest.replace('</manifest>', '<uses-permission android:name="android.permission.INTERNET"/></manifest>'),
                manifest.replace('</application>', '<service android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"/></application>'),
                manifest.replace('</application>', '<activity android:exported="true"/></application>'),
                manifest.replace('</application>', '<receiver android:exported="true"/></application>'),
                manifest.replace('</application>', '<service android:exported="true"/></application>'),
                manifest.replace('android:exported="false"', 'android:exported="true"'),
                manifest.replace('<activity ', '<activity-alias ').replace('</activity>', '</activity-alias>'),
                manifest.replace('android:exported="false"', ''),
                manifest.replace('android.intent.action.MAIN', 'android.intent.action.VIEW'),
                manifest.replace('android.intent.category.LAUNCHER', 'android.intent.category.DEFAULT'),
                manifest.replace('</intent-filter>', '<data android:scheme="https"/></intent-filter>'),
                manifest.replace('</activity>', '<intent-filter/></activity>'),
                manifest.replace('<activity ', '<activity android:enabled="false" '),
                manifest.replace('</manifest>', '<instrumentation/></manifest>'),
            ):
                run.return_value.stdout = unsafe
                with self.assertRaises(installer.PixelApkError):
                    installer.verify_preview_b(Path("demo.apk"))

    def test_preview_never_replaces_an_existing_package_or_installs_to_another_user(self) -> None:
        with mock.patch.dict(installer.os.environ, ANDROID_SERIAL="verified"), \
                mock.patch.object(installer.preflight, "resolve_tool", return_value="adb"), \
                mock.patch.object(installer.preflight, "run_adb") as owner, \
                mock.patch.object(installer.subprocess, "run") as run:
            apk = Path("/tmp/preview.apk")
            owner.return_value = subprocess.CompletedProcess([], 0, "10", "")
            for target in ("wrong", "verified"):
                with self.assertRaises(installer.PixelApkError):
                    installer.install(apk, target, preview=True)
            run.assert_not_called()
            owner.return_value = subprocess.CompletedProcess([], 0, "0", "")
            run.return_value = subprocess.CompletedProcess([], 0, "Success", "")
            installer.install(apk, "verified", preview=True)
            self.assertEqual(["adb", "-s", "verified", "install", "-R", "--user", "0", str(apk)], run.call_args.args[0])

    def test_resolve_pixel_requires_physical_pixel(self) -> None:
        with mock.patch.object(
            installer.preflight,
            "select_target",
            return_value={"status": "ok", "target": {"kind": "pixel", "serial": "pixel-serial", "model": "Pixel_8a"}},
        ) as select:
            target = installer.resolve_pixel(timeout_s=12)

        self.assertEqual("pixel-serial", target["serial"])
        select.assert_called_once_with("pixel", False, timeout_s=12)

    def test_install_is_serial_scoped_and_honors_timeout(self) -> None:
        completed = subprocess.CompletedProcess([], 0, "Success\n", "")
        with mock.patch.object(installer.preflight, "resolve_tool", return_value="/sdk/adb") as resolve_tool:
            with mock.patch.object(installer.subprocess, "run", return_value=completed) as run:
                detail = installer.install(Path("/tmp/46.apk"), "pixel-serial", timeout_s=180)

        self.assertEqual("Success", detail)
        resolve_tool.assert_called_once_with("adb")
        run.assert_called_once_with(
            ["/sdk/adb", "-s", "pixel-serial", "install", "-r", "/tmp/46.apk"],
            text=True,
            capture_output=True,
            check=False,
            timeout=180.0,
        )

    def test_paired_rollback_explicitly_allows_apk_downgrade(self) -> None:
        completed = subprocess.CompletedProcess([], 0, "Success\n", "")
        with mock.patch.object(installer.preflight, "resolve_tool", return_value="/sdk/adb"):
            with mock.patch.object(installer.subprocess, "run", return_value=completed) as run:
                installer.install(Path("/tmp/previous.apk"), "pixel-serial", paired_rollback=True)
        self.assertEqual(["/sdk/adb", "-s", "pixel-serial", "install", "-r", "-d", "/tmp/previous.apk"], run.call_args.args[0])

    def test_install_timeout_is_reported_without_retry(self) -> None:
        with mock.patch.object(installer.preflight, "resolve_tool", return_value="/sdk/adb"):
            with mock.patch.object(
                installer.subprocess,
                "run",
                side_effect=subprocess.TimeoutExpired(cmd=["/sdk/adb"], timeout=90),
            ) as run:
                with self.assertRaisesRegex(installer.PixelApkError, "adb_timeout"):
                    installer.install(Path("/tmp/47.apk"), "pixel-serial", timeout_s=90)
        self.assertEqual(run.call_count, 1)


if __name__ == "__main__":
    unittest.main()
