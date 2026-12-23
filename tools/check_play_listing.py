#!/usr/bin/env python3
"""Check local Play text and image requirements, not Console acceptance."""
from pathlib import Path
import struct
import sys


def png(path):
    data = path.read_bytes()
    if data[:8] != b'\x89PNG\r\n\x1a\n' or data[12:16] != b'IHDR':
        raise ValueError(f'{path}: expected PNG')
    width, height, depth, color = struct.unpack('>IIBB', data[16:26])
    if depth != 8:
        raise ValueError(f'{path}: expected 8-bit channels')
    return width, height, color


# Google Play November 18, 2026 adaptive listing requirements (April 2027).
REQUIRED_FOLDABLE_RATIOS = {(1, 1), (4, 3), (10, 16)}
ALLOWED_FOLDABLE_RATIOS = REQUIRED_FOLDABLE_RATIOS | {(16, 10)}


def check_foldable_screenshots(folder):
    screenshots = sorted(folder.glob('*.png'))
    if not 3 <= len(screenshots) <= 8:
        raise ValueError(f'{folder}: expected 3..8 real foldable screenshots, found {len(screenshots)}')
    seen = set()
    for path in screenshots:
        width, height, color = png(path)
        ratio = next(((w, h) for w, h in ALLOWED_FOLDABLE_RATIOS
                      if width * h == height * w), None)
        if (not 320 <= min(width, height) or max(width, height) > 3840
                or color != 2 or ratio is None or path.stat().st_size > 8 * 1024 * 1024):
            raise ValueError(f'{path}: invalid foldable screenshot dimensions, ratio, size or RGB format')
        seen.add(ratio)
    missing = REQUIRED_FOLDABLE_RATIOS - seen
    if missing:
        raise ValueError(f'{folder}: missing required foldable ratios: '
                         + ', '.join(f'{w}:{h}' for w, h in sorted(missing)))
    return len(screenshots)


def check(root):
    for locale in ('en-US', 'it-IT'):
        folder = root / 'fastlane/metadata/android' / locale
        for name, limit in (('title', 30), ('short_description', 80), ('full_description', 4000)):
            text = (folder / (name + '.txt')).read_text().strip()
            if not 1 <= len(text) <= limit:
                raise ValueError(f'{locale}/{name}: expected 1..{limit} characters')
        icon = folder / 'images/icon.png'
        if png(icon) != (512, 512, 6) or icon.stat().st_size > 1024 * 1024:
            raise ValueError(f'{icon}: expected 512x512 RGBA PNG, <= 1024 KiB')
        graphic = folder / 'images/featureGraphic.png'
        if png(graphic) != (1024, 500, 2):
            raise ValueError(f'{graphic}: expected 1024x500 RGB PNG')
        screenshots = sorted((folder / 'images/phoneScreenshots').glob('*.png'))
        if not 2 <= len(screenshots) <= 8:
            raise ValueError(f'{locale}: expected 2..8 real phone screenshots, found {len(screenshots)}')
        for path in screenshots:
            width, height, color = png(path)
            if min(width, height) < 320 or max(width, height) > 3840 or max(width, height) > 2 * min(width, height) or color != 2:
                raise ValueError(f'{path}: invalid screenshot dimensions or RGB format')
        foldables = check_foldable_screenshots(folder / 'images/foldableScreenshots')
        print(f'PLAY_LISTING_LOCALE=PASS locale={locale} phone={len(screenshots)} foldable={foldables}')


if __name__ == '__main__':
    try:
        check(Path.cwd())
    except (OSError, ValueError, struct.error) as exc:
        print('PLAY_LISTING=FAIL ' + str(exc), file=sys.stderr)
        sys.exit(1)
    print('PLAY_LISTING=PASS local text/image requirements only')
