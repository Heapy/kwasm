"""Measure two HTTP calls on one service, with capture, and with capture plus cold restoration."""
import argparse
import csv
import hashlib
import json
from pathlib import Path
import platform
import subprocess
from statistics import median

from wasi_study import JAVA, METRICS, TARGETS, build, check_driver, probe, process_receipts, runtime_id, sample
from register_study import mean_interval
from study import order, paired

GUESTS = {"p2": "kotlin-proxy.wasm", "p3": "http-service-echo.wasm"}
MODES = ["live", "save", "restore"]


def controls(suite, evidence):
    requests = json.loads((evidence / "http-requests.json").read_text())
    output = {}
    for case, guest in GUESTS.items():
        control = requests[guest]
        if (hashlib.sha256((suite / guest).read_bytes()).hexdigest() != control["sha256"]
                or not 100_000_000 > control["before"] > control["after"] >= 0 or control["calls"] < 1):
            raise ValueError(f"{guest}: TCK verified a different input or workload")
        image = (evidence / f"http-{case}.bin").read_bytes()
        if not image:
            raise ValueError(f"{guest}: missing service image")
        output[case] = dict(control, size=len(image), image=hashlib.sha256(image).hexdigest())
    return output


def comparable(current, previous):
    # A format revision can change both image digests, independently of the guest work.
    for case in GUESTS:
        for field in ("sha256", "before", "after", "calls", "imports"):
            if field not in current[case] or current[case][field] != previous[case].get(field):
                raise ValueError(f"{case}: different {field} in service controls")


def verify(lines, mode, control):
    expected = [f'FINAL {control["before"]} {control["after"]} {control["final"]}']
    if mode != "live":
        expected.append(f'IMAGE {control["image"]}')
    expected.append(f'SNAPSHOT {control["size"] if mode != "live" else 0}')
    if lines != expected:
        raise ValueError(f"{mode}: image, request fuel or final state differs from the TCK\n{lines}")


def effects(host, case, rows):
    for metric in METRICS:
        if not all(row[metric] > 0 for group in rows.values() for row in group):
            if metric.endswith("Instructions"):
                continue
            raise ValueError(f"{case}: missing {metric}")
        for mode in MODES:
            series = rows[mode]
            references = ["live", "save"] if mode == "restore" else ["live"]
            if "previous-" + mode in rows:
                references.append("previous-" + mode)
            for base in references:
                reference = rows[base]
                ratios = paired(series, reference, metric)
                differences = mean_interval([a[metric] - b[metric] for a, b in zip(series, reference, strict=True)])
                yield dict(host=host, case=case, mode=mode, reference=base, metric=metric, pairs=len(series),
                           median=median(row[metric] for row in series),
                           **{name: round(value, 3) for name, value in zip(
                               ("pct", "low", "high", "delta", "lowDelta", "highDelta"), (*ratios, *differences))})


def measure(args, commands, settings, previous=None):
    programs = {host: list(map(str, cmd)) for host, cmd in commands.items()}
    if previous:
        for host in commands:
            programs["previous-" + host] = list(map(str, previous[host]))
    identity = dict(settings, commands=programs, artifacts=process_receipts.command_artifacts(programs.values()))
    args.output.mkdir(parents=True, exist_ok=True)
    file = args.output / "settings.json"
    if not file.exists() and any((args.output / h).exists() for h in commands):
        raise ValueError(f"{file}: missing process identity")
    process_receipts.bind(file, identity, args.resume)
    summary, processes = [], []
    for case, guest in GUESTS.items():
        for host, program in commands.items():
            root = args.output / host / case
            variants = {}
            for mode in MODES:
                workload = [f"{case}-{mode}", args.suite / guest]
                if previous:
                    variants["previous-" + mode] = [*previous[host], *workload]
                variants[mode] = [*program, *workload]
            for mode, command in variants.items():
                folder = root / mode
                folder.mkdir(parents=True, exist_ok=True)
                lines, _ = probe(folder / "snapshot.log", command, "snapshot")
                key = "baselineControls" if mode.startswith("previous-") else "controls"
                verify(lines, mode.removeprefix("previous-"), settings[key][case])
            print(host, guest, "matched reference images and fuel", flush=True)
            if args.verify:
                continue
            trials = {mode: [] for mode in variants}
            for r in range(args.forks):
                for position, mode in enumerate(order(list(variants), r)):
                    row = sample(root / mode, r, variants[mode], args.iterations, args.samples)
                    trials[mode].append(row)
                    processes.append(dict(host=host, case=case, round=r, position=position, mode=mode,
                                          **dict(row, batchesNs=" ".join(map(str, row["batchesNs"])))))
            summary.extend(effects(host, case, trials))
    if args.verify:
        return
    for name, rows in (("services", summary), ("service-processes", processes)):
        with (args.output / f"{name}.csv").open("w", newline="") as stream:
            out = csv.DictWriter(stream, fieldnames=list(rows[0]), lineterminator="\n")
            out.writeheader()
            out.writerows(rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("suite", type=Path)
    parser.add_argument("evidence", type=Path, help="directory written by verify-snapshot-transfer.py --http")
    parser.add_argument("output", type=Path)
    parser.add_argument("--root", type=Path, default=Path.cwd())
    parser.add_argument("--base-tree", type=Path, help="independent release host for a second runtime revision")
    parser.add_argument("--base-evidence", type=Path, help="transfer record for the baseline runtime")
    parser.add_argument("--forks", type=int, choices=(4, 8, 12, 16), default=8)
    parser.add_argument("--iterations", type=int, default=1)
    parser.add_argument("--samples", type=int, default=7)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--verify", action="store_true", help="check the workload without collecting timings")
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    if args.iterations < 1 or args.samples < 1 or args.samples % 2 == 0:
        parser.error("use positive iterations and a positive odd sample count")
    target = TARGETS[platform.system(), platform.machine()]
    settings = dict(target=target, platform=platform.platform(), runtime=runtime_id(args.root),
                    jvm=subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True).strip(),
                    jvmOptions=JAVA[1:], iterations=args.iterations, samples=args.samples, forks=args.forks,
                    controls=controls(args.suite, args.evidence), modes=MODES)
    if bool(args.base_tree) != bool(args.base_evidence):
        parser.error("--base-tree and --base-evidence are used together")
    previous = None
    if args.base_tree:
        if args.base_tree.resolve() == args.root.resolve():
            parser.error("build each runtime in a separate directory")
        check_driver(args.base_tree, args.root)
        settings.update(baseline=runtime_id(args.base_tree), baselineControls=controls(args.suite, args.base_evidence))
        comparable(settings["controls"], settings["baselineControls"])
        previous = build(args.base_tree.resolve(), target, args.offline, services=True)
    measure(args, build(args.root.resolve(), target, args.offline, services=True), settings, previous)


if __name__ == "__main__":
    main()
