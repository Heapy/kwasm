"""Evaluate repeated JIT refusals with separate original and experimental builds."""
import argparse
from collections import Counter
import csv
import hashlib
from pathlib import Path
import statistics

from measure import GUESTS, check_charge, command, environment, execute, fields, order, paired, parse
import process_receipts
from process_order import delays

STORES = {"coremark": 8, "kotlin": 8, "compile": 16, "scroll": 16, "scalar": 32}
POLICIES = ("vm", "stock", "disabled", "bounded", "precheck")
STRUCTURAL = {"UnsupportedBody", "UnsupportedType", "UnsupportedOperation", "NoClosedLoop"}
METRICS = ("process", "processCpuNs", "rss", "instructions", "totalNs", "firstNs", "repeatNs", "linkNs", "runNs")


def values(line):
    return dict(p.split("=", 1) for p in line.split()[1:])


def validate(text, digest, expected, count, proof):
    module, = [values(line) for line in text.splitlines() if line.startswith("MODULE ")]
    if module["hash"] != digest or int(module["decodeNs"]) <= 0:
        raise ValueError(f"{module}: wrong guest or decode")
    runs = [fields(line, "STORE") for line in text.splitlines() if line.startswith("STORE ")]
    if len(runs) != count:
        raise ValueError(f"{count} stores expected")
    if not proof and any(s.startswith(("BREAKDOWN ", "REQUEST ", "CACHE ", "REGISTER ", "ARMED ")) for s in text.splitlines()):
        raise ValueError("diagnostics enabled for timing")
    for i, row in enumerate(runs):
        if (row["index"] != i or row["result"] != expected or row["closeNs"] < 0
                or min(row["linkNs"], row["runNs"]) <= 0):
            raise ValueError(f"{row}: wrong store, result or interval")
    elapsed = [r["linkNs"] + r["runNs"] + r["closeNs"] for r in runs]
    total = int(module["decodeNs"])
    prefixes = {}
    for number, duration in enumerate(elapsed, 1):
        total += duration
        if number & (number - 1) == 0:
            prefixes[f"total{number}Ns"] = total
    if f"total{count}Ns" not in prefixes:
        raise ValueError(f"{count}: use a power of two for store reuse")
    return dict(firstNs=prefixes["total1Ns"], repeatNs=sum(elapsed[1:]), totalNs=total,
                linkNs=sum(r["linkNs"] for r in runs[1:]), runNs=sum(r["runNs"] for r in runs[1:]), **prefixes)


def check_requests(policy, events, again, first_registers, reused_registers):
    wanted = {}
    for site, reason in events.items():
        if reason == "build":
            wanted[site] = "hit"
        elif reason in STRUCTURAL:
            wanted[site] = {"bounded": "remembered", "precheck": "pruned"}.get(policy, reason)
        else:
            raise ValueError(f"unaccounted first request {reason}")
    # Prechecks happen in module order before the first dynamic hit.
    if again != wanted:
        raise ValueError("wrong cache reuse or changed sites")
    if policy == "precheck":
        rest = [k for k, v in wanted.items() if v != "pruned"]
        split = len(again) - len(rest)
        # visitLoops walks functions in index order. Nested bodies use a work stack.
        pruned = [func for func, _ in list(again)[:split]]
        if pruned != sorted(pruned) or list(again)[split:] != rest:
            raise ValueError("late or reordered precheck or hit")
        if not pruned and reused_registers != first_registers:
            raise ValueError("changed register path without a precheck")
    elif list(again) != list(wanted) or reused_registers != first_registers:
        raise ValueError("changed request order or register path")


def proof(text, policy, source, needs_code, repeats=None):
    """Match the actual chronology, before aggregating anything across stores."""
    first, second, tail = text.split("\nSTORE ")
    if "REQUEST " in tail or "BREAKDOWN " in tail or "REGISTER " in tail:
        raise ValueError("late request or diagnostic")
    rows = []
    for part in (first, second):
        work = fields(part, "BREAKDOWN")
        check_charge(policy, work)
        if work["source"] != source or work["kernels"] or bool(work["compiled"]) != needs_code:
            raise ValueError(f"{policy}: unexpected charge or execution tier {work}")
        events = {}
        for line in part.splitlines():
            if line.startswith("REQUEST "):
                event = values(line)
                key = (int(event["function"]), int(event["body"]))
                if min(key) < 0 or key in events:
                    raise ValueError("duplicate or invalid site")
                events[key] = event["status"]
        count = fields(part, "REGISTER")["entries"]
        if count < 0:
            raise ValueError("invalid register count")
        rows.append((work, events, count))
    work, events, first_registers = rows[0]
    if rows[1][0] != work or (policy == "vm" and events):
        raise ValueError("changed work or unexpected JIT request")
    again = rows[1][1]
    check_requests(policy, events, again, first_registers, rows[1][2])
    if repeats is not None:
        repeats[policy] = again
    cache = fields(tail, "CACHE") if policy != "vm" else dict(regions=0, bytes=0)
    if (cache["regions"] != list(events.values()).count("build") or min(cache.values()) < 0
            or bool(cache["bytes"]) != needs_code or bool(cache["regions"]) != needs_code):
        raise ValueError(f"{policy}: inconsistent code size or cache reuse")
    return work, events, cache, (first_registers, rows[1][2])


