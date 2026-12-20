"""Measure the optional vector backends on the same SSA and audio guest as the default VM."""

import argparse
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


def launch(command, output):
    with output.open("xb") as log:
        begin = time.perf_counter_ns()
        with subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT) as proc:
            _, status, usage = os.wait4(proc.pid, 0)
            elapsed = time.perf_counter_ns() - begin
            proc.returncode = os.waitstatus_to_exitcode(status)
    text = output.read_text()
    if proc.returncode:
        raise RuntimeError(text[-2000:])
    row = text.splitlines()[-1]
    if not row.startswith(("mode=", "probe=")):
        raise ValueError(f"{output}: missing trial data")
    result = dict(pair.split("=", 1) for pair in row.split())
    for key in result:
        if key in ("bytes", "calls", "times"):
            result[key] = list(map(int, result[key].split(",")))
        elif key not in ("mode", "probe"):
            result[key] = int(result[key])
    result["rss"] = usage.ru_maxrss * (1 if platform.system() == "Darwin" else 1024)
    result["process"] = elapsed
    return result


def compare(host, cmd, args):
    folder = args.output / host
    folder.mkdir(parents=True)
    names = subprocess.check_output([*cmd, "list"], text=True).split()
    if names[:2] != ["vm", "scalar"] or len(names) < 3 or len(set(names)) != len(names):
        raise ValueError(f"invalid backend list {names}")
    probes = {}
    for mode in names[1:]:
        data = launch([*cmd, mode, "probe"], folder / f"{mode}-probe.log")
        if (data["probe"] != mode or data["invocations"] != 2048 or data["entries"] != 1
                or data["exits"] or data["calibration"] < 65_536
                or data["calls"] != [0, 100000, 1000000] or len(data["bytes"]) != 3):
            raise ValueError(f"incomplete probe: {data}")
        empty, _, million = data["bytes"]
        if million - empty >= 1_000_000:
            raise ValueError(f"{mode}: managed allocation grew by at least one byte per call: {data}")
        probes[mode] = data
        print(host, mode, "managed bytes", data["bytes"], flush=True)
    trials = {name: [] for name in names}
    for r in range(args.rounds):
        start = (r // 2) % len(names)
        order = names[start:] + names[:start]
        for mode in (order if r % 2 == 0 else order[::-1]):
            row = launch([*cmd, mode, str(args.count), str(args.warmups), str(args.samples)],
                         folder / f"{r}-{mode}.log")
            if (row["mode"] != mode or len(row["times"]) != args.samples or row["count"] != args.count
                    or min(row["times"]) <= 0 or row["exits"] != 0 or row["hits"] != int(mode != "vm")
                    or row["entries"] != 1 + args.count * (args.warmups + args.samples)):
                raise ValueError(f"invalid trial: {row}")
            row["warm"] = statistics.median(row["times"]) / args.count
            row["setup"] = row["decode"] + row["link"] + row["cold"]
            trials[mode].append(row)
            print(host, r, mode, "ns/op", row["warm"], flush=True)
    summary = {}
    for mode, series in trials.items():
        fields = {}
        for key in series[0].keys() - {"mode", "times"}:
            values = [row[key] for row in series]
            fields[key] = statistics.median(values)
        effects = {}
        for ref in ("vm", "scalar"):
            effects[ref] = {
                k: interval([math.log(a[k] / b[k]) for a, b in zip(series, trials[ref])])
                for k in ("warm", "cold", "setup", "rss")
            }
        summary[mode] = {"median": fields, "vs": effects}
        print(host, mode, "warm ns, % vs VM [95% interval]", fields["warm"], effects["vm"]["warm"])
    report = dict(machine=platform.machine(), platform=platform.platform(), host=host, probes=probes,
                  warmups=args.warmups, samples=args.samples, trials=trials, summary=summary)
    (folder / "report.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--rounds", type=int, choices=[4, 8, 12, 16], default=8)
    parser.add_argument("--count", type=int, default=1024)
    parser.add_argument("--warmups", type=int, default=4)
    parser.add_argument("--samples", type=int, default=7)
    parser.add_argument("--java", help="JDK 17 java executable")
    parser.add_argument("--native", type=Path, help="release vector-study.kexe")
    args = parser.parse_args()
    if (not args.java and not args.native) or min(args.count, args.warmups, args.samples) < 1:
        parser.error("select at least one runtime and supply positive counts")
    if args.java:
        root = HERE / "build/stage"
        cp = os.pathsep.join(map(str, (root, root / "lib/*")))
        compare("jvm", [args.java, "-Xbatch", "--add-modules", "jdk.incubator.vector", "-cp", cp,
                        "io.heapy.kwasm.study.StudyKt"], args)
    if args.native:
        compare("native", [str(args.native.resolve())], args)


if __name__ == "__main__":
    main()
