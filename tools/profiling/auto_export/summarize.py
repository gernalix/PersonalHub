#!/usr/bin/env python3
"""Aggregate completed auto-export samples and preserve denominators and censoring."""
import argparse
from collections import defaultdict
import csv
import json
from pathlib import Path
from statistics import median

from replay import percentile

GROUPS = {
    "snapshot": {"snapshot"},
    "encryption": {"encrypt"},
    "publication": {"saf_write", "saf_rename", "saf_retire", "host_write", "host_rename"},
    "verification": {"hash_source", "verify_staged", "verify_canonical_bytes",
                     "verify_canonical_hash", "verify_decrypt", "verify_sqlite"},
}


def write_csv(path, rows):
    if rows:
        with path.open("w", newline="") as output:
            writer = csv.DictWriter(output, list(rows[0]))
            writer.writeheader()
            writer.writerows(rows)


def optional_median(values):
    clean = [value for value in values if value is not None]
    return median(clean) if clean else None


def summarize(source, out):
    out.mkdir(parents=True, exist_ok=True)
    records = defaultdict(list)
    for line in source.read_text().splitlines():
        row = json.loads(line)
        records[row["kind"]].append(row)
    samples = {row["sample"]: row for kind in ("export", "baseline") for row in records[kind]}
    phases_by_sample = defaultdict(list)
    for row in records["phase"]:
        if row["sample"] in samples:
            phases_by_sample[row["sample"]].append(row)
    commits_by_sample = defaultdict(list)
    for row in records["commit"]:
        commits_by_sample[row["sample"]].append(row)
    sample_rows = []
    for sample, row in samples.items():
        tier, load, arm, rep = sample.split("/")
        if load == "timed":
            continue
        phases = phases_by_sample[sample]
        commits = commits_by_sample[sample]
        db_all = [c["db_ms"] for c in commits]
        db_during = [c["db_ms"] for c in commits if c.get("during_export")]
        db_snapshot = [c["db_ms"] for c in commits if c.get("during_snapshot")]
        part = dict(size_mb=int(tier), workload=load, arm=arm, repetition=int(rep),
                    sample=sample, total_wall_ms=row["wall_ms"], mean_rss_kib=row.get("mean_rss_kib"),
                    peak_rss_kib=row.get("peak_rss_kib"), sqlite_bytes=row.get("sqlite_bytes"),
                    published_bytes=row.get("published_bytes"), db_count=len(db_all),
                    db_p95_ms=percentile(db_all, .95), during_count=len(db_during),
                    db_during_p95_ms=percentile(db_during, .95), snapshot_count=len(db_snapshot),
                    db_snapshot_p95_ms=percentile(db_snapshot, .95),
                    overlap_excluded=sum(c.get("during_export", False) and c.get("visible_ns") is None for c in commits))
        for group, names in GROUPS.items():
            selected = [phase for phase in phases if phase["phase"] in names]
            for metric in ("wall_ms", "cpu_ms"):
                part[f"{group}_{metric}"] = sum(x[metric] for x in selected) if selected and all(
                    x.get(metric) is not None for x in selected) else None
        for metric in ("rchar", "wchar", "read_bytes", "write_bytes"):
            part[metric] = sum(x[metric] for x in phases if x["phase"] != "qa_import") if phases and all(
                x.get(metric) is not None for x in phases) else None
        sample_rows.append(part)
    write_csv(out / "samples.csv", sample_rows)

    grouped = defaultdict(list)
    for row in sample_rows:
        grouped[row["size_mb"], row["workload"], row["arm"]].append(row)
    rows = []
    for (tier, load, arm), copies in sorted(grouped.items()):
        row = dict(size_mb=tier, workload=load, arm=arm, repetitions=len(copies),
                   wall_min_ms=min(x["total_wall_ms"] for x in copies),
                   wall_max_ms=max(x["total_wall_ms"] for x in copies))
        for key in copies[0]:
            if key not in {"size_mb", "workload", "arm", "repetition", "sample"}:
                row[key] = optional_median([x[key] for x in copies])
        row["overlap_excluded_total"] = sum(x["overlap_excluded"] for x in copies)
        rows.append(row)
    write_csv(out / "comparative.csv", rows)

    matrix = out / "matrix.csv"
    if matrix.exists():
        cells = defaultdict(list)
        with matrix.open(newline="") as stream:
            for row in csv.DictReader(stream):
                cells[int(row["size_mb"]), row["workload"], row["policy"]].append(row)
        stats = []
        for (tier, load, policy), copies in cells.items():
            row = dict(size_mb=tier, workload=load, policy=policy, repetitions=len(copies),
                       commits=int(copies[0]["commits"]))
            for key in ("visible", "exports", "started", "potential_drive_bytes",
                        "lag_mean_s", "lag_median_s", "lag_p95_s", "lag_max_s"):
                row[key] = optional_median([float(c[key]) if c[key] else None for c in copies])
            row["worst_observed_lag_s"] = max((float(c["lag_max_s"]) for c in copies if c["lag_max_s"]), default=None)
            stats.append(row)
        write_csv(out / "matrix-aggregate.csv", stats)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jsonl", type=Path)
    parser.add_argument("output_directory", type=Path)
    args = parser.parse_args()
    summarize(args.jsonl, args.output_directory)
