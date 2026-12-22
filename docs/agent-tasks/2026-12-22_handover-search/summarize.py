"""Summarize successful CandidateSearchMariaDbIT runs in ABBA order."""

import argparse
import csv
import math
import sys
from collections import defaultdict
from pathlib import Path


def percentile(values, rank):
    if len(values) == 1 and rank == 95:
        return ""
    ns = sorted(values)[math.ceil(len(values) * rank / 100) - 1]
    return f"{ns / 1_000_000:.3f}"


def span(values):
    low, high = min(values), max(values)
    return low if low == high else f"{low}-{high}"


def read(path, counts):
    groups = defaultdict(list)
    lines = path.read_text().splitlines()
    if not any("BUILD SUCCESS" in line for line in lines):
        raise ValueError(f"{path}: missing successful Maven result")
    for line in lines:
        if not line.startswith("CANDIDATE,"):
            continue
        _, size, case, phase, *metrics = line.split(",")
        if phase != "check":
            groups[int(size), case, phase].append(list(map(int, metrics)))
    if len(groups) != 3 * 9 * len(counts):
        raise ValueError(f"{path}: incomplete set of scenarios")
    for key, samples in groups.items():
        if len(samples) != counts[key[2]] or any(len(row) != 8 for row in samples):
            raise ValueError(f"{path} {key}: incomplete samples")
    return groups


def summarize():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--control", action="store_true", help="120 warm, no cold")
    parser.add_argument("logs", nargs=4, type=Path)
    args = parser.parse_args()
    if args.control:
        labels = ("A3", "B3", "B4", "A4")
        counts = {"first": 1, "warm": 120}
    else:
        labels = ("A1", "B1", "B2", "A2")
        counts = {"first": 1, "cold": 20, "warm": 40}
    runs = [read(path, counts) for path in args.logs]
    out = csv.writer(sys.stdout, lineterminator="\n")
    out.writerow(
        "size case phase run n endpoint_p50_ms endpoint_p95_ms select_p50_ms "
        "select_p95_ms projection_p50_ms projection_p95_ms projected selects "
        "rows_read matrix agency failures".split()
    )
    for key in runs[0]:
        for label, groups in zip(labels, runs):
            samples = groups[key]
            columns = list(zip(*samples, strict=True))
            latencies = [percentile(col, p) for col in columns[:3] for p in (50, 95)]
            # Every sample is emitted after assertions. Any failure aborts the run.
            out.writerow([*key, label, len(samples), *latencies, *map(span, columns[3:]), 0])


if __name__ == "__main__":
    summarize()
