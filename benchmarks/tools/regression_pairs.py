"""Repeat the main regression checks against two already-built checkouts on Apple silicon."""

import argparse
import json
import math
import os
from pathlib import Path
import statistics
import subprocess

from performance_gate import REQUIRED_SUFFIXES
from register_study import interval

WORKLOADS = [s.split(".")[-1] for s in REQUIRED_SUFFIXES] + [
    "localTransferCheckpointEnabled", "firstInvokeCheckpointEnabled",
]
ORDERS = ("AB", "BA", "BA", "AB")


def run(folder, command):
    with (folder / "run.log").open("a") as log:
        subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=True)


def jvm(folder, args, checkout, name):
    out = folder / "result.json"
    cp = (checkout / "benchmarks/build/benchmarks/jvm-classpath.txt").read_text().strip()
    run(folder, [
        args.java, "-Xbatch", "-Xmx1g", "-cp", cp, "org.openjdk.jmh.Main", rf".*\.{name}$",
        "-wi", "3", "-i", "5", "-w", "500ms", "-r", "500ms", "-bm", "avgt", "-tu", "ms",
        "-f", "1", "-rf", "json", "-rff", out, "-foe", "true",
    ])


def read_jvm(folder, name):
    out = folder / "result.json"
    item, = json.loads(out.read_text())
    metric = item["primaryMetric"]
    times, = metric["rawData"]
    if (not item["benchmark"].endswith("." + name) or item["mode"] != "avgt"
            or not {"-Xbatch", "-Xmx1g"}.issubset(item["jvmArgs"])
            or item["warmupIterations"] != 3 or item["measurementIterations"] != 5
            or item["warmupTime"] != "500 ms" or item["measurementTime"] != "500 ms"
            or metric["scoreUnit"] != "ms/op"
            or not math.isclose(statistics.mean(times), metric["score"], rel_tol=1e-8)):
        raise ValueError(f"{out}: inconsistent JMH metadata")
    return times


def native(folder, args, checkout, name):
    config = folder / "config.txt"
    config.write_text(f"""name:macosArm64
traceFormat:text
reportFormat:json
iterations:5
warmups:3
iterationTime:500
iterationTimeUnit:ms
outputTimeUnit:ms
mode:avgt
compilationMode:Release
configurationName:main
include:.*\\.{name}$
advanced:nativeFork=perBenchmark
advanced:nativeGCAfterIteration=true
reportFile:{folder / 'result.json'}
""")
    binary = checkout / "benchmarks/build/benchmarks/macosArm64/classes/macosArm64Benchmark.kexe"
    desc = folder / "desc"
    desc.mkdir()
    index = folder / "index.txt"
    run(folder, [binary, config, "--list", index, desc])
    selected, = desc.glob("*.txt")
    raw = folder / "results/shot.txt"
    raw.parent.mkdir()
    run(folder, [binary, config, "--benchmark", index, selected, raw])


def read_native(folder, name):
    desc, = (folder / "desc").glob("*.txt")
    benchmark, config, *_ = desc.read_text().splitlines()
    settings = ("iterations=5", "warmups=3", "iterationTime=500", "iterationTimeUnit=ms",
                "outputTimeUnit=ms", "mode=avgt", "advanced:nativeGCAfterIteration=true")
    fields = config.removeprefix("configuration: ").split(", ")
    if not benchmark.endswith("." + name) or not set(settings).issubset(fields):
        raise ValueError(f"{desc}: inconsistent Native metadata")
    raw = folder / "results/shot.txt"
    return list(map(float, raw.read_text().split(",")))


def trial(args, host, name, pair, arm):
    folder = args.output / arm / f"{host}-{name}-{pair}"
    if not args.report:
        folder.mkdir(parents=True)
        checkout = args.before if arm == "A" else args.after
        (jvm if host == "jvm" else native)(folder, args, checkout, name)
    samples = (read_jvm if host == "jvm" else read_native)(folder, name)
    if len(samples) != 5 or not all(v > 0 and math.isfinite(v) for v in samples):
        raise ValueError(f"{folder}: incomplete measurement")
    score = statistics.mean(samples)
    if not args.report:
        print(host, name, pair, arm, score, flush=True)
    return score


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--before", type=Path)
    parser.add_argument("--after", type=Path)
    parser.add_argument("--coremark", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--cases", nargs="+", choices=WORKLOADS, default=WORKLOADS)
    parser.add_argument("--hosts", nargs="+", choices=("native", "jvm"), default=("native", "jvm"))
    parser.add_argument("--blocks", type=int, choices=range(1, 5), default=1, help="blocks of four pairs")
    parser.add_argument("--report", action="store_true", help="rebuild summary from existing complete trials")
    args = parser.parse_args()
    args.output = args.output.resolve()
    if any(len(set(values)) != len(values) for values in (args.cases, args.hosts)):
        parser.error("specify unique cases and hosts")
    if not args.report:
        if not (args.before and args.after and args.coremark):
            parser.error("supply both checkouts and the pinned CoreMark module")
        if args.before.resolve() == args.after.resolve():
            parser.error("two different builds are required")
        paths = {"jvm": "jvm-classpath.txt", "native": "macosArm64/classes/macosArm64Benchmark.kexe"}
        for checkout in (args.before, args.after):
            for host in args.hosts:
                path = checkout / "benchmarks/build/benchmarks" / paths[host]
                if not path.is_file():
                    parser.error(f"missing {path}")
        os.environ["KWASM_COREMARK_WASM"] = str(args.coremark.resolve(strict=True))
        args.output.mkdir(parents=True)
    summary = {}
    for host in args.hosts:
        for name in args.cases:
            a, b = [], []
            for pair, order in enumerate(ORDERS * args.blocks):
                for arm in order:
                    (a if arm == "A" else b).append(trial(args, host, name, pair, arm))
            summary[f"{host}/{name}"] = dict(
                medians=[statistics.median(series) for series in (a, b)],
                percent=interval([math.log(y / x) for x, y in zip(a, b)]),
            )
    (args.output / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")


if __name__ == "__main__":
    main()