def check_original(text, control, expected):
    """The original compiler lacks the study callbacks. Verify all externally observable work."""
    jit = control == "original"
    if not jit and any(expected[k] for k in ("entries", "compiled", "kernels", "bytes", "regions")):
        raise ValueError("unexpected coverage on VM control")
    first, second, tail = text.split("\nSTORE ")
    if "REQUEST " in text or "BREAKDOWN " in tail or "REGISTER " in tail:
        raise ValueError(f"{control}: unexpected JIT instrumentation or late work")
    for run in (first, second):
        work = fields(run, "BREAKDOWN")
        registers = fields(run, "REGISTER")
        if (work.keys() != {"source", "compiled", "kernels", "entries", "exits"}
                or any(expected[k] != v for k, v in work.items())
                or registers != {"entries": expected["firstRegister"]}):
            raise ValueError(f"{control}: original work differs from experimental control")
    if jit:
        if fields(tail, "CACHE") != {k: expected[k] for k in ("bytes", "regions")}:
            raise ValueError("original compiler cache differs from stock trial")
    elif "CACHE " in text:
        raise ValueError("cache installed on original VM")


def site_rows(host, case, digest, backend, first, repeats):
    """Cold requests are in guest order. Prechecks may precede the first hit."""
    positions = {site: n for n, site in enumerate(repeats["precheck"])}
    for n, ((fn, body), reason) in enumerate(first.items()):
        site = fn, body
        yield dict(host=host, case=case, sha256=digest, group=backend, position=n,
                   function=fn, body=body, first=reason, precheckPosition=positions[site],
                   **{p: repeats[p][site] for p in POLICIES if p != "vm"})


def armed_count(text, count):
    first, second, tail = text.split("\nSTORE ")
    if "ARMED " in tail:
        raise ValueError("late loop admission")
    previous = None
    for run in (first, second):
        lines = [line for line in run.splitlines() if line.startswith("ARMED ")]
        if len(lines) != 1:
            raise ValueError("expected one admission pass per store")
        armed = fields(lines[0], "ARMED")["loops"]
        if (armed < count or (previous is not None and armed != previous)
                or any(tag in run.split(lines[0], 1)[0] for tag in ("REQUEST ", "BREAKDOWN "))):
            raise ValueError("late or inconsistent loop admission")
        previous = armed
    return previous


def check_filter(anchor, candidate, before, armed, vm_registers):
    work, events, cache, registers = candidate
    if not 0 <= armed <= before or len(events) > armed:
        raise ValueError("inconsistent loop selection")
    if work != anchor[0] or cache != anchor[2]:
        raise ValueError("filter changed fuel, compiled work, exits or cache")
    expected = anchor[1]
    if (list(events) != [k for k in expected if k in events]
            or any(expected[k] != value for k, value in events.items())
            or any(status == "build" and k not in events for k, status in expected.items())):
        raise ValueError("filter changed a compilation or request order")
    if not armed and registers != (vm_registers, vm_registers):
        raise ValueError("empty selection interferes with the VM")


def frame_sites(host, case, digest, backend, first, filtered):
    for n, ((fn, body), reason) in enumerate(first.items()):
        yield dict(host=host, case=case, sha256=digest, group=backend, position=n, function=fn, body=body,
                   first=reason, frames=filtered.get((fn, body), "absent"))


def policies(frames):
    return ("vm", "stock", "frames") if frames else POLICIES


def offline(command, output, env):
    raise ValueError(f"{output}: missing trial in reporting mode")


