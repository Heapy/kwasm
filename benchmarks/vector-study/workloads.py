"""Compare VM and opt-in loops on a register_study.py --only-c staging directory."""

import argparse
import os
from pathlib import Path
import statistics

from study import execute, order, paired
from register_study import CASES, JAVA_MAIN, JAVA_OPTIONS, parse, verify, write

WARMUPS = 3
SAMPLES = 5
# Short intervals showed timing spikes during JVM measurement. Warm up past 12,000 SIMD calls.
SIMD_OPERATIONS = 4096
OPERATIONS = {
    "coremark": 1, "fuel": 1, "kotlin": 2, "compile": 16, "mixed": 2048, "fib": 8,
    "layout": 1024, "scroll": 1024, "state": 1024, "suspend": 1024, "audio": 512, "c-mixer": SIMD_OPERATIONS,
}


def command(root, host, java):
    if host == "native":
        return [str(root / "native")]
    cp = os.pathsep.join(str(root / "jvm" / part) for part in ("classes", "lib/*"))
    return [java, *JAVA_OPTIONS, "-cp", cp, JAVA_MAIN]


def counters(text, name):
    line, = [line for line in text.splitlines() if line.startswith(name + " ")]
    return {k: int(v) for k, v in (part.split("=") for part in line.split()[1:])}


def check_coverage(text, case, expected, warmups, count):
    coverage = counters(text, "COVERAGE")
    for key in ("functions", "backedges"):
        if coverage[key] != expected[key]:
            raise ValueError(f"{case}: {key} {coverage[key]} != stepped {expected[key]}")
    if (not 0 <= coverage["warmKernelNs"] <= coverage["warmNs"]
            or not 0 <= coverage["kernelNs"] <= coverage["totalNs"]):
        raise ValueError(f"{case}: inconsistent coverage {coverage}")
    if case == "fib" and coverage["functions"] != 2 * 1_346_269 - 1:  # 2 × Fibonacci(31) − 1
        raise ValueError(f"{case}: missing recursive entries {coverage}")
    if case.endswith("-simd"):
        calls = 1 + (warmups + 1) * count
        if (coverage["totalLoops"] != calls or coverage["totalIterations"] != 2048 * calls
                or coverage["totalBackedges"] != 2047 * calls or not coverage["warmKernelNs"]):
            raise ValueError(f"{case}: incorrect loop counts {coverage}")
    return coverage


def phases(cmd, case, count, rounds, folder, env, reference):
    """Keep the extra clocks and cold-store calls out of throughput and CPU measurements."""
    if case in ("layout", "scroll"):
        keys = ("firstImportNs",)
    elif case in ("suspend", "state"):
        keys = ("parkNs", "restoreNs", "resumeNs")
    elif case in ("compile", "kotlin"):
        keys = ("linkNs", "firstNs", "nextNs")
    else:
        return
    divisor = 1 if case in ("compile", "kotlin") else count
    series = {"vm": [], "loops": []}
    for r in range(rounds):
        for mode in order(list(series), r):
            trial = [*cmd, case, str(WARMUPS), "0", str(count), "fixed" if mode == "vm" else mode, "phases"]
            text, _ = execute(trial, folder / f"{r}-{mode}-phases.log", env)
            verify(reference, parse(text, case, 0), "C")
            row = counters(text, "PHASES")
            if any(row[key] <= 0 for key in keys):
                raise ValueError(f"{case}: missing phase timing {row}")
            series[mode].append({key: row[key] / divisor for key in keys})
    summary = {}
    for key in keys:
        medians = {mode: statistics.median(row[key] for row in rows) for mode, rows in series.items()}
        effect = paired(series["loops"], series["vm"], key)
        summary[key] = dict(medians=medians, vsVm=effect)
    write(folder / "phases.json", dict(trials=series, summary=summary))


