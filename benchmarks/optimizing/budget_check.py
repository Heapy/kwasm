"""Audit small selections and isolate changes in work from errors in fitted prices. Never executes a guest."""

import argparse
import csv
from collections import defaultdict
import math
from pathlib import Path

from policy import FEATURES, HOLDOUT, feature_row, write_table


def costs(rates, units):
    if len(units) != len(rates) or not all(math.isfinite(x) for x in rates):
        raise ValueError("invalid cost vector")
    parts = [rate * count for rate, count in zip(rates, units)]
    return sum(parts[:3]), parts[3], sum(parts[4:-1]), parts[-1]


def mix(row):
    """The audit already charges nested callees to the owner. Only count exits at the boundary."""
    exits = [tuple(map(int, pair.split("="))) for pair in row["exitOpcodes"].split(",") if pair]
    measured = [int(row[k]) for k in ("fromRegister", "fromScalar", "fromManaged")]
    if (sum(measured) != int(row["paid"]) or min(measured) < 0 or
            sum(n for _, n in exits) != int(row["exits"]) or
            not 0 <= int(row["exits"]) <= int(row["entries"]) or
            not int(row["mask"]) and (any(measured) or int(row["entries"]))):
        raise ValueError("inconsistent audit totals")
    vector = feature_row("register", 0, int(row["entries"]), exits)
    vector[:3] = measured
    vector[-1] = -int(bool(int(row["mask"])))
    return vector


def location(site):
    function, path = site.split("/")
    return (int(function), *([] if path == "-" else map(int, path.split("."))))


def portfolios(candidates, limit):
    """Enumerate all non-overlapping subsets of the short list, including the VM."""
    if len(candidates) > 16:
        raise ValueError("offline exhaustive audit supports up to 16 sites")
    paths = [location(r["site"]) for r in candidates]
    if len(paths) != len(set(paths)) or any(int(r["position"]) != i for i, r in enumerate(candidates)):
        raise ValueError("duplicate or misordered candidates")
    # Keep numeric path segments separate, e.g. blocks 1 and 10 are siblings.
    conflict = [sum(1 << j for j, b in enumerate(paths[:i]) if a[:len(b)] == b or b[:len(a)] == a)
                for i, a in enumerate(paths)]
    result = [(0, 0)]
    for i, row in enumerate(candidates):
        size = int(row["bytes"])
        if size <= 0:
            raise ValueError("candidate with no code")
        result.extend([(mask | 1 << i, used + size) for mask, used in result
                       if not mask & conflict[i] and used + size <= limit])
    return result


def estimate(candidates, rates, calls, shared, mask):
    if not mask:
        return 0.
    startup = shared
    saved = -rates[-1]
    for i, row in enumerate(candidates):
        if mask & (1 << i):
            startup += int(row["prepareNs"]) + int(row["bindNs"])
            saved += sum(int(row[key]) * rate for key, rate in zip(FEATURES[:-1], rates))
    return calls * saved - startup


def records(path):
    with path.open(newline="") as stream:
        return list(csv.DictReader(stream))


def phases(rows):
    by_mask = {}
    for row in rows:
        key = row["host"], row["case"], row["mask"]
        if key in by_mask:
            raise ValueError(f"{key}: duplicate work profile")
        mix(row)
        by_mask[key] = row
    return by_mask


def match_first(first, coverage):
    """The cold profile must describe the very same work the separate metered replays observed."""
    seen = set()
    for row in coverage:
        label = row["policy"]
        arm = "0" if label == "vm" else label.removeprefix("take-")
        case = "coremark" if row["case"] == "fuel" else row["case"]
        key = row["host"], case, arm
        actual = first.get(key)
        if (actual is None or int(row["kernels"]) or
                any(row[k] != actual[v] for k, v in (("sha256", "sha256"), ("source", "total"),
                                                     ("compiled", "paid"), ("entries", "entries"), ("exits", "exits")))):
            raise ValueError(f"{key}: different cold profile and measured work")
        seen.add(key)
    if first.keys() != seen:
        raise ValueError("incomplete replay coverage")


def split_error(row, predicted, first, warm, startup):
    """Hold prices and mask fixed. Change the workload, then isolate first-call work."""
    metric = row["metric"]
    steady = metric == "warmNs"
    calls = 1 if steady or metric == "firstNs" else int(metric.removeprefix("total").removesuffix("Ns"))
    setup = 0 if steady else startup
    forecast = int(row["predictedSavingNs"])
    observed = int(row["observedSavingNs"])
    if calls < 1 or round(calls * predicted - setup) != forecast or forecast - observed != int(row["errorNs"]):
        raise ValueError(f"{metric}: inconsistent forecast or observed error")
    same = round(calls * warm - setup)
    updated = same if steady else round(first + (calls - 1) * warm - setup)
    parts = forecast - same, same - updated, updated - observed
    base = float(row["vmNs"])
    if not 0 < base < math.inf:
        raise ValueError(f"{metric}: invalid reference")
    return [*parts, round(100 * (forecast - observed) / base, 4), round(100 * abs(parts[-1]) / base, 4)]


