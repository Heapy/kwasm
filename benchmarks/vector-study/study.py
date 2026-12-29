"""Measure the optional vector backends on the same SSA and audio guest as the default VM."""

import argparse
import ctypes
import json
import math
import os
from pathlib import Path
import platform
import statistics
import subprocess
import sys
import time

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "tools"))
from register_study import interval

LOOP_PREFIXES = ("loop-", "pinned-", "repin-")


def instructions(pid):
    # Read the exited child before wait4 reaps it. Darwin's rusage_info_v4
    # stores ri_instructions after a 16-byte UUID and 29 uint64 fields.
    if sys.platform != "darwin" or not hasattr(os, "waitid") or not hasattr(os, "WNOWAIT"):
        return 0
    os.waitid(os.P_PID, pid, os.WEXITED | os.WNOWAIT)
    usage = (ctypes.c_uint64 * 37)()
    if ctypes.CDLL("/usr/lib/libproc.dylib").proc_pid_rusage(pid, 4, ctypes.byref(usage)):
        return 0
    return usage[31]


def execute(command, output, env=None):
    with output.open("xb") as log:
        begin = time.perf_counter_ns()
        with subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT, env=env) as proc:
            retired = instructions(proc.pid)
            _, status, usage = os.wait4(proc.pid, 0)
            elapsed = time.perf_counter_ns() - begin
            proc.returncode = os.waitstatus_to_exitcode(status)
    text = output.read_text()
    if proc.returncode:
        raise RuntimeError(f"{output}: child returned {proc.returncode}\n{text[-2000:]}")
    return text, dict(rss=usage.ru_maxrss * (1 if platform.system() == "Darwin" else 1024),
                      process=elapsed, processCpuNs=round((usage.ru_utime + usage.ru_stime) * 1e9),
                      instructions=retired)


def launch(command, output):
    text, metrics = execute(command, output)
    row = text.splitlines()[-1]
    if not row.startswith(("mode=", "probe=")):
        raise ValueError(f"{output}: missing trial data")
    result = dict(pair.split("=", 1) for pair in row.split())
    for key in result:
        if key in ("bytes", "calls", "times"):
            result[key] = list(map(int, result[key].split(",")))
        elif key not in ("mode", "probe", "operation", "hash"):
            result[key] = int(result[key])
    result.update(metrics)
    return result