def cold_command(args, hosts, env):
    """Time the one-shot WASI entry separately from the end-to-end cold-cli comparison."""
    env = dict(env, KWASM_CLI_GUEST=str(args.cli))
    reference = None
    expected = None
    for host, cmd in hosts.items():
        folder = args.output / f"cli-{host}"
        folder.mkdir()
        start = [*cmd, "cli", "0", "0", "1"]
        text, _ = execute([*start, "counts"], folder / "reference.log", env)
        stepped = parse(text, "cli", 0)
        observed = counters(text, "COUNTS")
        if reference is None:
            reference = stepped
            expected = observed
        elif observed != expected:
            raise ValueError("cli: stepped counts differ between hosts")
        verify(reference, stepped, "A")
        text, _ = execute([*start, "coverage"], folder / "coverage.log", env)
        coverage = check_coverage(text, "cli", observed, 0, 0)
        verify(reference, parse(text, "cli", 0), "C")
        series = {"vm": [], "loops": []}
        for r in range(args.rounds):
            for mode in series if r % 4 in (0, 3) else reversed(series):
                text, metrics = execute([*start, "fixed" if mode == "vm" else mode], folder / f"{r}-{mode}.log", env)
                row = parse(text, "cli", 0)
                verify(reference, row, "C")
                series[mode].append(dict(row, **metrics))
        medians = {mode: statistics.median(row["coldNs"] for row in rows) for mode, rows in series.items()}
        effect = paired(series["loops"], series["vm"], "coldNs")
        write(folder / "report.json", dict(trials=series, coldNs=medians, vsVm=effect, coverage=coverage))
        print("cli", host, medians, effect, flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binaries", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--baseline", type=Path, help="Optional earlier --only-c build")
    parser.add_argument("--cli", type=Path, help="Also time _start of the compiled samples/wasi-cli command")
    parser.add_argument("--mixer", type=Path, help="Also compare the auto-vectorized fixtures/audio/mixer.c")
    parser.add_argument("--java", default="java")
    parser.add_argument("--rounds", type=int, choices=(4, 8, 12, 16), default=4)
    extra = ("sub-simd", "mul-simd", "copy-simd", "fill-simd", "fib")
    cases = (*CASES, "audio", "audio-simd", *extra)
    parser.add_argument("--cases", nargs="+", choices=cases, default=cases)
    args = parser.parse_args()
    root = args.binaries
    env = dict(os.environ, KWASM_COREMARK_WASM=str(root / "coremark.wasm"),
               KWASM_STUDY_GUEST=str(root / "guest.wasm"), KWASM_KOTLIN_GUEST=str(root / "kotlin.wasm"))
    if args.mixer:
        env["KWASM_MIXER_GUEST"] = str(args.mixer)
        args.cases = (*args.cases, "c-mixer")
        extra = (*extra, "c-mixer")
    args.output.mkdir(parents=True)
    hosts = {h: command(root / "C", h, args.java) for h in ("jvm", "native")}
    for host, cmd in hosts.items():
        text, _ = execute([*cmd, "loop-snapshot"], args.output / f"{host}.hex")
        (args.output / f"{host}.bin").write_bytes(bytes.fromhex(text.strip()))
    if (args.output / "jvm.bin").read_bytes() != (args.output / "native.bin").read_bytes():
        raise ValueError("JVM and Native produced different loop snapshots")
    for host, other in (("native", "jvm"), ("jvm", "native")):
        execute([*hosts[host], "loop-snapshot", str(args.output / f"{other}.bin")],
                args.output / f"resume-{host}.log")
    if args.cli:
        cold_command(args, hosts, env)
    for case in args.cases:
        # Keep the work identical across variants, including the 100 iterations inside CoreMark.
        count = SIMD_OPERATIONS if case.endswith("-simd") else OPERATIONS[case]
        reference = None
        expected = None
        for host, cmd in hosts.items():
            folder = args.output / f"{case}-{host}"
            folder.mkdir()
            text, _ = execute([*cmd, case, "0", "0", "1", "counts"], folder / "reference.log", env)
            stepped = parse(text, case, 0)
            observed = counters(text, "COUNTS")
            if stepped["plans"]:
                raise ValueError(f"{case}: reference unexpectedly ran register code")
            if reference is None:
                reference = stepped
                expected = observed
            elif observed != expected:
                raise ValueError(f"{case}: stepped counts differ between hosts")
            verify(reference, stepped, "A")
            text, _ = execute([*cmd, case, str(WARMUPS), "0", str(count), "coverage"], folder / "coverage.log", env)
            coverage = check_coverage(text, case, expected, WARMUPS, count)
            verify(reference, parse(text, case, 0), "C")
            variants = {"vm": cmd, "loops": cmd, "profile": cmd}
            if args.baseline and case not in extra:
                variants["base"] = command(args.baseline / "C", host, args.java)
            trials = {key: [] for key in variants}
            for r in range(args.rounds):
                for mode in order(list(variants), r):
                    policy = mode if mode in ("loops", "profile") else "fixed"
                    trial = [*variants[mode], case, str(WARMUPS), str(SAMPLES), str(count), policy]
                    text, metrics = execute(trial, folder / f"{r}-{mode}.log", env)
                    if mode == "profile" and counters(text, "PROFILE")["functions"] <= 0:
                        raise ValueError(f"{case}: profiling did not observe any guest functions")
                    row = parse(text, case, SAMPLES, count)
                    verify(reference, row, "C")
                    row["samples"] = [int(s.split("elapsedNs=")[1]) / count
                                      for s in text.splitlines() if s.startswith("SAMPLE ")]
                    row["warmNs"] = statistics.median(row["samples"])
                    row.update(metrics)
                    trials[mode].append(row)
            summary = {}
            for mode, series in trials.items():
                medians = {k: statistics.median(row[k] for row in series)
                           for k in ("warmNs", "coldNs", "setupNs", "rss", "instructions", "process", "processCpuNs")}
                summary[mode] = dict(median=medians, vsVm=paired(series, trials["vm"], "warmNs"),
                                     instructionsVsVm=paired(series, trials["vm"], "instructions"))
            if "base" in trials:
                summary["vm"]["vsBase"] = {key: paired(trials["vm"], trials["base"], key)
                                           for key in ("warmNs", "instructions")}
            write(folder / "report.json", dict(operations=count, warmups=WARMUPS, samples=SAMPLES, coverage=coverage,
                                               trials=trials, summary=summary))
            print(case, host, coverage, {k: v["vsVm"] for k, v in summary.items() if k != "vm"}, flush=True)
            phases(cmd, case, count, args.rounds, folder, env, reference)


if __name__ == "__main__":
    main()
