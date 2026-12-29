"""Measure cumulative decode, link and execution time without preheating the host."""

import argparse
import csv
from pathlib import Path
import statistics

import process_receipts
from measure import COUNTS, check_entry, environment, experiment, order, paired, parse, process_group, verify

CALLS = [1 << i for i in range(16)]


def rows(text, tag):
    return [dict((k, int(v)) for k, v in (part.split("=") for part in line.split()[1:]))
            for line in text.splitlines() if line.startswith(tag + " ")]


def cumulative(text, calls, first):
    data = rows(text, "TOTAL")
    elapsed = [s["elapsedNs"] for s in data]
    if (not calls or first <= 0 or [s["calls"] for s in data] != calls or elapsed[0] != first
            or any(a >= b for a, b in zip(elapsed, elapsed[1:]))):
        raise ValueError("invalid cumulative times")
    return dict(zip(calls, elapsed))


def allocations(text, samples):
    probes = rows(text, "ALLOC")
    if len(probes) != samples * 3:
        raise ValueError("incomplete allocation measurements")
    for iterations in (1, 16, 8192):
        data = [p for p in probes if p["iterations"] == iterations]
        if len(data) != samples:
            raise ValueError(f"{iterations} iterations: incomplete probes")
        yield (iterations, statistics.median((p["allocated"] - p["control"]) / p["calls"] for p in data))


def measure(args, case, host):
    env = environment(args.inputs)
    folder = args.output / f"{host}-{case}"
    digest, commands, launch = process_group(args, folder, case, host)
    reference = None
    samples = 7
    calls = [n for n in CALLS if n <= args.max_calls]
    trials = {p: [] for p in args.policies}
    for r in range(args.rounds):
        for p in order(list(commands), r):
            probe = (["48", str(samples), str(args.batch), "alloc"] if args.alloc else
                     ["0", "0", "1", "lifetime", ",".join(map(str, calls))])
            text, _ = launch([*commands[p], *probe], folder / f"{r}-{p}.log", env)
            row = parse(text, case, 0)
            if row["hash"] != digest:
                raise ValueError(f"{p}: different guest")
            if reference is None:
                reference = row
            verify(reference, row, "module")
            check_entry(p, row)
            if args.alloc:
                data = dict(allocations(text, samples))
            else:
                data = cumulative(text, calls, row["setupNs"])
            trials[p].append(data)

    reference = trials[args.policies[0]]
    for p, series in trials.items():
        for work in series[0]:
            med = statistics.median(trial[work] for trial in series)
            change = paired(series, reference, work) if min(row[work] for row in series + reference) > 0 else None
            units = ["bytes" if host == "jvm" else "objects"] if args.alloc else []
            yield [host, case, p, args.policies[0], args.rounds, work, *units, round(med, 2),
                   *([round(v, 3) for v in change] if change else [None] * 3)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--rounds", type=int, choices=(4, 8, 12, 16), default=8)
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--cases", nargs="+", choices=[k for k in COUNTS if k != "cli"], default=["scalar", "suspend"])
    parser.add_argument("--policies", nargs="+", default=["vm", "kotlin"])
    parser.add_argument("--artifact", action="append", default=[], metavar="POLICY=DIRECTORY")
    parser.add_argument("--alloc", action="store_true", help="measure managed allocations (JVM bytes, Native objects) in separate processes")
    parser.add_argument("--batch", type=int, default=16)
    parser.add_argument("--max-calls", type=int, choices=CALLS, default=16_384)
    process_receipts.add_options(parser)
    args = parser.parse_args()
    args.artifacts = dict(item.split("=", 1) for item in args.artifact)
    if args.alloc and (args.batch < 1 or set(args.cases) - {"scalar", "procedures"}):
        parser.error("--alloc needs a positive batch and --cases scalar and/or procedures")
    args.output.mkdir(parents=True, exist_ok=True)
    results = args.output / "results.csv"
    if args.checkpoint or args.resume:
        settings = dict(experiment(args), allocations=args.alloc, batch=args.batch, maxCalls=args.max_calls)
        process_receipts.bind(args.output / "settings.json", settings, args.resume)
    dest = results.with_suffix(".pending") if args.resume else results
    with dest.open("w" if args.resume else "x", newline="") as out:
        writer = csv.writer(out, lineterminator="\n")
        units = ["iterations", "unit", "perCall"] if args.alloc else ["calls", "totalNs"]
        writer.writerow(["host", "case", "policy", "reference", "rounds", *units, "pct", "low", "high"])
        for case in args.cases:
            for host in args.hosts:
                writer.writerows(measure(args, case, host))
                out.flush()
                print(host, case, flush=True)
    if args.resume:
        dest.replace(results)


if __name__ == "__main__":
    main()
