"""Test the public trace processor with a synthetic trace on GitHub Actions."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from urllib.request import urlopen


def proposed_pin(name, version):
    if not re.fullmatch(r"[0-9]+(?:\.[0-9]+){1,3}", version):
        raise ValueError("Invalid public package version")
    url = f"https://pypi.org/pypi/{name}/{version}/json"
    with urlopen(url, timeout=30) as response:
        if response.url != url:
            raise ValueError("Unexpected package source")
        release = json.load(response)
    hashes = [item["digests"]["sha256"] for item in release["urls"]
              if item["packagetype"] == "bdist_wheel" and not item["yanked"]
              and item["filename"].endswith(("any.whl", "x86_64.whl"))
              and re.fullmatch("[a-f0-9]{64}", item["digests"]["sha256"])]
    if not hashes:
        raise ValueError("No compatible public wheels")
    return f"{name}=={version}" + "".join(f" --hash=sha256:{h}" for h in hashes)


def run(directory):
    wheels = directory / "packages"
    pins = directory / "requirements.txt"
    perfetto, protobuf = os.environ.get("PERFETTO"), os.environ.get("PROTOBUF")
    if perfetto or protobuf:
        pins.write_text(proposed_pin("perfetto", perfetto) + "\n" +
                        proposed_pin("protobuf", protobuf) + "\n")
    else:
        pins = Path(".github/ci/perfetto-py312.txt")
    subprocess.run([sys.executable, "-Im", "pip", "--isolated", "--disable-pip-version-check",
                    "install", "--target", str(wheels), "--ignore-installed", "--only-binary=:all:",
                    "--require-hashes", "--no-compile", "-r", str(pins)], check=True)
    subprocess.run([sys.executable, "-I", "tools/host_perfetto.py", "prepare", str(wheels)],
                   check=True)
    sys.path.insert(0, str(wheels))
    from perfetto.trace_processor import TraceProcessor, TraceProcessorConfig

    trace = directory / "example.json"
    trace.write_text(json.dumps({"traceEvents": [{"ph": "X", "name": "PH.fixture", "ts": 1000,
                                                "dur": 5000, "pid": 1, "tid": 1}]}))
    config = TraceProcessorConfig(bin_path=str(wheels / ".perfetto-bin/trace_processor_shell"))
    with TraceProcessor(trace=str(trace), config=config) as processor:
        rows = list(processor.query("SELECT name, dur FROM slice WHERE name = 'PH.fixture'"))
        if [(row.name, row.dur) for row in rows] != [("PH.fixture", 5000000)]:
            raise ValueError("Unexpected result from synthetic trace")


if __name__ == "__main__":
    if os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted" or os.environ.get("GITHUB_ACTIONS") != "true":
        raise SystemExit("Use the hosted Perfetto workflow")
    with tempfile.TemporaryDirectory(dir=os.environ["RUNNER_TEMP"]) as temp:
        run(Path(temp))
