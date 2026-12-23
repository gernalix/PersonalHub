"""Resolve public Maven coordinates on an ephemeral GitHub-hosted runner."""
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import zlib

FILES = [Path("gradle/dependency-constraints.txt"), Path("gradle/toolchain-constraints.json")]
PART = r"[A-Za-z0-9._+-]{1,200}"


def require(condition):
    if not condition:
        raise ValueError("Invalid public dependency graph or proposal")


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def constraints():
    values = [path.read_text(encoding="utf-8") for path in FILES]
    proposal = os.environ.get("PROPOSAL", "")
    expected = os.environ.get("DIGEST", "")
    if proposal or expected:
        require(re.fullmatch("[a-f0-9]{64}", expected) and 0 < len(proposal) <= 60000)
        decoder = zlib.decompressobj()
        raw = decoder.decompress(base64.b64decode(proposal, validate=True), 1024 * 1024)
        require(decoder.eof and not decoder.unused_data and digest(raw) == expected)
        candidate = json.loads(raw)
        require(isinstance(candidate, list) and len(candidate) == 2 and all(type(v) is str for v in candidate))
        comments = lambda text: [s for s in text.splitlines() if s.startswith("#")]
        require(comments(candidate[0]) == comments(values[0]))
        for line in candidate[0].splitlines():
            if line and not line.startswith("#"):
                require(re.fullmatch(rf"(implementation|testImplementation|androidTestImplementation) {PART}:{PART}:{PART}", line))
        toolchain = json.loads(candidate[1])
        require(set(toolchain) == {"groups"} and isinstance(toolchain["groups"], list))
        for group in toolchain["groups"]:
            require(set(group) == {"contexts", "versions"} and isinstance(group["contexts"], list))
            for context in group["contexts"]:
                require(re.fullmatch(r":[\w.:-]*\|[\w.+ -]+\|(true|false)", context))
            for coordinate, version in group["versions"].items():
                require(re.fullmatch(rf"{PART}:{PART}", coordinate) and re.fullmatch(PART, version))
        for path, value in zip(FILES, candidate, strict=True):
            require(path.is_file() and not path.is_symlink())
            path.write_text(value, encoding="utf-8")
        values = candidate
    fingerprint = digest(json.dumps(values, separators=(",", ":")).encode())
    require(not expected or expected == fingerprint)
    return fingerprint


def report(directory, fingerprint):
    owners = json.loads((directory / "owners.json").read_text())
    require(owners and len(set(owners)) == len(owners))
    modules, rows, seen = {}, [], set()
    for i, owner in enumerate(owners):
        entries = json.loads((directory / f"{i}.json").read_text())
        for project, name, script, dependencies, missing, error in sorted(entries, key=lambda x: x[:3]):
            key = (project, name, script)
            require(owner == project and key not in seen and type(script) is bool)
            seen.add(key)
            ids = []
            for module in sorted(dependencies):
                require(len(module) == 3 and all(re.fullmatch(PART, part) for part in module))
                ids.append(modules.setdefault(tuple(module), len(modules)))
            rows.append([*key, ids, sorted({digest(value.encode()) for value in missing}), error])
    require(modules and rows and any(row[0] == ":app" and row[3] for row in rows))
    data = {"schema": 1, "sha": os.environ["GITHUB_SHA"], "digest": fingerprint,
            "modules": list(modules), "configurations": rows}
    encoded = zlib.compress(json.dumps(data, separators=(",", ":")).encode(), 9)
    payload = base64.b64encode(encoded).decode("ascii")
    print(f"{len(owners)} projects, {len(rows)} configurations, {len(modules)} modules")
    # Plain log lines carry only the public graph. Reject incomplete log downloads.
    for index in range(0, len(payload), 3000):
        print(f"GRAPHv1:{index // 3000}:{payload[index:index+3000]}")
    print(f"GRAPHv1:end:{digest(encoded)}")


if __name__ == "__main__":
    require(os.environ["RUNNER_ENVIRONMENT"] == "github-hosted" and os.environ["GITHUB_ACTIONS"] == "true")
    fingerprint = constraints()
    subprocess.run(["./gradlew", "--no-daemon", "--no-parallel", "--max-workers=2",
                    "--no-configuration-cache", "--console=plain", "--init-script",
                    ".github/ci/dependency-graph.init.gradle", "hostedDependencyGraph"],
                   check=True)
    report(Path(os.environ["RUNNER_TEMP"]) / "public-classpaths", fingerprint)
