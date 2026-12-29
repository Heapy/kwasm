"""Check paired effects for sensitivity to the order of fresh process launches."""

import argparse
from collections import defaultdict
import csv
import math
import re
from pathlib import Path
from statistics import mean, median

from register_study import interval, mean_interval


def by_round(rows):
    runs = defaultdict(dict)
    for row in rows:
        number, position, policy = int(row["round"]), int(row["position"]), row["policy"]
        if policy in runs[number]:
            raise ValueError(f"{number}: duplicate {policy}")
        runs[number][policy] = (position, row)
    n = len(runs)
    if n not in (4, 8, 12, 16) or runs.keys() != set(range(n)):
        raise ValueError("need consecutive complete pairs of rounds")
    first = sorted(runs[0], key=lambda name: runs[0][name][0])
    if len(first) < 2:
        raise ValueError("no second variant")
    timestamped = any(row.get("startedNs") not in (None, "") for run in runs.values() for _, row in run.values())
    last = 0
    for number in range(n):
        run = runs[number]
        start = (number // 2) % len(first)
        order = first[start:] + first[:start]
        if number % 2:
            order.reverse()
        if set(run) != set(first) or any(run[arm][0] != i for i, arm in enumerate(order)):
            raise ValueError(f"{number}: incomplete or inconsistent launch order")
        if timestamped:
            for arm in order:
                value = run[arm][1].get("startedNs")
                if not str(value).isdigit() or int(value) <= last:
                    raise ValueError(f"{number}/{arm}: missing or inconsistent launch time")
                last = int(value)
    return first, [runs[i] for i in range(n)]


def effect(rounds, name, reference, metric):
    deltas, before, after = [], [], []
    for trial in rounds:
        i, row = trial[name]
        j, base = trial[reference]
        a, b = float(row[metric]), float(base[metric])
        if not (0 < a < math.inf and 0 < b < math.inf):
            raise ValueError(f"{metric}: expected finite positive measurements")
        change = math.log(a / b)
        deltas.append(change)
        (before if i < j else after).append(change)
    # Adjacent rounds reverse the complete order. A constant trend per
    # launch in log time cancels within each two-round block.
    blocks = [(a + b) / 2 for a, b in zip(deltas[::2], deltas[1::2])]
    pct, low, high = interval(deltas)
    _, block_low, block_high = interval(blocks)
    return dict(pairs=len(deltas), pct=pct, low=low, high=high, blockLow=block_low, blockHigh=block_high,
                beforePct=100 * math.expm1(mean(before)), afterPct=100 * math.expm1(mean(after)))


def separate_costs(rounds, name, reference, original, metric):
    """Split a paired difference into the change with the option off and the cost of enabling it."""
    deltas = {"off": [], "option": [], "total": []}
    for run in rounds:
        before, off, enabled = (float(run[arm][1][metric]) for arm in (original, reference, name))
        if not all(0 < value < math.inf for value in (before, off, enabled)):
            raise ValueError(f"{metric}: expected finite positive measurements")
        deltas["off"].append(off - before)
        deltas["option"].append(enabled - off)
        deltas["total"].append(enabled - before)
    # Off is shared by the first two differences. Compute the third interval
    # directly, preserving their covariance.
    return {stage + column: value for stage, series in deltas.items()
            for column, value in zip(("Delta", "Low", "High"), mean_interval(series))}


def series_by_case(rows, reference):
    cases = defaultdict(list)
    for row in rows:
        key = row.get("target", ""), row.get("group", ""), row["host"], row.get("case") or row["guest"]
        cases[key].append(row)
    if not cases:
        raise ValueError("no measurements")
    # Training and held-out compiler graphs use the same guest binary.
    payloads = {}
    for (target, group, host, case), series in cases.items():
        digest, = {r["sha256"] for r in series}
        inputs = {}
        for field in ("graphSha256", "labelsSha256"):
            if case == "plugin" or field in series[0]:
                values = {row.get(field, "") for row in series}
                value = series[0].get(field, "")
                if len(values) != 1 or (case == "plugin" and not re.fullmatch("[0-9a-f]{64}", value or "")):
                    raise ValueError(f"{host}/{case}: missing or mixed {field}")
                inputs[field] = value
        if payloads.setdefault((group, case), inputs) != inputs:
            raise ValueError(f"{case}: different inputs across hosts")
        names, runs = by_round(series)
        base = reference or names[0]
        if base not in names:
            raise ValueError(f"{host}/{case}: missing reference {base}")
        yield dict(target=target, group=group, host=host, case=case, sha256=digest, **inputs), names, base, runs


def delays(rows):
    """Flag whole comparisons for independent replication. Never remove individual trials."""
    for key, names, _, runs in series_by_case(rows, None):
        gaps, ratios = [], []
        flagged = 0
        for run in runs:
            for name in names:
                trial = run[name][1]
                wall = float(trial["process"])
                cpu = float(trial["processCpuNs"])
                if not (0 < wall < math.inf and 0 < cpu < math.inf):
                    raise ValueError(f"{key}: expected positive process and CPU times")
                gaps.append(wall - cpu)
                ratios.append(wall / cpu)
                if wall - cpu > 500_000_000 and wall > 1.5 * cpu:
                    flagged += 1
        yield dict(**key, rounds=len(runs), variants=len(names), processes=len(gaps), flagged=flagged,
                   maxWallMinusCpuNs=round(max(gaps)), maxWallOverCpu=round(max(ratios), 3))


def lifetime_batches(key, names, runs):
    batches = defaultdict(list)
    counts = None
    for run in runs:
        for name in names:
            row = run[name][1]
            endpoints = sorted(int(m[1]) for field, value in row.items()
                               if (m := re.fullmatch(r"total([1-9][0-9]*)Ns", field)) and value not in ("", None))
            if counts is None:
                counts = endpoints
                if not counts or counts != [1 << i for i in range(len(counts))]:
                    raise ValueError(f"{key}: expected lifetime from call one in powers of two")
            if endpoints != counts:
                raise ValueError(f"{key}: different lifetime endpoints")
            start, previous = 0, 0
            for end in endpoints:
                elapsed = int(row[f"total{end}Ns"])
                if elapsed <= previous:
                    raise ValueError(f"{key}: non-increasing cumulative time")
                batches[name, end].append((elapsed - previous) / (end - start))
                start, previous = end, elapsed
    return counts, batches


def warmup(rows, reference="vm"):
    """Difference adjacent cumulative timings inside each process, then pair like-for-like batches."""
    for key, names, base, runs in series_by_case(rows, reference):
        counts, batches = lifetime_batches(key, names, runs)
        start = 0
        for end in counts:
            control = batches[base, end]
            for name in names:
                times = batches[name, end]
                ratios = [math.log(x / y) for x, y in zip(times, control)]
                changes = [x - y for x, y in zip(times, control)]
                pct, low, high = interval(ratios)
                delta, lower, upper = mean_interval(changes)
                yield dict(**key, policy=name, reference=base, pairs=len(runs), first=start + 1, last=end,
                           nsPerCall=round(median(times), 3), pct=round(pct, 3), low=round(low, 3),
                           high=round(high, 3), deltaNs=round(delta, 3), lowNs=round(lower, 3), highNs=round(upper, 3))
            start = end


def faster_from(points):
    """First measured reuse count whose interval and all later ones exclude a slowdown."""
    first, last = None, 0
    for count, high in points:
        if count <= last or not math.isfinite(high):
            raise ValueError(f"{count}/{high}: invalid reuse series")
        last = count
        if high >= 0:
            first = None
        elif first is None:
            first = count
    return first


def crossover(rows, reference="vm", original=None):
    """Compare cumulative times to both controls. Do not extrapolate beyond measured lifetimes."""
    for key, names, base, runs in series_by_case(rows, reference):
        if original is not None and (original not in names or original == base or len(names) < 3):
            raise ValueError(f"{key}: need distinct original, off and enabled arms")
        counts, _ = lifetime_batches(key, names, runs)
        for name in names:
            if name in (base, original):
                continue
            row = dict(**key, policy=name, reference=base, pairs=len(runs), throughCalls=counts[-1])
            robust = []
            for prefix, ref in [("off", base)] + ([("original", original)] if original else []):
                if prefix == "original":
                    row["original"] = ref
                points, losses = [], []
                for i, count in enumerate(counts):
                    metric = f"total{count}Ns"
                    change = effect(runs, name, ref, metric)
                    points.append((count, round(change["high"], 3)))
                    high = round(max(change["high"], change["blockHigh"]), 3)
                    if prefix == "off":
                        robust.append((count, high))
                    else:
                        robust[i] = (count, max(robust[i][1], high))
                    losses.append(mean(int(run[name][1][metric]) - int(run[ref][1][metric]) for run in runs))
                row[prefix + "From"] = faster_from(points)
                row[prefix + "FirstDeltaNs"] = round(losses[0], 3)
                row[prefix + "LastDeltaNs"] = round(losses[-1], 3)
                worst = max(losses)
                row[prefix + "MaxLossNs"] = round(max(0, worst), 3)
                row[prefix + "MaxLossAt"] = counts[losses.index(worst)] if worst > 0 else None
            yield dict(row, blockCheckedFrom=faster_from(robust))


def sensitivity(rows, metrics=(), reference=None, original=None):
    for key, names, base, runs in series_by_case(rows, reference):
        host, case = key["host"], key["case"]
        if original is not None and (original not in names or original == base or len(names) < 3):
            raise ValueError(f"{host}/{case}: need distinct original, off and enabled arms")
        selected = metrics or ("process" if case == "cli" else "warmNs",)
        for name in names:
            if name in (base, original):
                continue
            for metric in selected:
                values = effect(runs, name, base, metric)
                source = {}
                if original is not None:
                    source["original"] = original
                    values.update(separate_costs(runs, name, base, original, metric))
                yield dict(**key, policy=name,
                           reference=base, metric=metric, **source, **{k: round(v, 3) for k, v in values.items()})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("processes", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--reference", help="default to the first arm in each comparison")
    parser.add_argument("--original", help="split paired costs against this original and --reference with the option off")
    parser.add_argument("--metrics", nargs="+", help="default to warmNs or process for CLI")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--delays", action="store_true", help="summarize the wall and CPU time gap in each comparison")
    mode.add_argument("--warmup", action="store_true", help="compare individual lifetime batches, default reference vm")
    mode.add_argument("--crossover", action="store_true", help="check measured reuse thresholds, default reference vm")
    args = parser.parse_args()
    if args.delays and (args.reference or args.metrics or args.original):
        parser.error("--delays checks all fresh processes, independent of policy")
    if args.warmup and (args.metrics or args.original):
        parser.error("--warmup uses cumulative call counts and one reference")
    if args.crossover and args.metrics:
        parser.error("--crossover uses cumulative call counts")
    with args.processes.open(newline="") as stream:
        rows = csv.DictReader(stream)
        if args.delays:
            results = list(delays(rows))
        elif args.warmup:
            results = list(warmup(rows, args.reference or "vm"))
        elif args.crossover:
            results = list(crossover(rows, args.reference or "vm", args.original))
        else:
            results = list(sensitivity(rows, args.metrics, args.reference, args.original))
    with args.output.open("w", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=results[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(results)


if __name__ == "__main__":
    main()
