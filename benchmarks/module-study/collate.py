"""Join the completed matrix and single-guest reports, checking inputs and coverage."""

import argparse
from collections import defaultdict
import csv
from itertools import product
from pathlib import Path

from lifetime import CALLS
import matrix
import observations
from measure import GUESTS, paired
from publish import build_rows, measure_rows
from process_order import crossover, faster_from, sensitivity, warmup
import delivery
import single


def read(path):
    with path.open(newline="") as stream:
        return list(csv.DictReader(stream))


def order_effects(calls, processes, metrics=(), reference=None):
    """Check launch-order sensitivity against the independently published effects."""
    def key(r):
        return r["target"], r["group"], r["host"], r.get("case", r.get("guest")), r["policy"], r["reference"], r["sha256"]

    expected = {}
    for row in calls:
        if row["policy"] == row["reference"]:
            continue
        for metric in metrics or ("process" if row["case"] == "cli" else "warmNs",):
            if (key(row), metric) in expected:
                raise ValueError(f"{key(row)}: duplicate contrast")
            expected[key(row), metric] = row
    for result in sensitivity(processes, metrics, reference):
        metric = result["metric"]
        match = expected.pop((key(result), metric), None)
        if (match is None or match["rounds"] != result["pairs"] or
                any(match[metric + suffix] != result[suffix.lower()] for suffix in ("Pct", "Low", "High"))):
            raise ValueError(f"{key(result)}: process effects disagree with call summary")
        yield result
    if expected:
        raise ValueError(f"missing process effects: {next(iter(expected))}")


def add_crossovers(calls, totals):
    """First measured count where the upper time bound stays below the VM's."""
    key = delivery.lifetime_key
    series = defaultdict(list)
    for row in totals:
        if row["reference"] != "vm":
            raise ValueError(f"{key(row)}: expected VM reference")
        series[key(row)].append(row)
    for row in calls:
        points = sorted((int(s["calls"]), float(s["high"])) for s in series.pop(key(row), []))
        row.update(throughCalls=points[-1][0] if points else None, fasterFrom=faster_from(points))
    if series:
        raise ValueError(f"unmatched lifetime series: {list(series)}")


def from_link(processes):
    """Use the same process-specific intervals after removing only pre-install decode."""
    for r in processes:
        decode = int(r["decodeNs"])
        if decode + int(r["linkNs"]) + int(r["coldNs"]) != int(r["total1Ns"]):
            raise ValueError(f"{r['case']}: first call does not equal decode, link and execution")
        row = dict(r)
        for n in CALLS:
            field = f"total{n}Ns"
            if r.get(field) not in (None, ""):
                row[field] = int(r[field]) - decode
        yield row


def check_reuse(calls, processes):
    expected = {delivery.lifetime_key(r): r for r in calls if r["throughCalls"] and r["policy"] != "vm"}
    linked = {delivery.lifetime_key(r): r for r in crossover(from_link(processes))}
    for row in crossover(processes):
        key = delivery.lifetime_key(row)
        summary = expected.pop(key, None)
        if not summary or summary["throughCalls"] != row["throughCalls"] or summary["fasterFrom"] != row["offFrom"]:
            raise ValueError(f"{key}: reuse thresholds differ from the actual process pairs")
        adjusted = linked[key]
        yield dict(row, executed=int(delivery.executed(summary)), linkFrom=adjusted["offFrom"],
                   linkBlockFrom=adjusted["blockCheckedFrom"])
    if expected:
        raise ValueError(f"missing reuse processes: {next(iter(expected))}")


def comparisons(name, group):
    """Use controls in the same round. Restrict ablations and trained policies to their matching control."""
    available = group.policies.split()
    if name == "pgo":
        return {"kotlin": ["pgo"], "module": ["trained"], "closed": ["hot"]}
    if name in ("passes", "binding"):
        return {"module": [p for p in available if p not in ("vm", "module")]}
    if available[0] != "vm":
        return {}
    targets = {
        "kotlin": [p for p in available if p not in ("vm", "kernels", "kotlin")],
        "baseline": ["class"],
        "class": ["jit"],
        "c": ["llvm", "clang", "patch"],
        "clang": ["patch"],
        "jit": ["jit-closed"],
        "closed": ["inner", "jit-closed"],
    }
    return {ref: [p for p in policies if p in available] for ref, policies in targets.items()
            if ref in available and any(p in available for p in policies)}


