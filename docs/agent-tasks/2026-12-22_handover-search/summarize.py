"""Summarize successful CandidateSearchMariaDbIT runs in A1 B1 B2 A2 order."""

import csv
import math
import sys
from collections import defaultdict
from pathlib import Path


def percentile(values, rank):
    ns = sorted(values)[math.ceil(len(values) * rank / 100) - 1]
    return f"{ns / 1_000_000:.3f}"


def span(values):
    low, high = min(values), max(values)
    return low if low == high else f"{low}-{high}"


def read(path):
    groups = defaultdict(list)
    lines = Path(path).read_text().splitlines()
    if not any("BUILD SUCCESS" in line for line in lines):
        raise ValueError(f"{path}: missing successful Maven result")
    for line in lines:
        if not line.startswith("CANDIDATE,"):
            continue
        _, size, case, phase, *metrics = line.split(",")
        if phase != "check":
            groups[int(size), case, phase].append(list(map(int, metrics)))
    if len(groups) != 3 * 9 * 3:
        raise ValueError(f"{path}: incomplete set of scenarios")
    return groups


def summarize(paths):
    if len(paths) != 4:
        raise SystemExit("Pass four Maven logs in A1 B1 B2 A2 order")
    runs = {label: read(path) for label, path in zip(("A1", "B1", "B2", "A2"), paths)}
    out = csv.writer(sys.stdout, lineterminator="\n")
    out.writerow("size case phase run n endpoint_p50_ms endpoint_p95_ms select_p50_ms "
                 "select_p95_ms projection_p50_ms projection_p95_ms projected selects "
                 "rows_read matrix agency failures".split())
    for key in runs["A1"]:
        for label, groups in runs.items():
            samples = groups[key]
            if len(samples) != {"first": 1, "cold": 20, "warm": 40}[key[2]]:
                raise ValueError(f"{label} {key}: unexpected number of samples")
            times = list(zip(*samples, strict=True))
            latencies = [percentile(col, p) for col in times[:3] for p in (50, 95)]
            out.writerow([*key, label, len(samples), *latencies, *map(span, times[3:]), 0])


if __name__ == "__main__":
    summarize(sys.argv[1:])
