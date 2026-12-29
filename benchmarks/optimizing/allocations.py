"""Run allocation probes in separate processes, excluding them from throughput comparisons."""

import argparse
import csv
import json
from collections import defaultdict
from pathlib import Path
import statistics
import subprocess

from profiles import HERE, command, environment
from compare import PLUGIN_FILES, bind_artifacts, coverage_log, guest_inputs, paid_work, receipt, save_receipt
from register_study import parse
from study import order

POLICIES = {
    "numeric": ("vm", "aot-inline"),
    "managed": ("vm", "indexed", "reg-inline", "aot-inline"),
    "kotlin": ("vm", "indexed", "reg-inline", "aot-inline"),
    "kotlin-echo": ("vm", "indexed"),
    "compile": ("vm", "indexed"),
    "plugin": ("vm", "indexed", "fixed-aot"),
    "coremark": ("vm", "folded", "fixed-aot"),
    "scroll": ("vm", "layout-dispatch", "layout-inline", "layout-shared"),
    "fib": ("vm", "recursive"),
}


def read(text, widths, calls, samples):
    values = {w: [] for w in widths}
    results, failed = {}, defaultdict(int)
    for line in text.splitlines():
        if not line.startswith("ALLOC\t"):
            continue
        _, width, n, result, control, amount = line.split("\t")
        width = int(width)
        if int(n) != calls or results.setdefault(width, result) != result or width not in values:
            raise ValueError(f"inconsistent allocation probe: {line}")
        if amount == "null" or control == "null":
            failed[width] += 1
        else:
            values[width].append((int(amount) - int(control)) / calls)
    for w in widths:
        if len(values[w]) + failed[w] != samples:
            raise ValueError(f"missing probes for {w}")
    heap, = [int(line.split("\t")[1]) for line in text.splitlines() if line.startswith("HEAP\t")]
    if heap < 0 or (0 not in widths and heap):
        raise ValueError(f"unexpected live guest heap: {heap}")
    return results, values, failed, heap


def allocation_log(out, cmd, env, digest, auxiliary, args):
    meta = out.with_suffix(".json")
    if args.report or (args.resume and meta.is_file()):
        text = out.read_text()
        receipt(meta, cmd, digest, auxiliary, text, strict=True)
        return text
    if out.exists():
        raise ValueError(f"{out}: archive the incomplete log before retrying")
    with out.open("x") as stream:
        subprocess.run(cmd, check=True, stdout=stream, stderr=subprocess.STDOUT, env=env)
    text = out.read_text()
    save_receipt(meta, cmd, digest, auxiliary, text)
    return text


def probe(args, host, case, digest, auxiliary, records):
    path = args.output / host / case
    path.mkdir(parents=True, exist_ok=True)
    env = environment(args.inputs)
    loop = case in ("numeric", "managed")
    widths = (1, 16, 8192) if loop else (0,)
    calls = (32 if host == "jvm" else 8) if loop else 1
    warmups = (32 if loop else 12) if host == "jvm" else 3
    arm = args.policies or POLICIES[case]
    base = command(args, host)
    commands = {p: [*base, "alloc", p, case, str(warmups), str(args.samples), str(calls)]
                for p in arm}
    if args.report and not (path / "settings.json").is_file():
        raise ValueError(f"{path}: missing allocation trial settings")
    bind_artifacts(path, commands, [case, host, args.rounds], digest, auxiliary, [], args.resume, args.report)
    expected_result, source = None, None
    if args.coverage:
        build = json.loads((path / "settings.json").read_bytes())
        for policy in arm:
            text = coverage_log(args.coverage / host / case, case, policy, digest, base=base, build=build)
            stats = parse(text, case, 0)
            if stats["hash"] != digest or (expected_result is not None and stats["result"] != expected_result):
                raise ValueError(f"{case}/{policy}: unexpected result in coverage proof")
            source = paid_work(text, case, policy, source)["source"]
            expected_result = stats["result"]
    expected, data, lost = None, defaultdict(list), defaultdict(int)
    unit = "bytes" if host == "jvm" else "objects"
    for r in range(args.rounds):
        for pos, name in enumerate(order(arm, r)):
            out = path / f"{r}-{name}.log"
            text = allocation_log(out, commands[name], env, digest, auxiliary, args)
            results, values, failed, heap = read(text, widths, calls, args.samples)
            if expected_result is not None and int(results[0]) != expected_result:
                raise ValueError(f"{out}: result differs from coverage")
            if expected is not None and (results, heap) != expected:
                raise ValueError(f"{out}: result differs from control")
            expected = results, heap
            for w in widths:
                median = statistics.median(values[w]) if values[w] else None
                records.append([host, case, digest, *(auxiliary.get(f) for f in PLUGIN_FILES.values()),
                                r, pos, name, w, unit, calls, len(values[w]), failed[w], median, results[w], heap])
                if median is not None:
                    data[name, w].append(median)
                lost[name, w] += failed[w]
    for name in arm:
        for w in widths:
            series = data[name, w]
            summary = [statistics.median(series), min(series), max(series)] if series else [""] * 3
            yield [host, case, name, w, unit, calls, len(series),
                   args.samples * args.rounds, lost[name, w], *summary, expected[1]]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--build", type=Path, default=HERE / "build")
    parser.add_argument("--java", default="java")
    parser.add_argument("--policies", nargs="+", help="override policies for one selected workload")
    parser.add_argument("--rounds", type=int, default=4)
    parser.add_argument("--samples", type=int, default=5)
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--cases", nargs="+", choices=POLICIES,
                        default=("numeric", "managed", "kotlin", "kotlin-echo", "compile"))
    parser.add_argument("--coverage", type=Path, help="check the same host and guest against separate compare.py probes")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--report", action="store_true", help="recheck saved logs without running the guests")
    mode.add_argument("--resume", action="store_true", help="reuse finished processes for the same build and inputs")
    args = parser.parse_args()
    if args.policies and (len(args.cases) != 1 or len(args.policies) != len(set(args.policies)) or
                          any(not p.replace("-", "").replace("+", "").isalnum() for p in args.policies)):
        parser.error("choose one case and distinct policy names")
    if args.coverage and set(args.cases) & {"numeric", "managed"}:
        parser.error("coverage requires external guests")
    if args.rounds < 1 or args.samples < 1:
        parser.error("positive round and sample counts required")
    if len(args.cases) != len(set(args.cases)) or len(args.hosts) != len(set(args.hosts)):
        parser.error("select distinct workloads and hosts")
    args.output.mkdir(parents=True, exist_ok=True)
    records, summaries = [], []
    for case in args.cases:
        identity = None
        for host in args.hosts:
            if case in ("numeric", "managed"):
                digest, auxiliary = None, {}  # Both use the embedded allocation fixture.
            else:
                _, digest, auxiliary = guest_inputs(args.inputs, case)
            if identity is not None and identity != (digest, auxiliary):
                raise ValueError(f"{case}/{host}: guest or inputs changed between hosts")
            identity = digest, auxiliary
            summaries.extend(probe(args, host, case, digest, auxiliary, records))
    with (args.output / "allocations.csv").open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow("host case policy iterations unit calls processes probes lost median minimum maximum liveGuestBytes".split())
        for row in summaries:
            print(*row, flush=True)
            writer.writerow(row)
    with (args.output / "allocation-processes.csv").open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow(["host", "case", "sha256", *PLUGIN_FILES, "round", "position", "policy", "iterations",
                         "unit", "calls", "kept", "lost", "median", "result", "liveGuestBytes"])
        writer.writerows(records)


if __name__ == "__main__":
    main()
