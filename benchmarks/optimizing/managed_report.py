"""Verify the six counter runs of one selected loop, including the unseen input."""

import argparse
from collections import Counter
import csv
from itertools import product
from pathlib import Path

from profiles import read


def coverage(folder, policy):
    with (folder / f"{policy}-coverage.csv").open(newline="") as stream:
        regions = list(csv.DictReader(stream))
    with (folder / f"{policy}-managed.csv").open(newline="") as stream:
        counts = list(csv.DictReader(stream))
    if len(regions) != len(counts):
        raise ValueError(f"{policy}: one selected loop per input required")
    for row, sample in zip(regions, counts):
        if any(row[key] != sample[key] for key in ("host", "case", "sha256", "policy")) or policy != row["policy"]:
            raise ValueError(f"{policy}: mismatched sample")
        data = read(folder / row["host"] / row["case"] / f"tier-{policy}.tsv")
        exits = Counter()
        for region, address, pc, opcode, count in data["EXIT"]:
            if region == row["region"]:
                exits[int(opcode)] += int(count)
        if sum(exits.values()) != int(row["exits"]):
            raise ValueError(f"{policy}: incomplete exit classification")
        buckets = {int(i): int(n) for i, n in (s.split("=") for s in row["lengths"].split(",") if s)}
        if sum(buckets.values()) != int(row["entries"]):
            raise ValueError(f"{policy}: incomplete length distribution")
        if not (sum((1 << (i - 1)) * n for i, n in buckets.items() if i) <= int(row["paid"])
                <= sum(((1 << i) - 1) * n for i, n in buckets.items())):
            raise ValueError(f"{policy}: invalid length distribution")
        yield dict(row, **sample, shortEntries=buckets.get(0, 0) + buckets.get(1, 0) + buckets.get(2, 0),
                   exitOpcodes=",".join(f"{op}={n}" for op, n in sorted(exits.items())))


def report(folder):
    expected = set(product(("jvm", "native"), ("kotlin", "kotlin-echo")))
    matches, digest = {}, None
    for target, mode in product(("reg", "aot"), ("dispatch", "guard", "inline")):
        policy = f"{target}-{mode}"
        remaining = expected.copy()
        for row in coverage(folder, policy):
            remaining.remove((row["host"], row["case"]))
            if digest is None:
                digest = row["sha256"]
            if row["sha256"] != digest or int(row["retained"]):
                raise ValueError(f"{policy}: changed module or retained references")
            metrics = {k: v for k, v in row.items()
                       if k not in ("host", "policy", "prepareNs", "bindNs", "registerBytes")}
            if matches.setdefault((row["case"], mode), metrics) != metrics:
                raise ValueError(f"{policy}: different transitions between backends")
            yield row
        if remaining:
            raise ValueError(f"{policy}: missing hosts or cases {remaining}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    args = parser.parse_args()
    rows = list(report(args.folder))
    with (args.folder / "managed.csv").open("w", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=rows[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)
    print(f"{len(rows)} matched runs")


if __name__ == "__main__":
    main()
