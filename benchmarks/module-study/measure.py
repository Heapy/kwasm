"""Run a fixed amount of work in fresh JVM and Native processes on identical Wasm binaries."""

import argparse
from functools import partial
import hashlib
import json
import os
from pathlib import Path
import platform
import statistics
import subprocess
import sys

import process_receipts

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "vector-study"))
from study import execute, order, paired
from register_study import JAVA_OPTIONS, parse, verify, write

COUNTS = {
    "scalar": 512, "audio": 512, "audio-simd": 4096, "c-mixer": 512,
    "coremark": 1, "compile": 8, "kotlin": 2, "layout": 512, "scroll": 512,
    "state": 512, "suspend": 512, "cli": 0, "fib": 1, "procedures": 128, "binding": 128,
}
# With -Xbatch, late compilations in the invocation path recur at about 2,600 and 5,300
# calls. Pass both milestones for small workloads. Large guests heat the interpreter sooner.
JVM_WARMUPS = {"audio-simd": 4, "fib": 8, "coremark": 8, "kotlin": 12, "procedures": 48, "binding": 48}
PHASES = {"layout", "scroll", "state", "suspend", "compile", "kotlin", "scalar", "procedures"}
GUESTS = {"compile": "guest", "layout": "guest", "scroll": "guest", "c-mixer": "mixer"}
PHASE_SINGLE = {"linkNs", "firstNs", "nextNs"}
FIELDS = ("setupNs", "coldNs", "warmNs", "process", "processCpuNs", "rss", "instructions", "restoreNs", "resumeNs",
          "parkNs", "firstImportNs", "firstNs", "nextNs", "relinkNs", "coldSetupNs", "coldRestoreNs", "coldResumeNs",
          "reusedSetupNs", "reusedRestoreNs", "reusedResumeNs", "coldRecoveryNs", "reusedRecoveryNs",
          "recoveryProcessNs", "recoveryCpuNs", "recoveryRss", "recoveryInstructions")
MAIN = "io.heapy.kwasm.study.MainKt"


def warmup_count(host, case, override=None):
    if not COUNTS[case]:
        return 0
    if override is not None:
        return override
    return JVM_WARMUPS.get(case, 16) if host == "jvm" else 3


def environment(inputs):
    return dict(os.environ, KWASM_COREMARK_WASM=str(inputs / "coremark.wasm"),
                KWASM_STUDY_GUEST=str(inputs / "guest.wasm"), KWASM_KOTLIN_GUEST=str(inputs / "kotlin.wasm"),
                KWASM_CLI_GUEST=str(inputs / "cli.wasm"), KWASM_MIXER_GUEST=str(inputs / "mixer.wasm"))


def command(root, host, java):
    if host == "native":
        runner = os.environ.get("KWASM_NATIVE_RUNNER")
        return ([runner] if runner else []) + [str(root / "native")]
    cp = os.pathsep.join(str(root / "jvm" / part) for part in ("classes", "lib/*"))
    return [java, "--add-modules=jdk.incubator.vector", *JAVA_OPTIONS, "-cp", cp, MAIN]


def fields(text, tag):
    line, = [line for line in text.splitlines() if line.startswith(tag + " ")]
    return {k: int(v) for k, v in (part.split("=") for part in line.split()[1:])}


def requires_compiled(policy, case):
    return policy in ("jit", "jit-closed", "clang", "patch", "llvm", "c") or (
        case in ("scalar", "audio", "state", "suspend", "procedures", "binding")
        and policy not in ("vm", "kernels"))


def check_entry(policy, row):
    if policy in ("vm", "kernels") and row["compiledEntries"]:
        raise ValueError(f"{row['name']}: {policy} unexpectedly entered a compiled module")
    if requires_compiled(policy, row["name"]) and not row["compiledEntries"]:
        raise ValueError(f"{row['name']}: {policy} fell back to VM")


