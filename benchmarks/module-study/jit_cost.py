"""Trace synchronous compilation and reuse in two independent stores. Requires jit-cost.patch."""
import argparse
from collections import Counter
import csv
import hashlib
from pathlib import Path
import statistics

from measure import (command, environment, order, paired, execute, parse, fields, verify,
                     check_entry, check_coverage)
import process_receipts

WORK = {
    "jvm": {"jvm": {"scalar": ["jit"], "state": ["jit"], "suspend": ["jit"], "audio": ["jit"]},
            "core-jit": {"coremark": ["jit", "jit-closed"]}},
    "native": {"native": {"scalar": ["patch", "clang"], "suspend": ["patch", "clang"]},
               "native-audio": {"audio": ["clang"]}},
}


def compilation(part, ready):
    costs = dict(requests=0, builds=0, hits=0, declines=0,
                 buildNs=0, loadNs=0, hitNs=0, declinedNs=0, totalNs=0)
    reasons = Counter()
    sites = []
    for line in part.splitlines():
        if not line.startswith("JIT "):
            continue
        data = dict(pair.split("=") for pair in line.split()[1:])
        status = data.pop("status")
        site = int(data["function"]), int(data["body"])
        build, load, total = (int(data[k]) for k in ("buildNs", "loadNs", "totalNs"))
        if min(*site, build, load, total - build - load) < 0:
            raise ValueError(f"{line}: invalid request or overlapping timers")
        sites.append((site, "hit" if status == "build" else status))
        costs["totalNs"] += total
        costs["requests"] += 1
        if status == "hit":
            if site not in ready or build or load:
                raise ValueError(f"{line}: unaccounted cache hit")
            costs["hits"] += 1
            costs["hitNs"] += total
        elif status == "build":
            if site in ready or not build or not load:
                raise ValueError(f"{line}: missing stage or compiled more than once")
            ready.add(site)
            costs["builds"] += 1
            costs["buildNs"] += build
            costs["loadNs"] += load
        else:
            if site in ready or load or not status:
                raise ValueError(f"{line}: inconsistent refusal")
            reasons[status] += 1
            costs["declines"] += 1
            costs["declinedNs"] += total
    if not costs["totalNs"]:
        raise ValueError("no JIT request observed")
    return sites, dict(costs, reasons=" ".join(f"{k}={v}" for k, v in sorted(reasons.items())))


def verify_run(text, baseline, case, policy, digest):
    reference = parse(baseline, case, 0)
    cache = fields(text, "CACHE")
    if (reference["hash"] != digest or cache != fields(baseline, "CACHE")
            or min(cache["regions"], cache["bytes"]) <= 0):
        raise ValueError(f"{case}/{policy}: different guest or generated code size")
    _, both = text.split("PASS 0\n")
    first, second = both.split("PASS 1\n")
    ready = set()
    expected = None
    rows = []
    for phase, part in zip(("cold", "reused"), (first, second)):
        call = parse(part, case, 0)
        verify(reference, call, policy)
        check_entry(policy, call)
        work = fields(part, "BREAKDOWN")
        check_coverage(policy, case, work)
        if work != fields(baseline, "BREAKDOWN") or call["compiledEntries"] != reference["compiledEntries"]:
            raise ValueError(f"{case}/{policy}: different work")
        sites, cost = compilation(part, ready)
        if expected is not None and sites != expected:
            raise ValueError(f"{case}/{policy}: reuse changed the requested sites")
        expected = sites
        if len(ready) != cache["regions"] or (phase == "reused" and cost["builds"]):
            raise ValueError(f"{case}/{policy}: missing or repeated compilation")
        rows.append(dict(phase=phase, **cost, **cache, **work))
    return rows


def summary(samples, policies):
    for policy in policies:
        for phase in ("cold", "reused"):
            rows = samples[policy, phase]
            fixed = {k: v for k, v in rows[0].items() if k not in ("round", "position") and not k.endswith("Ns")}
            if any(row[k] != fixed[k] for row in rows for k in fixed):
                raise ValueError(f"{policy}: changed workload")
            medians = {k: statistics.median(r[k] for r in rows) for k in rows[0] if k.endswith("Ns")}
            base = samples[policies[0], phase]
            effect = paired(rows, base, "totalNs")
            reuse = paired(rows, samples[policy, "cold"], "totalNs")
            yield dict(**fixed, rounds=len(rows), **medians, reference=policies[0],
                       pct=effect[0], low=effect[1], high=effect[2],
                       reusePct=reuse[0], reuseLow=reuse[1], reuseHigh=reuse[2])


def run(args, host, group, case, policies):
    data = args.inputs / f"{case}.wasm"
    digest = hashlib.sha256(data.read_bytes()).hexdigest()
    commands = {p: command(args.build / host, host, args.java) + [p, case, "0", "0", "1", "breakdown"]
                for p in policies}
    matrix = args.matrix / "results" / group / f"{host}-{case}"
    refs = {p: (matrix / f"{p}-counts.log").read_text() for p in policies}
    dest = args.output / host / case
    dest.mkdir(exist_ok=True, parents=True)
    identity = dict(sha256=digest, rounds=args.rounds, commands=list(commands.items()),
                    staged=process_receipts.command_artifacts(commands.values()),
                    control={p: hashlib.sha256(t.encode()).hexdigest() for p, t in refs.items()})
    process_receipts.bind(dest / "settings.json", identity, args.resume)
    samples = {(p, phase): [] for p in policies for phase in ("cold", "reused")}
    for r in range(args.rounds):
        for pos, p in enumerate(order(policies, r)):
            text, _ = process_receipts.run(execute, commands[p], dest / f"{r}-{p}.log", environment(args.inputs))
            for row in verify_run(text, refs[p], case, p, digest):
                samples[p, row["phase"]].append(dict(host=host, case=case, sha256=digest, policy=p,
                                                     round=r, position=pos, **row))
    print(host, case, "paired processes", args.rounds, policies, flush=True)
    return samples


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("inputs", "matrix", "build", "output"):
        parser.add_argument(key, type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--rounds", default=8, type=int, choices=(2, 4, 6, 8, 12, 16))
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--hosts", nargs="+", choices=WORK, default=list(WORK))
    args = parser.parse_args()
    processes, totals = [], []
    for host in args.hosts:
        for group, cases in WORK[host].items():
            for case, policies in cases.items():
                samples = run(args, host, group, case, policies)
                totals.extend(summary(samples, policies))
                processes.extend(row for series in samples.values() for row in series)
    for name, rows in (("jit-cost", totals), ("jit-requests", processes)):
        with (args.output / f"{name}.csv").open("w", newline="") as stream:
            out = csv.DictWriter(stream, fieldnames=list(rows[0]), lineterminator="\n")
            out.writeheader()
            out.writerows(rows)


if __name__ == "__main__":
    main()