def experiment(args, host, case, backend, sites=None):
    run = offline if args.report else execute
    name = GUESTS.get(case, case)
    digest = hashlib.sha256((args.inputs / f"{name}.wasm").read_bytes()).hexdigest()
    reference = (args.matrix / "results" / "initial" / f"{host}-{case}" / "vm-counts.log").read_text()
    original = parse(reference, case, 0)
    source = fields(reference, "BREAKDOWN")["source"]
    if original["hash"] != digest:
        raise ValueError("guest differs from original survey")
    target = args.output / host / case / backend
    if args.report:
        if not all((target / name).is_file() for name in ("settings.json", "arms.json")):
            raise ValueError(f"{target}: missing experiment metadata")
    else:
        target.mkdir(parents=True, exist_ok=True)
    env = environment(args.inputs)
    stores = STORES[case]
    base = command(args.build / host, host, args.java)
    commands = {p: base + ["vm" if p == "vm" else backend, case, "0", "0", str(stores), "stores", p]
                for p in policies(args.frames)}
    identity = dict(sha256=digest, rounds=args.rounds, commands=list(commands.items()),
                    staged=process_receipts.command_artifacts(commands.values()),
                    control=hashlib.sha256(reference.encode()).hexdigest())
    process_receipts.bind(target / "settings.json", identity, args.resume)
    anchor = None
    metadata = {}
    repeats = {}
    for p, cmd in commands.items():
        trace = cmd[:-3] + ["2", "stores", p, "proof"]
        text, _ = process_receipts.run(run, trace, target / f"{p}-proof.log", env)
        validate(text, digest, original["result"], 2, True)
        needs_code = p != "vm" and (case == "scalar" or (host == "jvm" and case in {"coremark", "scroll"}))
        snapshot = proof(text, p, source, needs_code, repeats)
        work, events, cache, registers = snapshot
        if args.frames:
            if p == "vm" and "ARMED " in text:
                raise ValueError("VM unexpectedly inspected JIT candidates")
            armed = 0 if p == "vm" else armed_count(text, len(events))
        if p == "stock":
            anchor = snapshot
        elif p == "frames":
            check_filter(anchor, snapshot, metadata["stock"]["armed"], armed, metadata["vm"]["firstRegister"])
            if sites is not None:
                sites.extend(frame_sites(host, case, digest, backend, anchor[1], events))
        elif p != "vm" and (snapshot[:3] != anchor[:3] or list(events) != list(anchor[1]) or
                            registers[0] != anchor[3][0]):
            raise ValueError(f"{p}: different work, sites or cache")
        reasons = Counter(s for s in events.values() if s != "build")
        declined = sum(reasons.values())
        if declined > 256:
            raise ValueError("fixture exceeds rejection cache")
        metadata[p] = dict(host=host, case=case, sha256=digest, group=backend, policy=p, stores=stores,
                           **work, **cache, requests=len(events), declines=declined,
                           skipped=declined if p in ("bounded", "precheck") else 0,
                           firstRegister=registers[0], reusedRegister=registers[1],
                           reasons=" ".join(f"{r}={n}" for r, n in sorted(reasons.items())))
        if args.frames:
            metadata[p]["armed"] = armed
    before = command(args.baseline / host, host, args.java)
    controls = {p: before + [mode, case, "0", "0", str(stores), "stores", p]
                for p, mode in (("original-vm", "vm"), ("original", backend))}
    commands = {**controls, **commands}
    if not (target / "arms.json").is_file() and any(target.glob("[0-9]*-*.log")):
        raise ValueError(f"{target}: unbound timing observations")
    process_receipts.bind(target / "arms.json", dict(sha256=digest, rounds=args.rounds,
                          commands=list(commands.items()), staged=process_receipts.command_artifacts(commands.values())),
                          args.resume)
    for p, cmd in controls.items():
        trace = cmd[:-3] + ["2", "stores", p, "proof"]
        text, _ = process_receipts.run(run, trace, target / f"{p}-proof.log", env)
        validate(text, digest, original["result"], 2, True)
        expected = metadata["vm" if p == "original-vm" else "stock"]
        check_original(text, p, expected)
        # Request counts and reasons are not observed by the original implementation.
        metadata[p] = dict(expected, policy=p, requests=None, declines=None, reasons="")
        if args.frames:
            metadata[p]["armed"] = None
    if sites is not None and not args.frames:
        sites.extend(site_rows(host, case, digest, backend, anchor[1], repeats))
    print(host, case, backend, metadata["stock"]["requests"], "requests,",
          metadata["stock"]["declines"], "declined", flush=True)
    if args.proof_only:
        return [], []
    arms = list(commands)
    samples = {p: [] for p in arms}
    for r in range(args.rounds):
        for pos, p in enumerate(order(arms, r)):
            path = target / f"{r}-{p}.log"
            text, metrics = process_receipts.run(run, commands[p], path, env)
            times = validate(text, digest, original["result"], stores, False)
            receipt = process_receipts.read(path, text)
            samples[p].append(dict(**metadata[p], round=r, position=pos, startedNs=receipt["startedNs"],
                                   load=receipt["load"], **metrics, **times))
    totals = []
    for index, p in enumerate(arms):
        for control in arms[:max(index, 1)]:
            result = dict(**metadata[p], reference=control, rounds=args.rounds)
            for metric in METRICS:
                stats = paired(samples[p], samples[control], metric)
                result[metric] = statistics.median(row[metric] for row in samples[p])
                for suffix, value in zip(("Pct", "Low", "High"), stats or (None,) * 3):
                    result[metric + suffix] = value
            totals.append(result)
    return [s for series in samples.values() for s in series], totals


