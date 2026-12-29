"""Interleave original VM, current VM, policies and external runtimes in fresh processes."""

import argparse
from copy import copy
import csv
import hashlib
import json
import os
from pathlib import Path
import statistics
import time

from profiles import HERE, check_run, command, environment, read
from call_report import placements
from measure import COUNTS, GUESTS, check_charge, fields, warmup_count
from lifetime import CALLS, cumulative, rows
from register_study import JAVA_MAIN, JAVA_OPTIONS, parse, verify, write
from study import execute, order, paired
from process_receipts import command_artifacts, bind, launch_load

METRICS = ("setupNs", "coldNs", "firstNs", "warmNs", "process", "processCpuNs", "rss", "instructions")
QUANTITIES = {**COUNTS, "plugin": 4, "kotlin-echo": 16, "fuel": COUNTS["coremark"]}
KOTLIN_CHASM = {"cli", "compile", "layout", "scroll", "kotlin", "kotlin-echo"}
MODULES = {**GUESTS, "fuel": "coremark", "kotlin-echo": "kotlin"}


def baseline(root, host, java):
    if host == "native":
        return [str(root / host)]
    cp = os.pathsep.join(str(root / host / part) for part in ("classes", "lib/*"))
    return [java, *JAVA_OPTIONS, "-cp", cp, JAVA_MAIN]


def comparator(text, name, size, samples, operations, tag="CHASM"):
    head, = [dict(pair.split("=") for pair in line.split()[1:])
             for line in text.splitlines() if line.startswith(tag + " ")]
    rows = [dict(pair.split("=") for pair in line.split()[1:])
            for line in text.splitlines() if line.startswith("SAMPLE ")]
    if head["name"] != name or int(head["bytes"]) != size or len(rows) != samples:
        raise ValueError(f"{name}: mismatched {tag} workload")
    if any(int(r["count"]) != operations or int(r["elapsedNs"]) <= 0 for r in rows):
        raise ValueError(f"{name}: mismatched {tag} operations")
    data = {field: int(head[field]) for field in ("setupNs", "coldNs", "result")}
    if min(data["coldNs"], data["setupNs"]) <= 0 or bool(operations) != bool(samples):
        raise ValueError(f"{name}: mismatched {tag} phases")
    if samples:
        data["warmNs"] = statistics.mean(int(r["elapsedNs"]) / operations for r in rows)
    return data


def check_ui(text, tag, size, result, expected):
    trial = comparator(text, "scroll", size, 0, 0, tag)
    stream, = [json.loads(line.split(" ", 1)[1]) for line in text.splitlines() if line.startswith("PLACEMENTS ")]
    if (trial["result"] != int(result) or stream != expected or
            any(type(n) is not int for event in stream for n in event)):
        raise ValueError(f"{tag}: different UI arguments or result")


def phases(text, case, count):
    timing, = rows(text, "PHASES")
    if case == "scroll":
        if timing["firstImportNs"] <= 0 or count <= 0:
            raise ValueError(f"{case}: missing first import")
        return {"firstImportNs": timing["firstImportNs"] / count}
    if set(timing) != {"linkNs", "firstNs", "nextNs"} or min(timing.values()) <= 0:
        raise ValueError(f"{case}: missing fresh store")
    return {"reusedLinkNs": timing["linkNs"], "reusedInvokeNs": timing["firstNs"],
            "reusedFirstNs": timing["linkNs"] + timing["firstNs"], "reusedNextNs": timing["nextNs"]}


def totals(text, calls, first):
    return {f"total{n}Ns": t for n, t in cumulative(text, calls, first).items()}


def contrast(output, label, trials, references, extra=()):
    for reference in references:
        base = trials[reference]
        for name, series in trials.items():
            if reference != "original" and name == reference:
                continue
            if len(base) != len(series):
                raise ValueError(f"{label}: incomplete series")
            for metric in (*METRICS, *extra):
                if metric not in series[0]:
                    continue
                change = paired(series, base, metric) or [None] * 3
                output.append([*label, name, reference, metric, len(base), statistics.median(r[metric] for r in series),
                               *[round(x, 3) if x is not None else "" for x in change]])


