import tempfile
import unittest
import zipfile
from pathlib import Path

from artifact_size import compare, measure


class ArtifactSizeTest(unittest.TestCase):
    def test_compressed_bytes_reconcile_and_report_growth_by_abi(self):
        with tempfile.TemporaryDirectory() as directory:
            p = Path(directory) / "sample.apk"
            with zipfile.ZipFile(p, "w", zipfile.ZIP_DEFLATED) as z:
                z.writestr("classes2.dex", b"A" * 10000)
            before = measure(p)
            with zipfile.ZipFile(p, "a") as z:
                z.writestr("lib/arm64-v8a/libexample.so", bytes(3 * 1024**2))
            after = measure(p)
            self.assertLess(before["components"]["dex"][0], 10000)
            self.assertEqual(before["components"]["dex"][1], 10000)
            self.assertEqual(after["bytes"], after["archive_overhead"] +
                             sum(pair[0] for pair in after["components"].values()))
            change = compare(after, before)
            self.assertTrue(change["warning"])
            self.assertEqual(change["largest_increases"][0], ("lib/arm64-v8a/libexample.so", 3 * 1024**2))
            self.assertFalse(compare(before, after)["warning"])

    def test_bundle_metadata_is_separate_from_delivered_code(self):
        with tempfile.TemporaryDirectory() as directory:
            p = Path(directory) / "sample.aab"
            with zipfile.ZipFile(p, "w") as z:
                z.writestr("base/dex/classes.dex", b"code")
                z.writestr("BUNDLE-METADATA/debugsymbols/symbols", b"symbols")
            report = measure(p)
            self.assertEqual(report["components"]["dex"], [4, 4])
            self.assertEqual(report["components"]["BUNDLE-METADATA/debugsymbols"], [7, 7])
            with self.assertRaises(ValueError):
                compare(report, {"kind": "apk"})