def confirm(args, groups, frames=False):
    """Keep the original data intact and take all new timings for a flagged group."""
    origin = args.repeat_delayed
    if origin.resolve() == args.output.resolve():
        raise ValueError("use a separate directory for the confirmation")
    source = origin / ("admission-processes.csv" if frames else "retry-processes.csv")
    with source.open(newline="") as stream:
        flagged = {(r["host"], r["case"], r["group"]) for r in delays(csv.DictReader(stream)) if r["flagged"]}
    chosen = [group for group in groups if group in flagged]
    if not chosen:
        return []
    marker = args.output / "confirmation.json"
    if args.output.exists() and not marker.exists() and any(args.output.iterdir()):
        raise ValueError("confirmation needs a fresh output directory")
    args.output.mkdir(parents=True, exist_ok=True)
    process_receipts.bind(marker, dict(original=hashlib.sha256(source.read_bytes()).hexdigest(), groups=chosen),
                          args.resume)
    # The normal experiment checks guest, executable, command and proof identity before launching any trial.
    for host, case, backend in chosen:
        src = origin / host / case / backend
        target = args.output / host / case / backend
        target.mkdir(parents=True, exist_ok=True)
        for name in ("settings.json", "arms.json", *(
                f"{p}-proof.{suffix}" for p in ("original-vm", "original", *policies(frames))
                for suffix in ("log", "process.json"))):
            data = (src / name).read_bytes()
            path = target / name
            if path.exists():
                if path.read_bytes() != data:
                    raise ValueError(f"{path}: different confirmation inputs")
            else:
                path.write_bytes(data)
    return chosen


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("inputs", "matrix", "build", "output"):
        parser.add_argument(key, type=Path)
    parser.add_argument("--baseline", type=Path, required=True, help="host without changes to the runtime or JIT")
    parser.add_argument("--java", default="java")
    parser.add_argument("--rounds", default=8, type=int, choices=(4, 8, 16))
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--cases", nargs="+", choices=STORES, default=list(STORES))
    parser.add_argument("--repeat-delayed", type=Path, help="repeat complete groups flagged by --delays in this run")
    parser.add_argument("--frames", action="store_true", help="compare generator frame admission with arming every loop")
    parser.add_argument("--report", type=Path, help="verify existing logs and write tables here without timing")
    parser.add_argument("--proof-only", action="store_true")
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    if args.report:
        if args.repeat_delayed or args.report.resolve() == args.output.resolve():
            parser.error("--report needs a separate directory and an explicit set of cases")
        args.resume = True
    groups = []
    for host in args.hosts:
        for case in args.cases:
            backends = ("patch",) if host == "native" else ("jit", "jit-closed") if case == "coremark" else ("jit",)
            groups.extend((host, case, backend) for backend in backends)
    if args.repeat_delayed:
        groups = confirm(args, groups, args.frames)
        if not groups:
            print("No selected group has a delayed process.")
            return
        args.resume = True
    raw, summary, sites = [], [], []
    for host, case, backend in groups:
        samples, totals = experiment(args, host, case, backend, sites)
        raw.extend(samples)
        summary.extend(totals)
    prefix = "admission" if args.frames else "retry"
    destination = args.report or args.output
    destination.mkdir(parents=True, exist_ok=True)
    for name, rows in ((prefix + "-sites", sites), (prefix + "-processes", raw), (prefix, summary)):
        if not rows:
            continue
        with (destination / f"{name}.csv").open("w", newline="") as stream:
            columns = list(dict.fromkeys(k for row in rows for k in row))
            out = csv.DictWriter(stream, fieldnames=columns, lineterminator="\n")
            out.writeheader()
            out.writerows(rows)


if __name__ == "__main__":
    main()
