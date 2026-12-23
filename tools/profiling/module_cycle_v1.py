"""Pixel-only, warm-process module cycle v1. Owns navigation only.

Run inside a verified exclusive notification window. One new output file per run.
"""
import argparse
import datetime
import json
from pathlib import Path
import re
import subprocess
import time

PACKAGE = "com.gernalix.personalhub"
MODULES = (("Timer", "com.example.multitimetracker.MainActivity"),
           ("WordPulse", "com.wordpulse.app.MainActivity"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    adb = ["adb", "-s", args.serial, "shell"]
    def shell(*command):
        return subprocess.check_output(adb + list(command), text=True, timeout=15).strip()

    def guard():
        if (shell("getprop", "ro.product.device") != "akita"
                or shell("am", "get-current-user") != "0"):
            raise RuntimeError("Pixel identity or Android user changed")
        if not re.search(r"(?m)^\s*showing=false\s*$", shell("dumpsys", "window", "policy")):
            raise RuntimeError("keyguard active or unavailable")

    with args.out.open("x") as log:
        def event(kind, **fields):
            print(json.dumps(dict(event=kind, utc=datetime.datetime.now(datetime.timezone.utc).isoformat(),
                                  mono=time.monotonic(), **fields)), file=log, flush=True)

        def home():
            guard()
            shell("am", "start", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME")

        home()
        event("baseline_start")
        time.sleep(5)
        for rep in range(1, 4):
            for module, target in MODULES:
                guard()
                component = f"{PACKAGE}/.shortcut.{module}ShortcutActivity"
                event("launch", module=module, repetition=rep)
                result = shell("am", "start", "-W", "-n", component)
                # Restrict the evidence to ActivityManager fields for this launch.
                fields = dict(re.findall(r"(?m)^(Status|Activity|LaunchState|TotalTime|WaitTime):\s*(.*)$", result))
                event("result", module=module, repetition=rep, **fields)
                if fields.get("Status") != "ok":
                    raise RuntimeError("ActivityManager did not confirm launch")
                resumed = shell("dumpsys", "activity", "activities")
                if not any(PACKAGE + "/" in s and (target in s or module + "ShortcutActivity" in s)
                           for s in resumed.splitlines() if "topResumedActivity=" in s):
                    raise RuntimeError("requested module not foreground")
                time.sleep(2)
                home()
                event("home", module=module, repetition=rep)
                time.sleep(2)
        event("background_start")
        time.sleep(15)
        event("end")


if __name__ == "__main__":
    main()
