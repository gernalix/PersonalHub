#!/usr/bin/env python3
"""Read GitHub Actions results for this checkout. Never start, cancel or rerun a job."""

import argparse
import json
import re
import runpy
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
REPO = "gernalix/PersonalHub"
JOBS = {
    "android-consumer-preflight": ["host"],
    "android-instrumentation-ci": ["instrumentation", "widget-upgrade", "widget-retained", "standalone-settings"],
    "android-unit-ci": ["unit"],
    "architecture-boundaries": ["architecture"],
    "backup-compatibility": ["backup"],
    "explorer": ["explorer"],
    "play-store-preflight": ["play-preflight"],
    "source-safety": ["source"],
    "dependency-graph": ["graph"],
    "perfetto": ["trace"],
    "optional-tests": ["optional"],
}


def read(*argv):
    return subprocess.check_output(argv, cwd=ROOT, text=True, timeout=40).strip()


def api(path):
    command = ["gh", "api", "--hostname", "github.com", f"repos/{REPO}/actions/{path}"]
    # On a managed workstation the installed helper scopes access to gh.
    # Load it from the user's installation, never from the checkout.
    helper = Path.home() / "projects/github-autosync/github_credentials.py"
    env = None
    if helper.parent.is_dir():
        command, env = runpy.run_path(str(helper))["prepare_process"](command)
    output = subprocess.check_output(command, cwd=Path.home(), env=env, text=True,
                                     stderr=subprocess.PIPE, timeout=40)
    return json.loads(output)


def expected_jobs(name, run):
    if name != "optional-tests":
        return JOBS[name]
    # The matrix has one small selector check on normal pushes. Never accept
    # a single-group dispatch or a partial rerun as an all-groups result.
    title = run.get("display_title")
    if title == "Optional tests (selectors)" and run["event"] == "push":
        message = (run.get("head_commit") or {}).get("message", "")
        if "[ph-optional-all]" not in message.lower():
            return ["Optional selectors"]
    if title != "Optional tests (all)":
        raise ValueError("unexpected optional test selection")
    path = ROOT / ".github/workflows/optional-tests.yml"
    groups = re.findall(r"^          - ([\w-]+)$", path.read_text(), re.M)
    if len(groups) < 2 or groups[0] != "all" or len(set(groups)) != len(groups):
        raise ValueError("invalid optional test groups")
    return [f"Optional {group}" for group in groups[1:]]


def verify(required):
    sha = read("git", "rev-parse", "--verify", "HEAD^{commit}")
    if read("git", "status", "--porcelain", "--untracked-files=normal"):
        raise ValueError("uncommitted changes have no GitHub result")
    print(f"{REPO} @ {sha}")
    page = api(f"runs?head_sha={sha}&per_page=100")
    if page["total_count"] > len(page["workflow_runs"]):
        raise ValueError("incomplete workflow history for this commit")
    latest = {}
    for run in page["workflow_runs"]:
        if (run["head_sha"] != sha or run["event"] not in ("push", "workflow_dispatch")
                or (run.get("head_repository") or {}).get("full_name") != REPO):
            continue
        path = run["path"]
        # A proposed dependency set is distinct from the committed sources.
        if (path == ".github/workflows/dependency-graph.yml" and run["event"] == "workflow_dispatch"
                and run.get("display_title") != "Dependency graph baseline"):
            continue
        if (path == ".github/workflows/perfetto.yml" and run["event"] == "workflow_dispatch"
                and run.get("display_title") != "Perfetto baseline baseline"):
            continue
        if (path == ".github/workflows/optional-tests.yml" and run["event"] == "workflow_dispatch"
                and run.get("display_title") != "Optional tests (all)"):
            continue
        if path not in latest or run["id"] > latest[path]["id"]:
            latest[path] = run
    ok = True
    for name in sorted(required):
        run = latest.get(f".github/workflows/{name}.yml")
        if not run:
            print(f"{name}: missing")
            ok = False
            continue
        if (type(run["id"]) is not int or run["id"] <= 0
                or type(run["run_attempt"]) is not int or run["run_attempt"] <= 0):
            raise ValueError("invalid run or attempt")
        url = f"https://github.com/{REPO}/actions/runs/{run['id']}"
        if run["html_url"] != url:
            raise ValueError("unexpected run URL")
        print(f"{name}: {run['conclusion'] or run['status']} {url}")
        if run["status"] != "completed" or run["conclusion"] != "success":
            ok = False
            continue
        data = api(f"runs/{run['id']}/attempts/{run['run_attempt']}/jobs?per_page=100")
        jobs = data["jobs"]
        if data["total_count"] != len(jobs) or sorted(j["name"] for j in jobs) != sorted(expected_jobs(name, run)):
            print(f"{name}: missing or unexpected jobs")
            ok = False
        for job in jobs:
            print(f"  {job['name']}: {job['conclusion'] or job['status']}")
            if (job["head_sha"] != sha or job["run_id"] != run["id"]
                    or job["run_attempt"] != run["run_attempt"] or job["labels"] != ["ubuntu-24.04"]
                    or job["status"] != "completed" or job["conclusion"] != "success"):
                ok = False
    if sha != read("git", "rev-parse", "HEAD") or read("git", "status", "--porcelain"):
        raise ValueError("checkout changed during readback")
    return 0 if ok else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.parse_args()
    required = JOBS
    try:
        return verify(required)
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as error:
        print(f"GitHub results unavailable: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