def needs_code(case, label):
    return (label.startswith("fixed-") or
            case == "kotlin" and label.startswith(("aot-", "reg-", "typed-", "outer-")) or
            case in ("coremark", "fuel") and label.startswith("edge-") or
            case == "scroll" and label.startswith("layout-") or
            case == "fib" and label.split("+")[0] == "recursive" or
            case in ("coremark", "fuel", "kotlin", "scroll") and label.startswith("take-"))


def paid_work(text, case, label, expected):
    return check_policy(fields(text, "BREAKDOWN"), case, label, expected)


def check_policy(counts, case, label, expected):
    check_charge(case, counts)
    if expected is not None and counts["source"] != expected:
        raise ValueError(f"{case}/{label}: source fuel differs from {expected}")
    vm_modes = {"vm", "folded", "terminal", "indexed", "access", "extensions", "extensions-all"}
    if counts["kernels"] or label in vm_modes and (counts["compiled"] or counts["entries"]):
        raise ValueError(f"{case}/{label}: unexpected optimized tier")
    if needs_code(case, label) and not counts["compiled"]:
        raise ValueError(f"{case}/{label}: no paid compiled work")
    return counts


def bind_artifacts(path, commands, probe, guest, auxiliary, coverage, resume, report=False):
    """Treat the command order and staged contents as part of a paired trial."""
    receipts = path / "settings.json"
    identity = dict(arms=list(commands.items()), probe=probe, sha256=guest, inputs=auxiliary,
                    diagnostics=coverage)
    if report:
        if receipts.is_file():
            # The binaries may have been archived. Trial positions still require the original arm order.
            identity["artifacts"] = json.loads(receipts.read_text())["artifacts"]
            bind(receipts, identity, True)
        return
    if not receipts.exists() and any(path.glob("*.log")):
        raise ValueError(f"{path}: previous trials cannot be bound to a new build")
    files = command_artifacts(commands.values())
    bind(receipts, dict(identity, artifacts=files), resume)


def receipt(path, cmd, digest, auxiliary, text, strict):
    saved = json.loads(path.read_text())
    if (saved["command"] != cmd or saved["sha256"] != digest or
            any(saved.get(k) != v for k, v in auxiliary.items()) or
            (strict or "log" in saved) and saved.get("log") != hashlib.sha256(text.encode()).hexdigest()):
        raise ValueError(f"{path}: inputs, command or output changed")
    return saved


def coverage_log(directory, case, policy, digest, *, base=None, build=None, inputs=None):
    """Reuse a single metered invocation and, optionally, require the same uninstrumented trial build."""
    settings = json.loads((directory / "settings.json").read_bytes())
    command = dict(settings["arms"]).get(policy)
    if (not command or command[-1] != policy or policy not in settings["diagnostics"]
            or settings["sha256"] != digest or settings["probe"][0] != case
            or any(settings["inputs"].get(k) != v for k, v in (inputs or {}).items())):
        raise ValueError(f"{directory}/{policy}: mismatched proof")
    if build is not None and (not build["artifacts"] or command[:-1] != base or
                              any(settings["artifacts"].get(k) != v for k, v in build["artifacts"].items()) or
                              any(settings["inputs"].get(k) != v for k, v in build["inputs"].items())):
        raise ValueError(f"{directory}/{policy}: different host or auxiliary inputs")
    path = directory / f"coverage-{policy}.log"
    text = path.read_text()
    receipt(path.with_suffix(".json"), command + [case, "0", "0", "1", "breakdown"],
            digest, settings["inputs"], text, True)
    return text


def save_receipt(path, cmd, digest, auxiliary, text, **metrics):
    pending = path.with_suffix(".tmp")
    write(pending, dict(command=cmd, sha256=digest, log=hashlib.sha256(text.encode()).hexdigest(), **auxiliary, **metrics))
    pending.replace(path)


PLUGIN_FILES = {"graphSha256": "graph.bin", "labelsSha256": "labels.bin"}


def guest_inputs(inputs, case):
    guest = MODULES.get(case, case)
    data = (inputs / (guest + ".wasm")).read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    auxiliary = {}
    if case == "plugin":
        auxiliary = {p: hashlib.sha256((inputs / p).read_bytes()).hexdigest()
                     for p in PLUGIN_FILES.values()}
    return data, digest, auxiliary


