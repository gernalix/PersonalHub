"""Check one PersonalHub version step per integration, regardless of APK delivery."""
import os
import re
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def number(value: bytes) -> int:
    if not re.fullmatch(rb"[1-9][0-9]*\n", value):
        raise ValueError("NV.txt must contain a positive integer followed by one LF")
    return int(value)


def git(*args: str) -> bytes:
    return subprocess.check_output(["git", *args], cwd=ROOT, timeout=30)


def check(ref: str, before: str) -> str:
    integrating = ref == "refs/heads/main"
    if integrating:
        # The previous tip includes every earlier integration. HEAD^ may only
        # be a metadata commit in the current version.
        base = before
    elif ref.startswith("refs/heads/task/"):
        base = git("merge-base", "HEAD", "refs/remotes/origin/main").decode("ascii").strip()
    else:
        raise ValueError("Expected main or a task branch")
    if not re.fullmatch(r"[0-9a-f]{40}", base) or base == "0" * 40:
        raise ValueError("A complete base commit is required to verify NV")
    previous = number(git("cat-file", "blob", base + ":NV.txt"))
    current = number(git("cat-file", "blob", "HEAD:NV.txt"))
    if not integrating and current == previous:
        return f"NV {current} unchanged on work branch. Include +1 before integration."
    if current != previous + 1:
        raise ValueError(f"Expected NV {previous + 1} after {previous}, got {current}")
    stage = "integration" if integrating else "candidate"
    return f"NV {stage} verified: {previous} -> {current}"


if __name__ == "__main__":
    print(check(os.environ["GITHUB_REF"], os.environ["BEFORE_SHA"]))