def errors(output, replays, prices, first):
    rows = []
    seen = set()
    for replay in replays:
        match_first(first, records(replay / "coverage.csv"))
        for r in records(replay / "prediction.csv"):
            host, case, label, mask = r["host"], r["case"], r["policy"], r["mask"]
            source = "coremark" if case == "fuel" else case
            key = host, source, label, mask
            digest, predicted, cold, warm, startup = prices[key]
            point = host, case, label, r["metric"]
            if point in seen or r["trained"] != HOLDOUT.get(case, case):
                raise ValueError(f"{point}: duplicate point or different training input")
            seen.add(point)
            parts = split_error(r, predicted, cold, warm, startup)
            if int(mask):
                rows.append([host, case, digest, label, mask, r["metric"], *parts])
            elif any(parts):
                raise ValueError("VM-only choice must have zero error")
    write_table(output / "errors.csv",
                "host case sha256 policy mask metric inputNs firstNs residualNs errorPctOfVm absoluteResidualPctOfVm",
                rows)


def audit(plan, evidence, output, first=None, replays=()):
    if replays and first is None:
        raise ValueError("supply the separate first-call audit before comparing predictions")
    hot = phases(records(evidence / "coverage.csv"))
    cold = phases(records(first / "coverage.csv")) if first else {}
    if first and cold.keys() != hot.keys():
        raise ValueError("first and repeated invocations must have the same set of masks")
    phase_prices = {}
    paired = []

    def key(r):
        return r["host"], r["case"], r["sha256"]

    rates = {(r["host"], model): [float(r[k]) for k in FEATURES]
             for model in ("prices", "weighted") for r in records(plan / f"{model}.csv")}
    shared = {key(r): int(r["prepareNs"]) for r in records(plan / "shared.csv")}
    sites = defaultdict(list)
    for row in records(plan / "candidates.csv"):
        sites[key(row)].append(row)
    choices = records(plan / "choices.csv")
    checked, repriced = [], []
    masks = {}
    for pick in choices:
        host, case, digest = k = key(pick)
        selection = pick["policy"]
        charges = rates[host, "weighted" if selection == "weighted" else "prices"]
        mask, limit = int(pick["mask"]), int(pick["budget"])
        if (k, limit) not in masks:
            masks[k, limit] = portfolios(sites[k], limit)
        feasible = masks[k, limit]
        if (mask, int(pick["bytes"])) not in feasible:
            raise ValueError(f"{k}/{selection}: infeasible selection")
        n = 1 if selection == "cold" else 32
        selected = n * float(pick["savedNs"]) - float(pick["startupNs"])
        predicted = estimate(sites[k], charges, n, shared[k], mask)
        if not math.isclose(predicted, selected, abs_tol=.01):
            raise ValueError(f"{k}/{selection}: changed selection prices")
        if selection in ("cold", "savings", "weighted"):
            optimal, neg_size, best = max((estimate(sites[k], charges, n, shared[k], m), -size, m)
                                          for m, size in feasible)
            checked.append([*k, selection, n, limit, len(feasible), mask, best, -neg_size, round(predicted),
                            round(optimal), round(optimal) - round(predicted)])

    for index, run in hot.items():
        host, case, digest = key(run)
        original = HOLDOUT.get(case, case)
        trained = (host, original, digest)
        picks = [p for p in choices if key(p) == trained and p["mask"] == run["mask"]]
        if not picks and int(run["mask"]):
            raise ValueError(f"{host}/{case}: missing selection")
        units = mix(run)
        for pick in picks:
            selection = pick["policy"]
            charges = rates[host, "weighted" if selection == "weighted" else "prices"]
            parts = costs(charges, units)
            saved, startup = sum(parts), float(pick["startupNs"])
            forecast = float(pick["savedNs"])
            if case == original and not math.isclose(saved, forecast, abs_tol=.01):
                raise ValueError(f"{trained}/{selection}: original work differs")
            if first:
                start = cold[index]
                if key(start) != key(run):
                    raise ValueError(f"{index}: different first guest")
                initial = sum(costs(charges, mix(start)))
                phase_prices[host, case, selection, run["mask"]] = (digest, forecast, initial, saved, startup)
                paired.append([host, case, original, digest, selection, run["mask"], start["total"], run["total"],
                               start["paid"], run["paid"], round(initial), round(saved), round(initial) - round(saved)])
            repriced.append([host, case, original, digest, selection, run["mask"], *map(round, parts),
                             round(startup), round(forecast), round(saved), round(forecast) - round(saved),
                             math.floor(startup / saved) + 1 if saved > 0 else None])
    output.mkdir(parents=True, exist_ok=True)
    if first:
        write_table(output / "phases.csv",
                    "host case trained sha256 policy mask firstFuel warmFuel firstPaid warmPaid firstSavingNs "
                    "warmSavingNs changeNs", paired)
        if replays:
            errors(output, replays, phase_prices, cold)
    write_table(output / "bounds.csv",
                "host case sha256 policy calls limit alternatives mask bestMask bestBytes savedNs bestNs gapNs", checked)
    write_table(output / "repriced.csv",
                "host case trained sha256 policy mask workNs entryNs exitNs dispatchNs startupNs "
                "predictedNs repricedNs shiftNs repricedFrom", repriced)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("plan", type=Path)
    parser.add_argument("evidence", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--first", type=Path, help="first-invocation metered audit")
    parser.add_argument("--replays", type=Path, nargs="+", help="completed steady and lifetime replays")
    args = parser.parse_args()
    audit(args.plan, args.evidence, args.output, args.first, args.replays)
