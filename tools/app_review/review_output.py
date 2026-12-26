"""Write a bounded visual report of synthetic test screens to the job log.

Only callable from this task's public hosted test runs. No source images from
outside the known test output, no user devices, no EXIF, no uploaded artifacts.
"""
import base64
import hashlib
import io
import json
import os
from pathlib import Path
import re
import sys
import textwrap

from PIL import Image

PRODUCTS = {"notifications", "people", "places", "sesso", "shipments", "soldi", "substances", "timer", "wordpulse"}


def emit(kind: str) -> None:
    repo = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())["repository"]
    if (os.environ["RUNNER_ENVIRONMENT"] != "github-hosted" or repo["visibility"] != "public"
            or os.environ["GITHUB_EVENT_NAME"] != "push"
            or os.environ["GITHUB_REF"] != "refs/heads/task/standalone-settings-20261226"):
        raise ValueError("This report is limited to the public review branch")
    directory = Path(os.environ["RUNNER_TEMP"]) / {"android": "settings-review", "proposal": "interface-review"}[kind]
    if directory.is_symlink() or not directory.is_dir():
        raise ValueError("Missing test output")
    total = 0
    paths = sorted(directory.glob("*.png"))
    if not 1 <= len(paths) <= 68:
        raise ValueError("Unexpected capture count")
    for path in paths:
        product, _, screen = path.stem.partition("-")
        if (path.is_symlink() or product not in PRODUCTS or not re.fullmatch(r"[0-9]{2}-[a-z]+", screen)
                or path.stat().st_size > 4_000_000):
            raise ValueError("Unexpected capture")
        with Image.open(path, formats=("PNG",)) as image:
            if image.width > 2400 or image.height > 3200:
                raise ValueError("Unexpected dimensions")
            # Limit report size while keeping phone text legible. Never include metadata.
            out = image.convert("RGB")
            out.info.clear()
            out.thumbnail((480, 1200), Image.Resampling.LANCZOS)
            encoded = io.BytesIO()
            out.save(encoded, format="WEBP", quality=91, method=5)
        buf = encoded.getvalue()
        total += len(buf)
        if total > 2_500_000:
            raise ValueError("Review samples exceed their size budget")
        print(f"::group::Synthetic UI · {path.stem}")
        print("SCREEN", kind, path.stem, len(buf), hashlib.sha256(buf).hexdigest())
        # Fixed chunks keep the image data separate from annotations and workflow commands.
        for part in textwrap.wrap(base64.b64encode(buf).decode("ascii"), width=4096):
            print("PIXELS", part)
        print("END-SCREEN")
        print("::endgroup::")
    print(f"Visual report from {len(paths)} synthetic screens ({total} bytes)")


if __name__ == "__main__":
    emit(sys.argv[1])