def check_charge(case, counts):
    compiled, kernels, total = counts["compiled"], counts["kernels"], counts["source"]
    if (total <= 0 or min(compiled, kernels) < 0 or compiled + kernels > total
            or not 0 <= counts["exits"] <= counts["entries"] or (compiled + kernels and not counts["entries"])):
        raise ValueError(f"{case}: inconsistent work counts {counts}")


def check_coverage(policy, case, counts):
    check_charge(case, counts)
    compiled, kernels = counts["compiled"], counts["kernels"]
    if (policy != "kernels" and kernels) or (policy in ("kernels", "vm") and compiled):
        raise ValueError(f"{case}: unrequested code for {policy}")
    if case == "audio-simd" and policy == "kernels" and not kernels:
        raise ValueError(f"{case}: requested kernel did not run")
    if requires_compiled(policy, case) and not compiled:
        raise ValueError(f"{case}: {policy} did no compiled work")


def recovery_totals(row):
    """Sum the timed setup, restore and resumption within one process, before comparing pairs."""
    if "coldSetupNs" not in row:
        return {}
    totals = {}
    for state in ("cold", "reused"):
        parts = [row[state + phase + "Ns"] for phase in ("Setup", "Restore", "Resume")]
        if min(parts) < 0 or sum(parts) == 0:
            raise ValueError(f"{state}: invalid restore phases")
        totals[state + "RecoveryNs"] = sum(parts)
    return totals


def summary(trials):
    reference = next(iter(trials.values()))
    return {policy: {
        key: dict(median=statistics.median(row[key] for row in rows),
                  paired=paired(rows, reference, key) if min(row[key] for row in rows + reference) > 0 else None)
        for key in FIELDS if key in rows[0]
    } for policy, rows in trials.items()}


def experiment(args):
    return dict(platform=platform.platform(), java=subprocess.run(
        [args.java, "-version"], capture_output=True, text=True, check=True).stderr if "jvm" in args.hosts else None,
        versions=JAVA_OPTIONS, rounds=args.rounds, hosts=args.hosts, cases=args.cases, policies=args.policies,
        artifacts=args.artifacts, nativeRunner=os.environ.get("KWASM_NATIVE_RUNNER"))


def process_group(args, folder, case, host):
    guest = GUESTS.get(case, case)
    digest = hashlib.sha256((args.inputs / (guest + ".wasm")).read_bytes()).hexdigest()
    roots = {p: args.root / args.artifacts.get(p, "full").format(guest=guest) for p in args.policies}
    commands = {p: command(root, host, args.java) + [p, case] for p, root in roots.items()}
    recoverable = args.checkpoint or args.resume
    manifest = folder / "artifacts.json"
    if args.resume and folder.exists() and not manifest.is_file():
        raise ValueError(f"{folder}: missing checkpoint identity")
    folder.mkdir(exist_ok=args.resume)
    if recoverable:
        identity = dict(guest=digest, policies=list(args.policies),
                        staged={p: process_receipts.artifact_hash(root / host) for p, root in roots.items()})
        process_receipts.bind(manifest, identity, args.resume)
    return digest, commands, partial(process_receipts.run, execute) if recoverable else execute


