"""Preserve the logical viewport with a smaller framebuffer on disposable AVDs."""
import argparse
import os
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cloud", action="store_true", help="Prepare a task-owned Codex Cloud AVD")
    args = parser.parse_args()
    if args.cloud:
        android_home = Path(os.environ["ANDROID_USER_HOME"]).resolve(strict=True)
        avd_home = Path(os.environ["ANDROID_AVD_HOME"]).resolve(strict=True)
        config = (avd_home / "Pixel_8a.avd/config.ini").resolve(strict=True)
        if not avd_home.is_relative_to(android_home) or not config.is_relative_to(avd_home):
            raise SystemExit("Cloud AVD configuration must stay under the task's Android directories")
        for directory in (android_home, avd_home, config.parent):
            if directory.stat().st_uid != os.getuid() or directory.stat().st_mode & 0o077:
                raise SystemExit("Cloud AVD directories must be task-owned and private")
    else:
        if os.environ.get("GITHUB_ACTIONS") != "true":
            raise SystemExit("Use --cloud for a task-owned Codex Cloud AVD")
        config = Path(os.environ["ANDROID_AVD_HOME"]) / "test.avd" / "config.ini"
    original = config.read_text().splitlines()
    updates = {
        "hw.lcd.width": "720", "hw.lcd.height": "1600", "hw.lcd.density": "280",
        "skin.name": "720x1600", "skin.path": "_no_skin", "skin.dynamic": "yes",
    }
    if args.cloud:
        updates.update({"hw.cpu.ncore": "3", "hw.ramSize": "3072", "disk.dataPartition.size": "4G"})
        if "tag.id=google_apis_playstore" in original:
            updates["PlayStore.enabled"] = "yes"
    lines = [line for line in original
             if line.split("=", 1)[0].strip() not in updates]
    config.write_text("\n".join(lines + [f"{key}={value}" for key, value in updates.items()]) + "\n")
    print("CI display prepared: 720x1600 at 280dpi; original logical viewport preserved")


if __name__ == "__main__":
    main()
