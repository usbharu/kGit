#!/usr/bin/env python3
"""Verify merged mutflow package scores against mutation-thresholds.json.

The input is the directory written by a JVM ACCUMULATE run, for example
`kgit-core/build/mutflow/jvm/results` or `kgit-cli/build/mutflow/jvm/results`.
Every class result file repeats all discovered mutation points with most of
them marked UNTESTED, so merging must keep the strongest status seen for a
point: KILLED > TIMED_OUT > SURVIVED > UNTESTED. A timeout counts as an
effective kill, and untested mutations are ignored.
"""

import argparse
import glob
import json
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CONFIG = os.path.join(ROOT, "mutation-thresholds.json")

STATUS_RANK = {
    "UNTESTED": 0,
    "SURVIVED": 1,
    "TIMED_OUT": 2,
    "KILLED": 3,
}


def merge_results(paths):
    points = {}
    for path in paths:
        with open(path, encoding="utf-8") as handle:
            data = json.load(handle)
        for mutation in data.get("mutations", []):
            key = (mutation["pointId"], mutation.get("variantIndex", 0))
            status = mutation.get("status", "UNTESTED")
            previous = points.get(key, "UNTESTED")
            if STATUS_RANK.get(status, 0) > STATUS_RANK.get(previous, 0):
                points[key] = status
    return points


def package_for(point_id, thresholds):
    matches = [
        name
        for name in thresholds
        if point_id == name or point_id.startswith((name + ".", name + "_"))
    ]
    return max(matches, key=len) if matches else None


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--profile", required=True, choices=["pure", "services", "cli"])
    parser.add_argument("--results", required=True)
    parser.add_argument("--config", default=CONFIG)
    args = parser.parse_args()

    with open(args.config, encoding="utf-8") as handle:
        all_thresholds = json.load(handle)
    thresholds = all_thresholds[args.profile]

    paths = sorted(glob.glob(os.path.join(args.results, "*.json")))
    if not paths:
        print(f"error: no mutflow results in {args.results}", file=sys.stderr)
        return 2

    points = merge_results(paths)
    stats = {name: [0, 0, 0] for name in thresholds}
    unmapped = 0
    for (point_id, _variant), status in points.items():
        package = package_for(point_id, thresholds)
        if package is None:
            if status != "UNTESTED":
                unmapped += 1
            continue
        if status == "KILLED":
            stats[package][0] += 1
        elif status == "SURVIVED":
            stats[package][1] += 1
        elif status == "TIMED_OUT":
            stats[package][2] += 1

    print(f"profile: {args.profile}")
    print(f"{'package':40} {'tested':>7} {'killed':>7} {'score':>8} {'min':>8}")
    failures = []
    for name, threshold in thresholds.items():
        killed, survived, timed_out = stats[name]
        effective_killed = killed + timed_out
        tested = effective_killed + survived
        if tested == 0:
            print(f"{name:40} {0:7} {0:7} {'-':>8} {threshold:7.0%}  FAIL (no tested mutations)")
            failures.append((name, None, threshold))
            continue
        score = effective_killed / tested
        mark = "ok" if score + 1e-9 >= threshold else "FAIL"
        print(f"{name:40} {tested:7} {effective_killed:7} {score:7.1%} {threshold:7.0%}  {mark}")
        if score + 1e-9 < threshold:
            failures.append((name, score, threshold))

    if unmapped:
        print(
            f"\nnote: {unmapped} tested mutations are outside the configured packages",
            file=sys.stderr,
        )

    if failures:
        print("\nmutation score below threshold:", file=sys.stderr)
        for name, score, threshold in failures:
            if score is None:
                print(f"  {name}: no tested mutations (min {threshold:.0%})", file=sys.stderr)
            else:
                print(f"  {name}: {score:.1%} < {threshold:.0%}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
