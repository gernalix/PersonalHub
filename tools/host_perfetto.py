#!/usr/bin/python3 -I
"""Stage the host Perfetto tools or run a retained audit with the FEU runtime."""
import argparse
import ast
import fcntl
from hashlib import sha256
import os
from pathlib import Path
import platform
import re
import stat
import subprocess
import sys
from urllib.parse import urlsplit
from urllib.request import urlopen


ROOT = Path(__file__).resolve().parents[1]
SHELL = Path(".perfetto-bin/trace_processor_shell")
HOST = "commondatastorage.googleapis.com"
AUDITS = {"trace": ROOT / "tools/perfetto/analyze_trace.py",
          "capture": ROOT / "tools/perfetto/analyze_capture.py"}
SMOKE = """
import json
from pathlib import Path
import sys
from perfetto.trace_processor import TraceProcessor, TraceProcessorConfig

assert sys.prefix == sys.base_prefix
trace = Path("/tmp/test.json")
trace.write_text(json.dumps({"traceEvents": [{"ph": "X", "name": "PH.fixture",
                                             "ts": 1000, "dur": 5000, "pid": 1, "tid": 1}]}),
                 encoding="utf-8")
config = TraceProcessorConfig(bin_path="/tmp/packages/.perfetto-bin/trace_processor_shell")
with TraceProcessor(trace=str(trace), config=config) as processor:
    rows = list(processor.query("SELECT name, dur FROM slice WHERE name = 'PH.fixture'"))
    assert [(row.name, row.dur) for row in rows] == [("PH.fixture", 5000000)]
"""


def processor_source(packages):
    manifest = packages / "perfetto/prebuilts/manifests/trace_processor_shell.py"
    tree = ast.parse(manifest.read_text(encoding="utf-8"))
    rows, = [
        ast.literal_eval(node.value) for node in tree.body
        if isinstance(node, ast.Assign) and any(isinstance(name, ast.Name)
            and name.id == "TRACE_PROCESSOR_SHELL_MANIFEST" for name in node.targets)
    ]
    selected, = [row for row in rows if row.get("platform") == sys.platform
                 and platform.machine().lower() in row.get("machine", ())]
    url = urlsplit(selected["url"])
    if (url.scheme != "https" or url.netloc != HOST or url.query or url.fragment
            or not re.fullmatch(r"/perfetto-luci-artifacts/v[0-9.]+/linux-[a-z0-9]+/trace_processor_shell", url.path)
            or selected["file_name"] != SHELL.name
            or not re.fullmatch(r"[a-f0-9]{64}", selected["sha256"])
            or not 0 < selected["file_size"] <= 64 * 1024 * 1024):
        raise ValueError("Unexpected Perfetto processor origin or checksum")
    return selected


def prepare(packages):
    selected = processor_source(packages)
    path = packages / SHELL
    path.parent.mkdir(mode=0o700)
    with urlopen(selected["url"], timeout=40) as response:
        if response.url != selected["url"]:
            raise ValueError("Unexpected Perfetto processor redirect")
        body = response.read(selected["file_size"] + 1)
    if len(body) != selected["file_size"] or sha256(body).hexdigest() != selected["sha256"]:
        raise ValueError("Perfetto processor checksum mismatch")
    path.write_bytes(body)
    path.chmod(0o700)
    subprocess.run([
        "/usr/bin/bwrap", "--die-with-parent", "--unshare-net", "--unshare-pid",
        "--ro-bind", "/usr", "/usr", "--ro-bind", "/etc/ld.so.cache", "/etc/ld.so.cache",
        "--ro-bind", "/etc/hosts", "/etc/hosts", "--ro-bind", "/etc/nsswitch.conf", "/etc/nsswitch.conf",
        "--symlink", "usr/lib64", "/lib64", "--symlink", "usr/lib", "/lib",
        "--symlink", "usr/bin", "/bin", "--proc", "/proc", "--dev", "/dev", "--tmpfs", "/tmp",
        "--ro-bind", str(packages), "/tmp/packages", "--clearenv", "--setenv", "HOME", "/tmp",
        "--setenv", "PATH", "/usr/bin:/bin", "--setenv", "PYTHONPATH", "/tmp/packages",
        "--chdir", "/tmp", "/usr/bin/python3", "-S", "-P", "-B", "-c", SMOKE,
    ], check=True, timeout=60)


def stage(candidate, pins):
    subprocess.run([
        "/usr/bin/uv", "--no-config", "--no-cache", "pip", "install", "--python", "/usr/bin/python3",
        "--index-url", "https://pypi.org/simple", "--only-binary", ":all:",
        "--target", str(candidate), "-r", str(pins),
    ], check=True, timeout=100)
    prepare(candidate)


def run_audit(name):
    root = Path.home() / ".local/share/personalhub/perfetto"
    packages = root / "packages"
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
    with os.fdopen(os.open(root / ".dependency-update.lock", flags), "rb") as lock:
        info = os.fstat(lock.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid():
            raise ValueError("Expected the Perfetto dependency lock")
        fcntl.flock(lock, fcntl.LOCK_SH | fcntl.LOCK_NB)
        shell = packages / SHELL
        if packages.is_symlink() or (packages / "pyvenv.cfg").exists() or not os.access(shell, os.X_OK):
            raise ValueError("Expected an active FEU Perfetto runtime")
        env = {**os.environ, "PYTHONPATH": str(packages), "PH_PERFETTO_TRACE_PROCESSOR": str(shell)}
        return subprocess.run(["/usr/bin/python3", "-S", "-P", "-B", str(AUDITS[name])], env=env).returncode


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    provision = commands.add_parser("prepare")
    provision.add_argument("packages", type=Path)
    update = commands.add_parser("stage")
    for dimension in ("candidate", "pins", "active"):
        update.add_argument(dimension, type=Path)
    audit = commands.add_parser("audit")
    audit.add_argument("name", choices=AUDITS)
    args = parser.parse_args()
    if args.command == "audit":
        return run_audit(args.name)
    if args.command == "prepare":
        prepare(args.packages.resolve())
    else:
        if args.candidate.exists() or args.candidate.parent == args.active.parent:
            raise ValueError("Expected a new staging directory")
        stage(args.candidate.resolve(), args.pins.resolve())
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
