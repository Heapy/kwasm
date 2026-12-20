"""Compare two staged C dispatchers on identical guest bytes and calibrated work per interval."""

import argparse
import json
import math
from pathlib import Path
import statistics

from register_study import (
    CASES, HOSTS, COUNTERS, METRICS, combine, describe, interval, read_references, run, verify,
    verify_trial_logs, write,
)

GUESTS = (*CASES, "audio", "audio-simd")
ORDER = ("AB", "BA", "BA", "AB")
PAIRED_METRICS = ("decodeNs", "linkNs", "processCpuNs", *METRICS)


def summarize(rows, cases, blocks):
    if (blocks not in range(1, 5) or not cases or len(set(cases)) != len(cases)
            or any(case not in GUESTS for case in cases)):
        raise ValueError("expected one to four blocks and distinct known workloads")
    expected = [(i, name, host, arm) for i, order in enumerate(ORDER * blocks)
                for name in cases for host in HOSTS[::1 if i % 2 == 0 else -1] for arm in order]
    if [(r["round"], r["name"], r["host"], r["arm"]) for r in rows] != expected:
        raise ValueError("incomplete or out-of-order pairs")
    summary = {}
    for case in cases:
        guest = [r for r in rows if r["name"] == case]
        for field in ("hash", "bytes", "result", "snapshotHex"):
            if len({r[field] for r in guest}) != 1:
                raise ValueError(f"{case}: inconsistent {field}")
        for host in HOSTS:
            pair = [[r for r in guest if r["host"] == host and r["arm"] == arm] for arm in "AB"]
            medians = []
            for group in pair:
                stats = {}
                for field in (*COUNTERS, "entries", "exits", "live", "allocated", "snapshot"):
                    if len({r.get(field) for r in group}) != 1:
                        raise ValueError(f"{case}: unstable {field}")
                    stats[field] = group[0].get(field)
                for field in PAIRED_METRICS:
                    if any(not math.isfinite(r[field]) or r[field] <= 0 for r in group):
                        raise ValueError(f"{host}/{case}: invalid {field}")
                    stats[field] = statistics.median(r[field] for r in group)
                medians.append(stats)
            effects = {field: interval([math.log(b[field] / a[field]) for a, b in zip(*pair)])
                       for field in PAIRED_METRICS}
            summary[f"{host}/{case}"] = {"medians": medians, "percent": effects, "hash": guest[0]["hash"]}
    return summary


def checked_summary(folder):
    """Rebuild the comparison using the recorded schedule and the original guest logs."""
    settings = json.loads((folder / "settings.json").read_text())
    rows = [json.loads(line) for line in (folder / "runs.jsonl").read_text().splitlines()]
    summary = summarize(rows, settings["cases"], settings["blocks"])
    references = read_references(folder, settings["cases"])
    for row in rows:
        case = row["name"]
        warmups, samples, operations = settings["profiles"][f"{row['host']}/{case}"]
        if any(type(n) is not int or n < 1 for n in (warmups, samples, operations)):
            raise ValueError(f"{case}: invalid timing profile")
        # A and B label the two builds. Both execute register schedule C.
        verify_trial_logs(folder, row, references[case], "C", row["arm"], samples, operations)
    return summary


def measure(args):
    out = args.output
    out.mkdir(parents=True)
    roots = {"A": args.before, "B": args.after}
    files = {arm: describe(root) for arm, root in roots.items()}
    for key in ("coremark.wasm", "guest.wasm", "kotlin.wasm"):
        if files["A"][key] != files["B"][key]:
            raise ValueError(f"{key} changed between builds")
    references, profiles = {}, {}
    for name in args.cases:
        for host in HOSTS:
            ref = run(roots["A"], args.java, host, name, "C", (0, 0, 1),
                      out / f"reference-{host}-{name}.log", reference=True)
            if ref["plans"]:
                raise ValueError("reference entered the register VM")
            verify(references.setdefault(name, ref), ref, "A")
            pilot = run(roots["A"], args.java, host, name, "C", (3, 3, args.ms),
                        out / f"pilot-{host}-{name}.log")
            verify(ref, pilot, "C")
            count = math.ceil(args.ms * 1e6 / pilot["warmNs"])
            profiles[f"{host}/{name}"] = (args.warmups, args.samples, count)
            print(f"{host}/{name}: {count} calls per interval", flush=True)
    write(out / "settings.json", dict(files=files, cases=args.cases, blocks=args.blocks, profiles=profiles))
    with (out / "runs.jsonl").open("x") as stream:
        for i, order in enumerate(ORDER * args.blocks):
            for name in args.cases:
                for host in HOSTS[::1 if i % 2 == 0 else -1]:
                    results = {}
                    for arm in order:
                        prefix = f"{i:02d}-{host}-{name}-{arm}"
                        common = roots[arm], args.java, host, name, "C"
                        cold = run(*common, (0, 0, 1), out / f"{prefix}-cold.log")
                        warm = run(*common, profiles[f"{host}/{name}"], out / f"{prefix}-warm.log", fixed=True)
                        row = combine(references[name], "C", cold, warm)
                        row.update(host=host, arm=arm, round=i)
                        print(json.dumps(row), file=stream, flush=True)
                        results[arm] = round(row["warmNs"] / 1e6, 6)
                    print(i + 1, host, name, "ms/op", results, flush=True)
    if files != {arm: describe(root) for arm, root in roots.items()}:
        raise ValueError("binaries changed while measuring")
    write(out / "summary.json", checked_summary(out))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("before", type=Path, nargs="?")
    parser.add_argument("after", type=Path, nargs="?")
    parser.add_argument("output", type=Path)
    parser.add_argument("--report", action="store_true", help="verify an existing run and print its summary")
    parser.add_argument("--java", default="java")
    parser.add_argument("--blocks", type=int, choices=range(1, 5), default=1)
    parser.add_argument("--warmups", type=int, default=3)
    parser.add_argument("--samples", type=int, default=5)
    parser.add_argument("--ms", type=int, default=300)
    parser.add_argument("--cases", nargs="+", choices=GUESTS, default=GUESTS)
    options = parser.parse_args()
    if min(options.ms, options.warmups, options.samples) <= 0 or len(set(options.cases)) != len(options.cases):
        parser.error("specify positive timing parameters and distinct guests")
    if options.report:
        if options.before or options.after:
            parser.error("--report takes only the results directory")
        print(json.dumps(checked_summary(options.output), indent=2, sort_keys=True, allow_nan=False))
    elif not options.before or not options.after:
        parser.error("supply both builds and a new results directory")
    else:
        measure(options)
