#!/usr/bin/env python3
"""Regressions for policy and release flags in the merged Play manifest."""
from pathlib import Path
import tempfile
import unittest
import xml.etree.ElementTree as ET
from check_play_manifest import ANDROID, validate_manifest

BASE = '''<manifest xmlns:android="http://schemas.android.com/apk/res/android"
 package="com.gernalix.personalhub">
 <uses-sdk android:targetSdkVersion="37"/>
 <application android:allowBackup="false"/>
</manifest>'''

class PlayManifestTest(unittest.TestCase):
    def validate(self, change=lambda root: None):
        root = ET.fromstring(BASE)
        change(root)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "AndroidManifest.xml"
            ET.ElementTree(root).write(path)
            return validate_manifest(path)

    def test_release_manifest_passes(self):
        self.assertEqual([], self.validate())

    def test_restricted_permissions_fail(self):
        for name in ("READ_CALL_LOG", "ACCESS_BACKGROUND_LOCATION", "USE_EXACT_ALARM", "FOREGROUND_SERVICE_LOCATION"):
            with self.subTest(permission=name):
                errors = self.validate(lambda root: ET.SubElement(root, "uses-permission", {
                    ANDROID + "name": "android.permission." + name}))
                self.assertTrue(any("forbidden permissions" in error for error in errors))

    def test_private_departure_service_is_forbidden_in_play(self):
        errors = self.validate(lambda root: ET.SubElement(root.find("application"), "service", {
            ANDROID + "name": "com.gernalix.luoghi.capsules.geofence.ActiveDepartureService"}))
        self.assertTrue(any("forbidden" in error.lower() for error in errors))

    def test_development_flags_fail(self):
        for flag in ("debuggable", "testOnly"):
            with self.subTest(flag=flag):
                self.assertTrue(self.validate(lambda root: root.find("application").set(ANDROID + flag, "true")))

    def test_backup_must_be_explicitly_disabled(self):
        self.assertTrue(self.validate(lambda root: root.find("application").attrib.pop(ANDROID + "allowBackup")))
        self.assertTrue(self.validate(lambda root: root.find("application").set(ANDROID + "allowBackup", "true")))

    def test_adaptive_restrictions_fail(self):
        for attribute, value in (("resizeableActivity", "false"),
                                 ("maxAspectRatio", "1.8"),
                                 ("minAspectRatio", "1.1"),
                                 ("screenOrientation", "portrait")):
            with self.subTest(attribute=attribute):
                self.assertTrue(self.validate(lambda root: ET.SubElement(
                    root.find("application"), "activity",
                    {ANDROID + "name": ".MainActivity", ANDROID + attribute: value})))
        self.assertTrue(self.validate(lambda root: root.find("application").set(
            ANDROID + "resizeableActivity", "false")))
        self.assertEqual([], self.validate(lambda root: ET.SubElement(
            root.find("application"), "activity",
            {ANDROID + "name": ".MainActivity", ANDROID + "screenOrientation": "fullUser"})))

    def test_wrong_package_and_stale_sdk_fail(self):
        self.assertTrue(self.validate(lambda root: root.set("package", "other.app")))
        self.assertTrue(self.validate(lambda root: root.find("uses-sdk").set(ANDROID + "targetSdkVersion", "36")))

if __name__ == "__main__":
    unittest.main()
