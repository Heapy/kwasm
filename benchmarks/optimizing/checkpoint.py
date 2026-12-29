"""Interrupt an unmodified Kotlin/WASI guest and cross a live image between independent processes."""

import argparse
from copy import copy
import csv
import hashlib
import json
from pathlib import Path
import re
import statistics

from profiles import HERE, command, environment
from compare import baseline, bind_artifacts
import process_receipts
from measure import execute, fields, order, paired


def streams(text, tag):
    value, = [line.removeprefix(tag + " ") for line in text.splitlines() if line.startswith(tag + " ")]
    out, err = value.split(".")
    return bytes.fromhex(out), bytes.fromhex(err)


def parse(text, digest, role, policy, control=None, *, muted=False):
    line, = [s for s in text.splitlines() if s.startswith("LINK ")]
    setup = dict(item.split("=") for item in line.split()[1:])
    if setup["hash"] != digest or int(setup["setupNs"]) <= 0:
        raise ValueError(f"{policy}: unexpected module or setup time")
    phase = fields(text, role.upper())
    suffix = streams(text, "SUFFIX")
    if phase["fuel"] <= 0 or phase["entries"] < 0 or (phase["entries"] > 0) != (not muted and policy.startswith("park-")):
        raise ValueError(f"{policy}/{role}: invalid coverage or fuel {phase}")
    if role == "park":
        prefix = streams(text, "PREFIX")
        state = (phase["fuel"], suffix, prefix, phase["bytes"], phase["result"])
        if phase["bytes"] <= 0 or control is not None and state != control:
            raise ValueError(f"{policy}: image, output or result changed")
    else:
        state = (phase["fuel"], suffix)
        if control is None or state != control[:2]:
            raise ValueError(f"{policy}: continuation changed output or balance")
    costs = {k: v for k, v in phase.items() if k.endswith("Ns")}
    costs["setupNs"] = int(setup["setupNs"])
    work = ("pauseNs", "captureNs") if role == "park" else ("restoreNs", "resumeNs")
    if min(costs.values()) <= 0:
        raise ValueError("invalid checkpoint timing")
    costs["totalNs"] = costs["setupNs"] + sum(costs[key] for key in work)
    return state, costs, phase["entries"]


def trial(path, cmd, args, legacy=False):
    log = path.with_suffix(".log")
    if legacy:
        record = json.loads(path.with_suffix(".json").read_bytes())
        if record["command"] != cmd:
            raise ValueError(f"{log}: changed command")
        return log.read_text(), record
    if args.report and not log.with_suffix(".process.json").is_file():
        raise ValueError(f"{log}: missing process in report mode")
    text, _ = process_receipts.run(execute, cmd, log, environment(args.inputs))
    return text, process_receipts.read(log, text)


def reference(args, fixed, digest, legacy):
    cmd = command(args, args.hosts[0]) + ["vm", *fixed, "park"]
    text, _ = trial(args.output / "capture", cmd, args, legacy)
    control, _, _ = parse(text, digest, "park", "vm")
    image = args.output / "park.bin"
    raw = bytes.fromhex("".join(line for line in text.splitlines() if re.fullmatch("[0-9a-f]+", line)))
    if len(raw) != control[3] or image.is_file() and image.read_bytes() != raw:
        raise ValueError("invalid or changed reference image")
    if args.report and not image.is_file():
        raise ValueError("missing reference image")
    if not image.exists():
        image.write_bytes(raw)
    fingerprint = hashlib.sha256(raw).hexdigest()
    print("image", len(raw), fingerprint, "fuel", control[0], "prefix", *map(len, control[2]),
          "suffix", *map(len, control[1]), flush=True)
    return image, fingerprint, control


