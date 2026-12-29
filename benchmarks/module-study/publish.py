"""Export per-guest medians and paired percent changes from the raw study reports."""

import argparse
import csv
import json
from pathlib import Path
import statistics

from measure import FIELDS, GUESTS, paired, recovery_totals


def measure_rows(folder, reference=None):
    settings = json.loads((folder / "settings.json").read_text())
    reference = reference or settings["policies"][0]
    for host in settings.get("hosts", ["jvm", "native"]):
        for case in settings["cases"]:
            report = json.loads((folder / f"{host}-{case}" / "report.json").read_text())
            for series in report["trials"].values():
                for observation in series:
                    observation.update(recovery_totals(observation))
            baseline = report["trials"][reference]
            for policy in settings["policies"]:
                trials = report["trials"][policy]
                if len(trials) != settings["rounds"]:
                    raise ValueError(f"{host}/{case}/{policy}: incomplete measurement")
                row = dict(host=host, case=case, guest=GUESTS.get(case, case), policy=policy,
                           reference=reference, rounds=len(trials), operations=report["operations"],
                           warmups=report["warmups"], samples=report["samples"], sha256=trials[0]["hash"])
                row.update(report["counts"][policy])
                row["outsideVmPercent"] = round(100 * (row["compiled"] + row["kernels"]) / row["source"], 5)
                cache = report.get("caches", {}).get(policy, {})
                row.update(cacheBytes=cache.get("bytes", 0), cacheRegions=cache.get("regions", 0))
                for key in ("bytes", "snapshot", "live", "allocated", "code", "scratch", "sites"):
                    row[key] = statistics.median(t[key] for t in trials)
                for key in FIELDS:
                    data = report["summary"][policy].get(key)
                    if key in ("coldRecoveryNs", "reusedRecoveryNs") and key in trials[0]:
                        data = {"median": statistics.median(t[key] for t in trials)}
                    if key in ("instructions", "recoveryInstructions") and any(not t.get(key) for t in trials):
                        data = None
                    row[key] = round(data["median"], 1) if data else None
                    comparable = data and all(t.get(key, 0) > 0 for t in trials + baseline)
                    change(row, key, paired(trials, baseline, key) if comparable else None)
                warm = report["summary"][policy].get("warmNs")
                row["opsPerSecond"] = round(1e9 / warm["median"], 2) if warm else None
                yield row


def change(row, key, interval):
    for suffix, value in zip(("Pct", "Low", "High"), interval or [None] * 3):
        row[key + suffix] = round(value, 3) if value is not None else None


def build_rows(folder, reference=None):
    reference = reference or "vm"
    for path in sorted(folder.glob("*/*/report.json")):
        report = json.loads(path.read_text())
        for policy, data in report["summary"].items():
            trials = report["trials"][policy]
            row = dict(host=path.parent.parent.name, guest=path.parent.name, policy=policy, reference=reference,
                       rounds=len(trials))
            row.update(data)
            row["sha256"] = trials[0]["digest"]
            baseline = report["trials"][reference]
            for key in ("cleanNs", "editNs", "bytes"):
                change(row, key, paired(trials, baseline, key) if policy != reference else None)
            yield row


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--build", action="store_true")
    parser.add_argument("--reference", help="recompute paired intervals against this policy")
    args = parser.parse_args()
    read_rows = build_rows if args.build else measure_rows
    rows = list(read_rows(args.folder, args.reference))
    if not rows:
        parser.error("no complete reports")
    args.output.parent.mkdir(exist_ok=True, parents=True)
    with args.output.open("w", newline="") as out:
        writer = csv.DictWriter(out, fieldnames=rows[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


if __name__ == "__main__":
    main()