def run(args, folder, case, host, reference, expected):
    digest, commands, launch = process_group(args, folder, case, host)
    env = environment(args.inputs)
    count = COUNTS[case]
    counts = {}
    caches = {}
    for policy, cmd in commands.items():
        text, _ = launch([*cmd, "0", "0", "1", "breakdown"], folder / f"{policy}-counts.log", env)
        row = parse(text, case, 0)
        if row["hash"] != digest:
            raise ValueError(f"{case}: different guest at generation and execution")
        if reference is None:
            reference = row
        verify(reference, row, "module")
        check_entry(policy, row)
        counts[policy] = fields(text, "BREAKDOWN")
        check_coverage(policy, case, counts[policy])
        if policy in ("jit", "jit-closed", "clang", "patch"):
            caches[policy] = fields(text, "CACHE")
            if not all(caches[policy].values()):
                raise ValueError(f"{case}: empty cache for {policy}")
        source = counts[policy]["source"]
        if source != next(iter(counts.values()))["source"]:
            raise ValueError(f"{case}: different metered work {counts}")
        if expected is not None and counts[policy] != expected[policy]:
            raise ValueError(f"{case}: inconsistent coverage across targets")
    trials = {p: [] for p in commands}
    samples = args.samples if count else 0
    warmups = warmup_count(host, case, args.warmups)
    phases = ["phases"] if case in PHASES else []
    image = folder / "vm.bin"
    if args.restores and case in ("suspend", "state"):
        image.write_bytes(bytes.fromhex(reference["snapshotHex"]))
    for r in range(args.rounds):
        for policy in order(list(commands), r):
            trial = [*commands[policy], str(warmups), str(samples), str(count or 1), "fixed", *phases]
            text, process = launch(trial, folder / f"{r}-{policy}.log", env)
            row = parse(text, case, samples, count)
            verify(reference, row, "module")
            check_entry(policy, row)
            if phases:
                for key, value in fields(text, "PHASES").items():
                    if value:
                        row["relinkNs" if key == "linkNs" else key] = value if key in PHASE_SINGLE else value / count
            row.update(process)
            if image.exists():
                resume = [*commands[policy], "0", "0", "1", "resume", str(image), "phases"]
                trace, replay = launch(resume, folder / f"{r}-{policy}-restore.log", env)
                values = fields(trace, "RESTORE")
                if values.pop("result") != row["result"] or values.pop("bytes") != row["snapshot"]:
                    raise ValueError(f"{case}: different restore result for {policy}")
                for key in ("entries", "again"):
                    check_entry(policy, dict(name=case, compiledEntries=values.pop(key)))
                row.update(values, **recovery_totals(values), recoveryProcessNs=replay["process"],
                           recoveryCpuNs=replay["processCpuNs"], recoveryRss=replay["rss"],
                           recoveryInstructions=replay["instructions"])
            trials[policy].append(row)
    report = dict(operations=count, warmups=warmups, samples=samples, counts=counts, trials=trials,
                  caches=caches, summary=summary(trials))
    write(folder / "report.json", report)
    print(host, case, {p: round(metrics["warmNs" if count else "process"]["median"])
                       for p, metrics in report["summary"].items()}, flush=True)
    return reference, counts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--rounds", type=int, choices=(4, 8, 12, 16), default=8)
    parser.add_argument("--samples", type=int, default=7)
    parser.add_argument("--warmups", type=int, help="override the fixed host and guest warmup schedule")
    parser.add_argument("--restores", action="store_true", help="time cold and second-store restores in fresh processes")
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--cases", nargs="+", choices=COUNTS,
                        default=[c for c in COUNTS if c not in ("procedures", "binding")])
    parser.add_argument("--policies", nargs="+", default=["vm", "kernels", "kotlin"])
    parser.add_argument("--artifact", action="append", default=[], metavar="POLICY=DIRECTORY")
    process_receipts.add_options(parser)
    args = parser.parse_args()
    args.artifacts = dict(item.split("=", 1) for item in args.artifact)
    if len(set(args.policies)) != len(args.policies) or args.samples < 1 or (args.warmups or 0) < 0:
        parser.error("require distinct policies and positive samples")
    args.output.mkdir(parents=True, exist_ok=True)
    info = dict(experiment(args), restores=args.restores)
    if args.checkpoint or args.resume:
        process_receipts.bind(args.output / "settings.json", dict(info, samples=args.samples, warmups=args.warmups), args.resume)
    else:
        write(args.output / "settings.json", info)
    for n, case in enumerate(args.cases):
        reference = expected = None
        for host in args.hosts[::1 if n % 2 == 0 else -1]:
            reference, expected = run(args, args.output / f"{host}-{case}", case, host, reference, expected)


if __name__ == "__main__":
    main()
