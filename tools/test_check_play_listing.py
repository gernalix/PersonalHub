#!/usr/bin/env python3
"""Local geometry/coverage checks; fixture PNGs are never store assets."""
from pathlib import Path
import struct
import tempfile
import unittest
import zlib

from check_play_listing import check_foldable_screenshots


def fixture_png(path, width, height, color=2):
    def chunk(kind, data):
        return (struct.pack(">I", len(data)) + kind + data
                + struct.pack(">I", zlib.crc32(kind + data) & 0xffffffff))
    channels = 4 if color == 6 else 3
    scanlines = (b"\0" * (1 + width * channels)) * height
    path.write_bytes(b"\x89PNG\r\n\x1a\n"
                     + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, color, 0, 0, 0))
                     + chunk(b"IDAT", zlib.compress(scanlines))
                     + chunk(b"IEND", b""))


class FoldableListingTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.folder = Path(self.temp.name)

    def capture(self, name, width, height, color=2):
        fixture_png(self.folder / (name + ".png"), width, height, color)

    def complete(self):
        self.capture("square", 2106, 2106)
        self.capture("inner", 2688, 2016)
        self.capture("outer", 1260, 2016)

    def test_three_required_formats_pass(self):
        self.complete()
        self.assertEqual(3, check_foldable_screenshots(self.folder))
        self.capture("optional-landscape", 2016, 1260)
        self.assertEqual(4, check_foldable_screenshots(self.folder))

    def test_missing_assets_fail(self):
        with self.assertRaisesRegex(ValueError, "expected 3"):
            check_foldable_screenshots(self.folder)

    def test_three_images_with_missing_ratio_fail(self):
        self.complete()
        self.capture("outer", 2106, 2106)
        with self.assertRaisesRegex(ValueError, "10:16"):
            check_foldable_screenshots(self.folder)

    def test_wrong_ratio_and_alpha_fail(self):
        self.complete()
        self.capture("extra", 1080, 1920)
        with self.assertRaisesRegex(ValueError, "invalid foldable"):
            check_foldable_screenshots(self.folder)
        self.capture("extra", 2106, 2106, 6)
        with self.assertRaisesRegex(ValueError, "invalid foldable"):
            check_foldable_screenshots(self.folder)


if __name__ == "__main__":
    unittest.main()
