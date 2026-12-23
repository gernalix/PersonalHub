#!/usr/bin/env python3
"""Replay audited export service times against fixed synthetic commit timelines."""
import argparse
import csv
import json
import math
from pathlib import Path
from statistics import median, mean

POLICIES = {
    "baseline": None,
    "plain-each": (0, 0),
    "age-each": (0, 0),
    "age-5": (5, math.inf),
    "age-30": (30, math.inf),
    "age-60": (60, math.inf),
    "age-120": (120, math.inf),
    "age-30-cap-120": (30, 120),
}
LOADS = ("light", "moderate", "intensive")
WRITE_WINDOW_S = 780
OBSERVATION_END_S = 960


def commits(load):
    if load == "light":
        return sorted([12, 118, 301, 608, 770] +
                      [start + n * 0.75 for start in (40, 390, 685) for n in range(5)])
    if load == "moderate":
        return sorted([22, 185, 622, 770] +
                      [start + n * 0.4 for start in (40, 220, 395, 665) for n in range(12)] +
                      list(range(450, 600, 4)))
    if load == "intensive":
        return sorted([12, 440, 770] +
                      [start + n * 0.11 for start in (30, 460, 680) for n in range(25)] +
                      [100 + n * 1.25 for n in range(240)] + list(range(520, 670, 2)))
    raise ValueError(f"Unknown workload {load}")


def percentile(values, percentile_fraction):
    ordered = sorted(values)
    rank = max(1, math.ceil(len(ordered) * percentile_fraction))
    return ordered[rank - 1] if ordered else None


def replay(times, policy, duration_s, published_bytes):
    visibility = [None] * len(times)
    exports = []
    if policy is None:
        return exports, visibility
    quiet, cap = policy
    previous_done = 0.0
    cursor = 0
    visible_prefix = 0
    while cursor < len(times):
        index = cursor
        first = times[cursor]
        deadline = first
        if quiet:
            deadline = first + min(quiet, cap)
            while index + 1 < len(times) and times[index + 1] < max(deadline, previous_done):
                index += 1
                deadline = min(times[index] + quiet, first + cap)
        start = max(deadline, previous_done)
        done = start + duration_s
        if start > OBSERVATION_END_S:
            break
        prefix = visible_prefix
        while prefix < len(times) and times[prefix] <= start:
            if done <= OBSERVATION_END_S:
                visibility[prefix] = done
            prefix += 1
        exports.append((start, done, published_bytes, prefix))
        visible_prefix = prefix
        cursor = prefix if quiet else cursor + 1
        previous_done = done
    return exports, visibility


def read_service(path):
    events = [json.loads(line) for line in path.read_text().splitlines() if line.strip()]
    return [event for event in events if event["kind"] == "export" and event.get("validated")]


def matrix(service, directory):
    groups = {}
    for event in service:
        tier, load, arm, _ = event["sample"].split("/")
        if load in LOADS and arm in ("plain", "age"):
            groups.setdefault((int(tier), load, arm), []).append(event)
    rows = []
    raw = []
    for tier in sorted({key[0] for key in groups}):
        for load in LOADS:
            times = commits(load)
            for name, policy in POLICIES.items():
                arm = "plain" if name == "plain-each" else "age"
                if policy is None:
                    durations = [{"wall_ms": 0, "published_bytes": 0, "sample": "baseline"}]
                else:
                    durations = groups.get((tier, load, arm), [])
                for event in durations:
                    duration_s = event["wall_ms"] / 1000
                    exports, visible = replay(times, policy, duration_s, event["published_bytes"])
                    lags = [done - t for t, done in zip(times, visible) if done is not None]
                    completed = [export for export in exports if export[1] <= OBSERVATION_END_S]
                    rows.append(dict(size_mb=tier, workload=load, policy=name, sample=event["sample"],
                                     service_s=duration_s, commits=len(times), visible=len(lags),
                                     exports=len(completed), started=len(exports),
                                     potential_drive_bytes=sum(x[2] for x in completed),
                                     lag_mean_s=mean(lags) if lags else None,
                                     lag_median_s=median(lags) if lags else None,
                                     lag_p95_s=percentile(lags, .95), lag_max_s=max(lags, default=None)))
                    raw.append(dict(size_mb=tier, workload=load, policy=name, sample=event["sample"],
                                    commit_s=times, verified_visible_s=visible,
                                    exports=[dict(start_s=a, done_s=b, bytes=c, prefix=d) for a,b,c,d in exports]))
    directory.mkdir(parents=True, exist_ok=True)
    if not rows:
        raise ValueError("No compatible, validated service samples")
    with (directory / "matrix.csv").open("w", newline="") as output:
        writer = csv.DictWriter(output, fieldnames=rows[0].keys())
        writer.writeheader()
        writer.writerows(rows)
    with (directory / "replay.jsonl").open("w") as output:
        for record in raw:
            print(json.dumps(record, separators=(",", ":")), file=output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("service_jsonl", type=Path)
    parser.add_argument("output_directory", type=Path)
    args = parser.parse_args()
    matrix(read_service(args.service_jsonl), args.output_directory)