def order(names, r):
    start = (r // 2) % len(names)
    modes = names[start:] + names[:start]
    return modes if r % 2 == 0 else modes[::-1]


def paired(series, reference, metric):
    """Keep process pairs intact. Hosts without retired instruction counters report null."""
    if len(series) != len(reference):
        raise ValueError(f"{metric}: incomplete pairs")
    if metric == "instructions" and any(row[metric] == 0 for row in series + reference):
        return None
    return interval([math.log(a[metric] / b[metric]) for a, b in zip(series, reference)])


def trial(cmd, mode, operation, digest, count, warmups, samples, log):
    row = launch([*cmd, mode, str(count), str(warmups), str(samples), operation], log)
    vm = mode in ("vm", "profile")
    bindings = 0 if vm else 96 if mode.startswith(LOOP_PREFIXES) else 56
    if (row["mode"] != mode or row["operation"] != operation or row["hash"] != digest
            or len(row["times"]) != samples or row["count"] != count
            or row["bindings"] != bindings or min(row["times"]) <= 0 or row["exits"] != 0
            or row["reuse"] <= 0 or row["hits"] != int(not vm) or row["entries"] != 1 + count * (warmups + samples)):
        raise ValueError(f"invalid trial: {row}")
    row["setup"] = row["decode"] + row["install"] + row["link"] + row["cold"]
    return row


def startup(folder, cmd, names, digest, args):
    """Include actual warmup in the cost of serving a short, fixed series of calls."""
    modes = [name for name in names if name == "vm" or name.startswith("loop-")]
    for calls in args.startup:
        run = folder / f"startup-{calls}"
        run.mkdir()
        trials = {name: [] for name in modes}
        for r in range(args.rounds):
            for mode in order(modes, r):
                row = trial(cmd, mode, args.operation, digest, calls - 1, 0, 1, run / f"{r}-{mode}.log")
                row["cost"] = row["install"] + row["cold"] + row["times"][0]
                trials[mode].append(row)
        summary = {}
        for mode, series in trials.items():
            cost = statistics.median(row["cost"] for row in series)
            effect = paired(series, trials["vm"], "cost")
            summary[mode] = dict(costNs=cost, vsVm=effect)
        print(run, summary, flush=True)
        report = dict(calls=calls, trials=trials, summary=summary)
        (run / "report.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")


def compare(host, cmd, args, digest=None):
    folder = args.output / host
    folder.mkdir(parents=True)
    names = subprocess.check_output([*cmd, "list"], text=True).split()
    if names[:2] != ["vm", "scalar"] or len(names) < 3 or len(set(names)) != len(names):
        raise ValueError(f"invalid backend list {names}")
    if args.operation != "add":
        names = [name for name in names if name == "vm" or name.startswith("loop-")]
    accesses = {"copy": 2, "fill": 1}.get(args.operation, 3)
    probes = {}
    for mode in names:
        data = launch([*cmd, mode, "probe", args.operation], folder / f"{mode}-probe.log")
        if digest is None:
            digest = data["hash"]
        vm = mode in ("vm", "profile")
        loop = mode.startswith(LOOP_PREFIXES)
        calls = 0 if vm else 1 if loop else 2048
        pinned = host == "native" and mode not in ("scalar", "loop-kotlin")
        pins = 2048 if mode.startswith("repin-") else calls if pinned else 0
        if (data["probe"] != mode or data["operation"] != args.operation or data["hash"] != digest
                or data["invocations"] != calls or data["entries"] != 1
                or data["exits"] or data["processed"] != 32768 * accesses or data["backedges"] != 2047
                or data["checks"] != (2048 * accesses if vm else calls) or data["iterations"] != (2048 if loop else 0)
                or data["pins"] != pins
                or data["foreign"] != (2048 if mode.startswith("pinned-") else pins)
                or data["flags"] != int(pinned and mode.startswith("loop-"))):
            raise ValueError(f"invalid execution counters: {data}")
        probes[mode] = data
        if vm:
            continue
        if (data["calibration"] < 65_536
                or data["calls"] != [0, 100000, 1000000] or len(data["bytes"]) != 3):
            raise ValueError(f"incomplete probe: {data}")
        empty, _, million = data["bytes"]
        if million - empty >= 1_000_000:
            raise ValueError(f"{mode}: managed allocation grew by at least one byte per vector: {data}")
        print(host, mode, "managed bytes", data["bytes"], flush=True)
    trials = {name: [] for name in names}
    for r in range(args.rounds):
        for mode in order(names, r):
            row = trial(cmd, mode, args.operation, digest, args.count, args.warmups, args.samples,
                        folder / f"{r}-{mode}.log")
            row["warm"] = statistics.median(row["times"]) / args.count
            trials[mode].append(row)
            print(host, r, mode, "ns/op", row["warm"], flush=True)
    summary = {}
    for mode, series in trials.items():
        fields = {}
        for key in series[0].keys() - {"mode", "operation", "hash", "times"}:
            values = [row[key] for row in series]
            fields[key] = statistics.median(values)
        effects = {}
        for ref in names:
            effects[ref] = {
                k: paired(series, trials[ref], k)
                for k in ("warm", "cold", "setup", "reuse", "rss", "instructions")
            }
        summary[mode] = {"median": fields, "vs": effects}
        print(host, mode, "warm ns, % vs VM [95% interval]", fields["warm"], effects["vm"]["warm"])
    report = dict(machine=platform.machine(), platform=platform.platform(), host=host, probes=probes,
                  operation=args.operation, guestSha256=digest,
                  warmups=args.warmups, samples=args.samples, trials=trials, summary=summary)
    (folder / "report.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    startup(folder, cmd, names, digest, args)
    return digest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--rounds", type=int, choices=[4, 8, 12, 16], default=8)
    parser.add_argument("--count", type=int, default=1024)
    parser.add_argument("--warmups", type=int, default=4)
    parser.add_argument("--samples", type=int, default=7)
    parser.add_argument("--operation", choices=("add", "sub", "mul", "copy", "fill"), default="add",
                        help="compare whole loops, including dispatch and pinning controls for add")
    parser.add_argument("--startup", type=int, nargs="+", default=[], metavar="CALLS",
                        help="also measure cold series of this many calls with no discarded warmup")
    parser.add_argument("--java", help="JDK 17 java executable")
    parser.add_argument("--native", type=Path, help="release vector-study.kexe")
    args = parser.parse_args()
    if (not args.java and not args.native) or min(args.count, args.warmups, args.samples) < 1:
        parser.error("select at least one runtime and supply positive counts")
    if any(n < 2 for n in args.startup) or len(set(args.startup)) != len(args.startup):
        parser.error("startup series must have distinct lengths of at least two calls")
    digest = None
    if args.java:
        root = HERE / "build/stage"
        cp = os.pathsep.join(map(str, (root, root / "lib/*")))
        digest = compare("jvm", [args.java, "-Xbatch", "--add-modules", "jdk.incubator.vector", "-cp", cp,
                                 "io.heapy.kwasm.study.StudyKt"], args)
    if args.native:
        compare("native", [str(args.native.resolve())], args, digest)


if __name__ == "__main__":
    main()