def resume_point(path, names, rounds):
    """Only a contiguous prefix can be extended in the prescribed launch order."""
    missing = False
    last = 0
    for r in range(rounds):
        for name in order(names, r):
            log = path / f"{r}-{name}.log"
            meta = log.with_suffix(".json")
            if log.is_file() != meta.is_file():
                raise ValueError(f"{log}: incomplete trial, archive the unfinished files first")
            if not meta.is_file():
                missing = True
                continue
            if missing:
                raise ValueError(f"{log}: earlier trial is missing")
            started = json.loads(meta.read_text()).get("startedNs")
            if type(started) is not int or started <= last:
                raise ValueError(f"{meta}: cannot resume without ordered launch times")
            last = started


def run(args, case, host):
    path = args.output / host / case
    if not args.report:
        path.mkdir(parents=True, exist_ok=True)
    env = environment(args.inputs)
    data, digest, auxiliary = guest_inputs(args.inputs, case)
    commands = {"original": baseline(args.original, host, args.java)}
    labels = {}
    for policy in args.policies:
        commands[policy] = command(args, host) + [policy]
        labels[policy] = policy
    for name, root in args.control:
        commands[name] = baseline(Path(root), host, args.java)
        labels[name] = 'vm'
    for name, mode, root in args.variant:
        alternative = copy(args)
        alternative.build = Path(root)
        commands[name] = command(alternative, host) + [mode]
        labels[name] = mode
    if case in ("coremark", "fib", "plugin") and args.mode == "steady" and not args.no_chasm:
        commands["chasm"] = command(args, host) + ["chasm"]
    if case in KOTLIN_CHASM and args.chasm_kotlin:
        external = copy(args)
        external.build = args.chasm_kotlin
        commands["chasm"] = command(external, host) + ["chasm"]
    if args.v8 and case in KOTLIN_CHASM | {"coremark", "plugin"}:
        driver = HERE / "v8.mjs"
        commands["v8"] = [str(args.v8), str(driver)]
        auxiliary[driver.name] = hashlib.sha256(driver.read_bytes()).hexdigest()
    count = QUANTITIES[case]
    warmups = warmup_count(host, {"kotlin-echo": "kotlin", "plugin": "kotlin", "fuel": "coremark"}.get(case, case))
    samples = args.samples if count and args.mode == "steady" else 0
    calls = [n for n in CALLS if n <= args.max_calls]
    if args.mode == "lifetime":
        probe = [case, "0", "0", "1", "lifetime", ",".join(map(str, calls))]
    else:
        probe = [case, str(warmups), str(samples), str(count or 1), "fixed"]
        if args.mode == "phases":
            probe.append("phases")
    bind_artifacts(path, commands, probe, digest, auxiliary, args.separate_coverage, args.resume, args.report)
    strict = (path / "settings.json").is_file()
    def diagnostic(log, cmd):
        meta = log.with_suffix(".json")
        if args.report or (args.resume and meta.is_file()):
            text = log.read_text()
            receipt(meta, cmd, digest, auxiliary, text, strict)
        else:
            text, _ = execute(cmd, log, env)
            save_receipt(meta, cmd, digest, auxiliary, text)
        return text

    if case == "scroll" and ("chasm" in commands or "v8" in commands):
        stepped = path / "placement-source.tsv"
        diagnostic(stepped, command(args, host) + ["source", case, "0"])
        source = read(stepped)
        result = check_run(source, case, digest, "source")
        expected = placements(source)
        for key in ("chasm", "v8"):
            if key in commands:
                cmd = [*commands[key], case, "0", "0", "1", "fixed", "trace"]
                text = diagnostic(path / f"placement-{key}.log", cmd)
                check_ui(text, key.upper(), len(data), result, expected)

    diagnostics, work = {}, {}
    total = None
    for key in args.separate_coverage:
        log = path / f"coverage-{key}.log"
        cmd = [*commands[key], case, "0", "0", "1", "breakdown"]
        text = diagnostic(log, cmd)
        diagnostics[key] = parse(text, case, 0)
        if diagnostics[key]["hash"] != digest:
            raise ValueError(f"{log}: different guest")
        verify(next(iter(diagnostics.values())), diagnostics[key], key)
        work[key] = paid_work(text, case, labels[key], total)
        if args.variant:
            work[key]["mode"] = labels[key]
        total = work[key]["source"]
    if args.coverage_only:
        return digest, auxiliary, {}, (), work
    extra = {}
    reference = None
    if args.resume:
        resume_point(path, list(commands), args.rounds)
    trials = {name: [] for name in commands}
    previous_start = None
    for r in range(args.rounds):
        for name in order(list(commands), r):
            out = path / f"{r}-{name}.log"
            meta = path / f"{r}-{name}.json"
            cmd = [*commands[name], *probe]
            if args.report or (args.resume and meta.is_file()):
                if not out.is_file() or not meta.is_file():
                    raise ValueError(f"{out}: missing trial")
                text = out.read_text()
                saved = receipt(meta, cmd, digest, auxiliary, text, strict)
                process = saved["metrics"]
                load = saved.get("load")
                started = saved.get("startedNs")
            else:
                load = launch_load()
                started = time.time_ns()
                text, process = execute(cmd, out, env)
                save_receipt(meta, cmd, digest, auxiliary, text, metrics=process, load=load, startedNs=started)
            if trials["original"] and (previous_start is None) != (started is None):
                raise ValueError(f"{out}: missing launch time in a timed series")
            if started is not None and (type(started) is not int or started <= (previous_start or 0)):
                raise ValueError(f"{out}: inconsistent launch time")
            previous_start = started
            if name in ("chasm", "v8"):
                row = comparator(text, case, len(data), samples, count, name.upper())
                if reference is None or row["result"] != reference["result"]:
                    raise ValueError(f"{out}: wrong {name} result")
            else:
                row = parse(text, case, samples, count)
                row["setupNs"] = row["decodeNs"] + row["linkNs"]
                if row["hash"] != digest:
                    raise ValueError(f"{out}: different guest")
                label = labels.get(name, name)
                if name in diagnostics:
                    if row["compiledEntries"] or row["entries"] or row["exits"]:
                        raise ValueError(f"{out}: counters active during timing")
                    verify(diagnostics[name], row, name)
                if needs_code(case, label) and diagnostics.get(name, row)["compiledEntries"] == 0:
                    raise ValueError(f"{out}: missing compiled entry")
                if reference is None:
                    reference = row
                verify(reference, row, name)
            row["firstNs"] = row["setupNs"] + row["coldNs"]
            if args.mode == "phases":
                extra = phases(text, case, count)
            elif args.mode == "lifetime":
                extra = totals(text, calls, row["firstNs"])
            trials[name].append({**row, **process, **extra, "load": load, "startedNs": started})
        print(host, case, r, {k: round(v[-1].get("warmNs", v[-1]["firstNs"]) / 1e6, 3)
                               for k, v in trials.items()}, flush=True)
    return digest, auxiliary, trials, tuple(extra), work


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("original", type=Path, help="frozen register study, jvm/{lib,classes} and native")
    parser.add_argument("output", type=Path)
    parser.add_argument("--tables", type=Path, help="write --report tables separately from the captured run")
    parser.add_argument("--build", type=Path, default=HERE / "build")
    parser.add_argument("--java", default="java")
    parser.add_argument("--rounds", type=int, choices=(4, 8, 12, 16), default=8)
    parser.add_argument("--samples", type=int, default=7)
    parser.add_argument("--mode", choices=("steady", "phases", "lifetime"), default="steady")
    parser.add_argument("--max-calls", type=int, choices=CALLS, default=32)
    parser.add_argument("--cases", nargs="+", choices=QUANTITIES, default=["kotlin", "kotlin-echo", "compile", "coremark"])
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--policies", nargs="+", default=["vm"])
    parser.add_argument("--variant", nargs=3, action="append", default=[], metavar=("NAME", "MODE", "BUILD"),
                        help="additional policy from a separately staged runtime")
    parser.add_argument("--control", nargs=2, action="append", default=[], metavar=("NAME", "ROOT"),
                        help="additional register-only executable staged by baseline.py")
    external = parser.add_mutually_exclusive_group()
    external.add_argument("--no-chasm", action="store_true")
    external.add_argument("--chasm-kotlin", type=Path, metavar="BUILD",
                          help="compare Kotlin/WASI, WAT and UI guests with a staged Chasm adapter")
    parser.add_argument("--v8", type=Path, metavar="NODE", help="compare supported guests with the given Node binary")
    parser.add_argument("--separate-coverage", nargs="+", default=[],
                        help="check these policies in a separate process and require counters off during timing")
    parser.add_argument("--contrast", nargs="+", default=[], help="additional paired reference policies")
    parser.add_argument("--coverage-only", action="store_true", help="prepare separate diagnostics for later --resume")
    reuse = parser.add_mutually_exclusive_group()
    reuse.add_argument("--report", action="store_true")
    reuse.add_argument("--resume", action="store_true", help="reuse completed trials from the same frozen build")
    args = parser.parse_args()
    if args.chasm_kotlin and (args.mode != "steady" or not KOTLIN_CHASM.intersection(args.cases)):
        parser.error("--chasm-kotlin needs steady mode and a Kotlin/WASI, CLI, WAT or UI guest")
    if args.v8 and (args.mode != "steady" or not (KOTLIN_CHASM | {"coremark", "plugin"}).intersection(args.cases)):
        parser.error("--v8 needs steady mode and a Kotlin/WASI, CLI, WAT, compiler plugin, CoreMark or UI guest")
    if args.tables and not args.report:
        parser.error("--tables requires --report")
    tables = args.tables or args.output
    if args.samples < 1 or args.policies[0] != "vm" or len(set(args.policies)) != len(args.policies):
        parser.error("use positive samples and distinct policies starting with vm")
    labels = args.policies + [name for name, _, _ in args.variant] + [name for name, _ in args.control]
    if len(labels) != len(set(labels)) or any(not name or not all(c.isalnum() or c in "+-_" for c in name)
                                             for name in labels):
        parser.error("use distinct alphanumeric policy and variant names with optional +, - or _")
    if set(args.separate_coverage) - set(labels) or len(set(args.separate_coverage)) != len(args.separate_coverage):
        parser.error("coverage policies must run once in this series")
    if args.coverage_only and not args.separate_coverage:
        parser.error("--coverage-only requires --separate-coverage")
    if set(args.contrast) - set(labels):
        parser.error("contrast must run in this series")
    if set(labels).intersection({"original", "chasm", "v8"}):
        parser.error("original, chasm and v8 are reserved")
    if args.mode == "phases" and set(args.cases) - {"kotlin", "compile", "procedures", "scalar", "scroll", "plugin"}:
        parser.error("select cases that support a reused Store or the first-import clock")
    if args.mode == "lifetime" and "cli" in args.cases:
        parser.error("cli exits after its first call")
    results, processes, coverage = [], [], []
    fields = dict.fromkeys((*METRICS, "load"))
    payload = PLUGIN_FILES if "plugin" in args.cases else {}
    header = ["host", "case", "sha256", *payload]
    for case in args.cases:
        total = identity = None
        for host in args.hosts:
            digest, auxiliary, trials, extra, work = run(args, case, host)
            if identity is not None and identity != (digest, auxiliary):
                raise ValueError(f"{case}/{host}: guest or inputs changed between hosts")
            identity = digest, auxiliary
            label = [host, case, digest, *(auxiliary.get(file, "") for file in payload.values())]
            for name, counts in work.items():
                if total is not None and counts["source"] != total:
                    raise ValueError(f"{case}/{host}: inconsistent metered work across hosts")
                total = counts["source"]
                coverage.append(dict(zip(header, label), policy=name, **counts))
            if args.coverage_only:
                continue
            refs = [p for p in dict.fromkeys(("original", "vm", "chasm", "v8", *args.contrast)) if p in trials]
            contrast(results, label, trials, refs, extra)
            fields.update(dict.fromkeys(extra))
            for r in range(args.rounds):
                for position, policy in enumerate(order(list(trials), r)):
                    processes.append(([*label, r, position, policy], trials[policy][r]))
    tables.mkdir(parents=True, exist_ok=True)
    if coverage:
        with (tables / "coverage.csv").open("w", newline="") as stream:
            writer = csv.DictWriter(stream, fieldnames=coverage[0], lineterminator="\n")
            writer.writeheader()
            writer.writerows(coverage)
    if args.coverage_only:
        return
    if any(row["startedNs"] is not None for _, row in processes):
        fields["startedNs"] = None
    with (tables / "processes.csv").open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow([*header, "round", "position", "policy", *fields])
        for key, row in processes:
            writer.writerow([*key, *(row.get(field) for field in fields)])
    with (tables / "results.csv").open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow([*header, "policy", "reference", "metric", "pairs", "median", "pct", "low", "high"])
        writer.writerows(results)


if __name__ == "__main__":
    main()