def run(args, processes, coverage):
    folder = args.output
    if not args.report:
        folder.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256((args.inputs / "kotlin.wasm").read_bytes()).hexdigest()
    fixed = ["kotlin", "0", "0", str(args.cut)]
    hosts = {}
    diagnostics = {}
    for host in args.hosts:
        hosts[host] = {"original": baseline(args.original, host, args.java)}
        hosts[host].update({name: command(args, host) + [name] for name in args.policies})
        if args.coverage_build:
            probe = copy(args)
            probe.build = args.coverage_build
            diagnostics[host] = {name: command(probe, host) + [name] for name in args.policies}
    arms = {f"{kind}-{host}-{name}": cmd for kind, group in (("run", hosts), ("proof", diagnostics))
            for host, cmds in group.items() for name, cmd in cmds.items()}
    legacy = args.report and not (folder / "settings.json").exists()
    if legacy and (args.coverage_build or not (folder / "capture.json").is_file()):
        raise ValueError("missing launch settings")
    bind_artifacts(folder, arms, [*fixed, args.rounds], digest, {}, bool(diagnostics), args.resume, args.report)
    image, fingerprint, control = reference(args, fixed, digest, legacy)

    # Touch no timed log until a fresh process has entered each requested backend on both sides.
    expected = {}
    for host, probes in diagnostics.items():
        for role in ("park", "continue"):
            for name, probe in probes.items():
                cmd = probe + [*fixed, role, str(image)]
                text, _ = trial(folder / f"proof-{host}-{role}-{name}", cmd, args)
                _, _, hits = parse(text, digest, role, name, control)
                expected[host, role, name] = hits
                coverage.append(dict(host=host, sha256=digest, image=fingerprint, cut=args.cut,
                                     phase=role, policy=name, entries=hits, fuel=control[0]))
    if args.coverage_only:
        return
    previous = 0
    for host, commands in hosts.items():
        for role in ("park", "continue"):
            trials = {key: [] for key in commands}
            hits = {}
            for r in range(args.rounds):
                for position, policy in enumerate(order(list(commands), r)):
                    path = folder / f"{host}-{role}-{r}-{policy}"
                    cmd = commands[policy] + [*fixed, role, str(image)]
                    text, record = trial(path, cmd, args, legacy)
                    if not legacy:
                        if record["startedNs"] <= previous:
                            raise ValueError(f"{path}: inconsistent launch time")
                        previous = record["startedNs"]
                    _, costs, count = parse(text, digest, role, policy, control, muted=bool(diagnostics))
                    observed = expected.get((host, role, policy), count)
                    if hits.setdefault(policy, observed) != observed:
                        raise ValueError(f"{host}/{policy}: unstable coverage")
                    metrics = record["metrics"]
                    sample = {**costs, **{key: metrics[key] for key in ("rss", "process", "processCpuNs", "instructions")}}
                    trials[policy].append(sample)
                    processes.append(dict(host=host, case="kotlin", group=role, sha256=digest, image=fingerprint,
                                          bytes=control[3], cut=args.cut, fuel=control[0], policy=policy,
                                          round=r, position=position, startedNs=record.get("startedNs"),
                                          load=record.get("load"), entries=count, **sample))
                print(host, role, r, hits, flush=True)
            for label, series in trials.items():
                for ref in ("original", "vm"):
                    if ref == label:
                        continue
                    for key in series[0]:
                        delta = paired(series, trials[ref], key)
                        mid = statistics.median(sample[key] for sample in series)
                        yield [host, digest, fingerprint, control[3], args.cut, role, label, ref, hits[label],
                               args.rounds, key, mid, *(delta or [None] * 3)]


def write_table(path, rows):
    if rows:
        with path.open("w", newline="") as stream:
            writer = csv.DictWriter(stream, fieldnames=list(dict.fromkeys(k for row in rows for k in row)),
                                    lineterminator="\n")
            writer.writeheader()
            writer.writerows(rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("original", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--build", type=Path, default=HERE / "build")
    parser.add_argument("--java", default="java")
    parser.add_argument("--cut", type=int, default=2_700_000)
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--rounds", type=int, choices=(4, 8, 12, 16), default=4)
    parser.add_argument("--policies", nargs="+", default=["vm", "indexed", "park-reg", "park-aot", "park-shared"])
    parser.add_argument("--report", action="store_true")
    parser.add_argument("--resume", action="store_true", help="reuse verified process receipts")
    parser.add_argument("--tables", type=Path, help="write the replay tables separately")
    parser.add_argument("--coverage-build", type=Path, help="measure a muted build and verify entries separately")
    parser.add_argument("--coverage-only", action="store_true", help="verify the capture and both execution phases")
    args = parser.parse_args()
    if args.tables and not args.report or args.report and (args.resume or args.coverage_only):
        parser.error("use --tables only with --report, separately from measurement")
    if args.coverage_only and not args.coverage_build:
        parser.error("--coverage-only requires --coverage-build")
    if "original" in args.policies or len(set(args.hosts)) != len(args.hosts):
        parser.error("use distinct hosts and leave original to the baseline")
    if args.cut < 1 or args.policies[0] != "vm" or len(set(args.policies)) != len(args.policies):
        parser.error("use positive fuel and distinct policies starting with vm")
    processes, coverage = [], []
    rows = list(run(args, processes, coverage))
    target = args.tables or args.output
    target.mkdir(parents=True, exist_ok=True)
    write_table(target / "coverage.csv", coverage)
    if args.coverage_only:
        return
    write_table(target / "processes.csv", processes)
    with (target / "results.csv").open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow("host sha256 image bytes cut phase policy reference entries pairs metric median pct low high".split())
        writer.writerows(rows)


if __name__ == "__main__":
    main()