class Archive:
    def __init__(self):
        self.tables = defaultdict(list)
        self.digests = {}
        self.work = {}
        self.images = {}

    def add(self, table, target, name, group, rows):
        cases = group.cases.split()
        policies = group.policies.split()
        if table == "builds":
            cases = {GUESTS.get(c, c) for c in cases}
            policies = [p for p in policies if p != "kernels"]
        steps = [None]
        if table == "allocations":
            steps = [1, 16, 8192]
        if table == "lifetime":
            options = getattr(group, "options", "").split()
            limit = getattr(group, "max_calls", 16384)
            if "--max-calls" in options:
                limit = int(options[options.index("--max-calls") + 1])
            steps = [n for n in CALLS if n <= limit]
        missing = set(product(group.hosts.split(), cases, policies, steps))
        for row in rows:
            case = row.get("case", row.get("guest"))
            step = row.get("calls", row.get("iterations"))
            key = row["host"], case, row["policy"], int(step) if step is not None else None
            if key not in missing:
                raise ValueError(f"{target}/{name}: unexpected or duplicate row {key}")
            missing.remove(key)
            for column, index, identities in (
                ("sha256", GUESTS.get(case, case), self.digests),
                ("source", case, self.work),
                ("snapshotSha256", case, self.images),
            ):
                if column in row:
                    value = str(row[column])
                    if identities.setdefault(index, value) != value:
                        raise ValueError(f"{target}/{name}/{case}: inconsistent {column}")
            self.tables[table].append(dict(target=target, group=name, **row))
        if missing:
            raise ValueError(f"{target}/{name}: missing {sorted(missing)}")

    def relative(self, target, name, rows, policies):
        for row in rows:
            if row["policy"] not in policies:
                continue
            for metric in ("cleanNs", "editNs", "bytes", "coldNs", "setupNs", "warmNs", "process", "rss", "instructions",
                           "coldRecoveryNs", "reusedRecoveryNs", "recoveryProcessNs"):
                if row.get(metric + "Pct") is not None:
                    self.tables["relative"].append(dict(
                        target=target, group=name, host=row["host"], case=row.get("case", row.get("guest")),
                        policy=row["policy"], reference=row["reference"], rounds=row["rounds"], metric=metric,
                        pct=row[metric + "Pct"], low=row[metric + "Low"], high=row[metric + "High"],
                    ))

    def records(self, table, target, name, rows):
        for row in rows:
            case = row.get("case", row.get("guest"))
            if self.digests[GUESTS.get(case, case)] != row["sha256"]:
                raise ValueError(f"{target}/{name}/{case}: trial uses another guest")
            self.tables[table].append(dict(target=target, group=name, **row))

    def lifetimes(self, target, name, group, folder):
        totals = read(folder / "results.csv")
        self.add("lifetime", target, name, group, totals)
        records = list(observations.lifetimes(folder, group, totals))
        self.records("lifetime-processes", target, name, records)
        self.reuse_effects(target, name, group, records)

    def reuse_effects(self, target, name, group, records):
        by_arm = defaultdict(dict)
        for record in records:
            key = record["host"], record["case"], record["policy"]
            if record["round"] in by_arm[key]:
                raise ValueError(f"{key}: duplicate lifetime observation")
            by_arm[key][record["round"]] = record
        for (host, case, policy), series in by_arm.items():
            for reference, selected in comparisons(name, group).items():
                if policy not in selected:
                    continue
                control = by_arm[host, case, reference]
                if series.keys() != control.keys():
                    raise ValueError(f"{host}/{case}/{policy}: incomplete lifetime pairs")
                for count in CALLS:
                    metric = f"total{count}Ns"
                    if next(iter(series.values())).get(metric) is None:
                        continue
                    effects = paired(list(series.values()), [control[r] for r in series], metric)
                    self.tables["relative"].append(dict(
                        target=target, group=name, host=host, case=case, policy=policy,
                        reference=reference, rounds=len(series), metric=metric,
                        **dict(zip(("pct", "low", "high"), (round(v, 3) for v in effects))),
                    ))

    def builds(self, target, name, group, folder):
        records = list(observations.trials(folder, group, builds=True))

        def tagged(rows):
            return (dict(target=target, group=name, **row) for row in rows)

        for reference, selected in {"vm": group.policies.split(), **comparisons(name, group)}.items():
            rows = list(build_rows(folder, reference))
            if reference == "vm":
                self.add("builds", target, name, group, rows)
            else:
                self.relative(target, name, rows, selected)
            effects = order_effects(tagged(rows), tagged(records), ("cleanNs", "editNs"), reference)
            self.tables["build-order"].extend(row for row in effects if row["policy"] in selected)
        self.records("build-pairs", target, name, records)

    def calls(self, target, name, group, folder):
        self.add("calls", target, name, group, measure_rows(folder))
        self.records("processes", target, name, observations.trials(folder, group))
        for reference, selected in comparisons(name, group).items():
            self.relative(target, name, measure_rows(folder, reference), selected)

    def collect(self, target, run):
        for name, group in matrix.GROUPS.items():
            folder = run / "results" / name
            if group.mode == "measure":
                self.calls(target, name, group, folder)
            elif group.mode == "recovery" or "--alloc" in group.options:
                table = "entry" if group.mode == "recovery" else "allocations"
                rows = read(folder / "results.csv")
                if table == "entry":
                    records = list(observations.entries(folder, group, rows))
                self.add(table, target, name, group, rows)
                if table == "entry":
                    self.records("entry-processes", target, name, records)
            else:
                self.lifetimes(target, name, group, folder)
        for label, group in single.GROUPS.items():
            name = "single-" + label
            cost = run / "single" / label / "cost"
            self.builds(target, name, group, cost)
            self.calls(target, name, group, run / "results" / name)
            for series, subset in single.lifetime_groups(label).items():
                self.lifetimes(target, name, subset, run / "results" / series)

    def save(self, output):
        add_crossovers(self.tables["calls"], self.tables["lifetime"])
        self.tables["repeatability"].extend(delivery.repeatability(self.tables["calls"], self.tables["lifetime"]))
        self.tables["order"].extend(order_effects(self.tables["calls"], self.tables["processes"]))
        self.tables["warmup"].extend(warmup(self.tables["lifetime-processes"]))
        self.tables["crossover"].extend(check_reuse(self.tables["calls"], self.tables["lifetime-processes"]))
        self.tables["amortization"].extend(delivery.amortization(self.tables))
        pages = delivery.report(self.tables)
        output.mkdir(exist_ok=True, parents=True)
        (output / "DELIVERY.md").write_text(pages)
        for table, rows in self.tables.items():
            if not rows:
                continue
            with (output / (table + ".csv")).open("w", newline="") as stream:
                writer = csv.DictWriter(stream, fieldnames=rows[0], lineterminator="\n")
                writer.writeheader()
                writer.writerows(rows)
            print(table, len(rows))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--target", required=True, help="host platform label for the full matrix")
    parser.add_argument("--native", nargs=2, action="append", default=[], metavar=("TARGET", "DIR"),
                        help="additional Native comparison/ and life/ results for scalar and suspend")
    args = parser.parse_args()
    archive = Archive()
    archive.collect(args.target, args.run)
    targets = {args.target}
    for target, folder in args.native:
        if target in targets:
            parser.error(f"duplicate target {target}")
        targets.add(target)
        group = single.GROUPS["native"]
        archive.calls(target, "native", group, Path(folder) / "comparison")
        archive.lifetimes(target, "native-life", group, Path(folder) / "life")
    archive.save(args.output)


if __name__ == "__main__":
    main()
