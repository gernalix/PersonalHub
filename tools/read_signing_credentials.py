#!/usr/bin/env python3
"""Private stdout protocol for Gradle: consume only through a captured pipe."""
import json
import os
from pathlib import Path
import resource
import stat
import subprocess
import sys

FIELDS = ("ANDROID_SHARED_STORE_FILE", "ANDROID_SHARED_STORE_PASSWORD",
          "ANDROID_SHARED_KEY_ALIAS", "ANDROID_SHARED_KEY_PASSWORD")


def read_signing(*, play=False):
    runtime = Path.home() / ".local/bin/op-credential"
    reference = "FEDORA_ANDROID_PLAY_SIGNING_ENV" if play else "FEDORA_ANDROID_SIGNING_ENV"
    command = [str(runtime), "--ref", reference]
    for name in FIELDS:
        command += ["--var", name]
    # The scoped runtime strips the bootstrap token; selected values only enter
    # this short-lived child, never the Gradle daemon's inherited environment.
    child = "import json,os; print(json.dumps({k:os.environ[k] for k in " + repr(FIELDS) + "}))"
    env = {k: os.environ[k] for k in ("HOME", "USER", "LOGNAME", "LANG", "XDG_RUNTIME_DIR",
                                      "DBUS_SESSION_BUS_ADDRESS") if k in os.environ}
    try:
        result = subprocess.run(command + ["--", sys.executable, "-IBS", "-c", child],
                                capture_output=True, text=True, stdin=subprocess.DEVNULL,
                                env=dict(env, PATH="/usr/bin:/bin"), timeout=60)
    except (OSError, ValueError, subprocess.SubprocessError):
        raise RuntimeError("signing_vault_unavailable") from None
    if result.returncode:
        raise RuntimeError("signing_vault_unavailable")
    try:
        values = json.loads(result.stdout)
    except (TypeError, ValueError):
        raise RuntimeError("signing_fields_incomplete") from None
    if (not isinstance(values, dict) or set(values) != set(FIELDS)
            or any(not isinstance(v, str) or not v or any(c in v for c in "\0\r\n")
                   for v in values.values())):
        raise RuntimeError("signing_fields_incomplete")
    return values


if __name__ == "__main__":
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    # Gradle uses ProcessBuilder.PIPE. Reject direct output to files and terminals.
    output = os.fstat(sys.stdout.fileno())
    if (not stat.S_ISFIFO(output.st_mode) or output.st_uid != os.getuid()
            or os.readlink("/proc/self/fd/1") != f"pipe:[{output.st_ino}]"):
        raise SystemExit("Signing protocol requires a private captured pipe.")
    try:
        if sys.argv[1:] not in ([], ["--play"]):
            raise RuntimeError("unsupported_signing_mode")
        print(json.dumps(read_signing(play=sys.argv[1:] == ["--play"])))
    except Exception:
        raise SystemExit("Canonical signing unavailable from 1Password.") from None
