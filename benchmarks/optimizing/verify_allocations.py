"""Audit allocation-probe totals and per-process medians without relaunching the guest."""

import argparse
from collections import defaultdict
import math
from pathlib import Path
import re
from statistics import median

from compare import PLUGIN_FILES
from study import order
from verify_trials import read


def verify(processes, summary, *, unbound=False):
    by_arm, policies = defaultdict(list), defaultdict(list)
    identities, results, shapes = {}, {}, {}
    for row in processes:
        host, case, width, policy = (row[k] for k in ("host", "case", "iterations", "policy"))
        arm = host, case, width, policy
        digests = tuple(row[k] for k in ("sha256", *PLUGIN_FILES))
        fixture = case in ("numeric", "managed")
        expected = 0 if fixture or unbound else 3 if case == "plugin" else 1
        if (not all(re.fullmatch("[0-9a-f]{64}", s) for s in digests[:expected]) or any(digests[expected:])
                or identities.setdefault(case, digests) != digests):
            raise ValueError(f"{arm}: different or missing input")
        if (fixture and width not in ("1", "16", "8192")) or (not fixture and width != "0"):
            raise ValueError(f"{arm}: invalid probe width")
        result = int(row["result"]), int(row["liveGuestBytes"])
        if result[1] < 0 or results.setdefault((case, width), result) != result:
            raise ValueError(f"{arm}: result or live heap changed")
        kept, lost = int(row["kept"]), int(row["lost"])
        if (min(kept, lost) < 0 or kept + lost < 1 or bool(kept) != bool(row["median"])
                or (kept and not math.isfinite(float(row["median"])))):
            raise ValueError(f"{arm}: invalid retained probe count or median")
        shape = row["unit"], int(row["calls"]), kept + lost
        if (shape[0] != {"jvm": "bytes", "native": "objects"}.get(host) or shape[1] < 1
                or shapes.setdefault((host, case), shape) != shape):
            raise ValueError(f"{arm}: different probe configuration")
        by_arm[arm].append(row)
    missing = set(by_arm)
    for row in summary:
        host, case, width, policy = (row[k] for k in ("host", "case", "iterations", "policy"))
        arm = host, case, width, policy
        if arm not in missing:
            raise ValueError(f"{arm}: duplicate or unsupported summary")
        missing.remove(arm)
        names = policies[host, case]
        if policy not in names:
            names.append(policy)
        unit, calls, samples = shapes[host, case]
        values = by_arm[arm]
        data = [float(item["median"]) for item in values if item["median"]]
        stats = ("median", "minimum", "maximum")
        if ((row["unit"], int(row["calls"])) != (unit, calls)
                or int(row["liveGuestBytes"]) != results[case, width][1]
                or int(row["processes"]) != len(data) or int(row["probes"]) != len(values) * samples
                or int(row["lost"]) != sum(int(item["lost"]) for item in values)
                or (data and tuple(float(row[k]) for k in stats) != (median(data), min(data), max(data)))
                or (not data and any(row[k] for k in stats))):
            raise ValueError(f"{arm}: summary differs from retained observations")
        by_arm[arm] = sorted(values, key=lambda item: int(item["round"]))
    for (host, case), names in policies.items():
        widths = ("1", "16", "8192") if case in ("numeric", "managed") else ("0",)
        rounds = len(by_arm.get((host, case, widths[0], names[0]), []))
        for width in widths:
            for name in names:
                rows = by_arm.pop((host, case, width, name), [])
                if not rows or len(rows) != rounds or any(
                        int(r["round"]) != i or int(r["position"]) != order(names, i).index(name)
                        for i, r in enumerate(rows)):
                    raise ValueError(f"{host}/{case}/{name}: missing or reordered observations")
    if missing or by_arm or not policies:
        raise ValueError("unmatched probe measurements")


def check(path, **options):
    if path.stem.count("allocations") != 1:
        raise ValueError(f"{path}: expected an allocations summary")
    data = read(path.with_name(path.name.replace("allocations", "allocation-processes")))
    summary = read(path)
    verify(data, summary, **options)
    return len(summary), sum(int(r["probes"]) for r in summary), sum(int(r["lost"]) for r in summary)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tables", type=Path, nargs="+")
    parser.add_argument("--unbound", action="store_true", help="historical commands without input digests")
    args = parser.parse_args()
    for path in args.tables:
        groups, probes, lost = check(path, unbound=args.unbound)
        print(f"{path}: {groups} summaries, {probes} probes, {lost} lost")
