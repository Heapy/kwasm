"""Repeat the main regression checks against two already-built checkouts on Apple silicon."""

import argparse
import csv
import json
import math
import os
from pathlib import Path
import shutil
import statistics
import subprocess
import sys
import time

from performance_gate import REQUIRED_SUFFIXES
from register_study import interval

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "module-study"))
from process_receipts import artifact_hash, bind, launch_load

WORKLOADS = [s.split(".")[-1] for s in REQUIRED_SUFFIXES] + [
    "localTransferCheckpointEnabled", "firstInvokeCheckpointEnabled",
]
ORDERS = ("AB", "BA", "BA", "AB")
CLASSPATH = "benchmarks/build/benchmarks/jvm-classpath.txt"
BINARY = "benchmarks/build/benchmarks/macosArm64/classes/macosArm64Benchmark.kexe"


def schedule(args):
    return dict(cases=args.cases, hosts=args.hosts, orders=list(ORDERS) * args.blocks)


def bind_inputs(args, settings):
    identity = schedule(args)
    files = [Path(__file__).resolve(), args.coremark.resolve(strict=True)]
    identity["export"] = os.environ.get("KWASM_COREMARK_EXPORT", "run")
    if "jvm" in args.hosts:
        files.append(Path(shutil.which(args.java)).resolve())
    for arm, checkout in (("A", args.before.resolve()), ("B", args.after.resolve())):
        identity[arm] = str(checkout)
        if "native" in args.hosts:
            files.append(checkout / BINARY)
        if "jvm" in args.hosts:
            cp = checkout / CLASSPATH
            files.append(cp)
            # Gradle includes optional resource paths. A missing entry that
            # becomes present on resume also changes the measured classpath.
            files.extend(Path(e) for e in cp.read_text().strip().split(os.pathsep))
    hashes = {}
    for file in dict.fromkeys(files):
        if not file.exists():
            hashes[str(file)] = None
        elif file.is_dir() and not any(p.is_file() for p in file.rglob("*")):
            hashes[str(file)] = "empty"
        else:
            hashes[str(file)] = artifact_hash(file)
    bind(settings, dict(identity, artifacts=hashes), args.resume)


def run(folder, command):
    with (folder / "run.log").open("a") as log:
        subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=True)


def jvm(folder, args, checkout, name):
    out = folder / "result.json"
    cp = (checkout / CLASSPATH).read_text().strip()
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
    binary = checkout / BINARY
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


def check_prefix(args):
    # A missing receipt followed by a completed trial cannot be filled in the original order.
    missing = False
    for host in args.hosts:
        for name in args.cases:
            for pair, order in enumerate(ORDERS * args.blocks):
                for arm in order:
                    path = args.output / arm / f"{host}-{name}-{pair}.sha256"
                    if not path.is_file():
                        missing = True
                    elif missing:
                        raise ValueError(f"{path}: completed trials must form a prefix of the launch order")


def trial(args, host, name, pair, arm):
    folder = args.output / arm / f"{host}-{name}-{pair}"
    receipt = folder.with_suffix(".sha256")
    info = folder / "timing.json"
    launch = not args.report and not receipt.exists()
    if launch:
        if folder.exists():
            folder.rename(folder.with_name(f"{folder.name}.incomplete-{time.time_ns()}"))
        folder.mkdir(parents=True)
        checkout = args.before if arm == "A" else args.after
        load = launch_load()
        started = time.time_ns()
        begin = time.monotonic_ns()
        (jvm if host == "jvm" else native)(folder, args, checkout, name)
        elapsed = time.monotonic_ns() - begin
        info.write_text(json.dumps(dict(startedNs=started, elapsedNs=elapsed, load=load), allow_nan=False))
    elif args.bound and (not receipt.exists() or receipt.read_text() != artifact_hash(folder)):
        raise ValueError(f"{folder}: missing or changed process evidence")
    samples = (read_jvm if host == "jvm" else read_native)(folder, name)
    if len(samples) != 5 or not all(v > 0 and math.isfinite(v) for v in samples):
        raise ValueError(f"{folder}: incomplete measurement")
    score = statistics.mean(samples)
    if launch:
        pending = receipt.with_suffix(".tmp")
        pending.write_text(artifact_hash(folder))
        pending.replace(receipt)
        print(host, name, pair, arm, score, flush=True)
    # Archived runs may predate timing records. Keep them usable for offline reports.
    return score, samples, json.loads(info.read_bytes()) if info.is_file() else None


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
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--report", action="store_true", help="rebuild summary from existing complete trials")
    mode.add_argument("--resume", action="store_true", help="reuse verified processes of the same builds and schedule")
    parser.add_argument("--label", help="series label in the CSV reports, defaults to the output directory name")
    args = parser.parse_args()
    args.output = args.output.resolve()
    if any(len(set(values)) != len(values) for values in (args.cases, args.hosts)):
        parser.error("specify unique cases and hosts")
    settings = args.output / "settings.json"
    args.bound = settings.exists() or not args.report
    if args.report and args.bound:
        saved = json.loads(settings.read_text())
        if any(saved[k] != value for k, value in schedule(args).items()):
            parser.error("report must match the measured hosts, cases and order")
    if not args.report:
        if args.output.exists() and not (args.resume and settings.is_file()):
            parser.error("use a fresh directory or --resume a bound comparison")
        if not (args.before and args.after and args.coremark):
            parser.error("supply both checkouts and the pinned CoreMark module")
        if args.before.resolve() == args.after.resolve():
            parser.error("two different builds are required")
        paths = {"jvm": CLASSPATH, "native": BINARY}
        for checkout in (args.before, args.after):
            for host in args.hosts:
                path = checkout / paths[host]
                if not path.is_file():
                    parser.error(f"missing {path}")
        os.environ["KWASM_COREMARK_WASM"] = str(args.coremark.resolve(strict=True))
        if "jvm" in args.hosts and not shutil.which(args.java):
            parser.error("supply a Java executable")
        args.output.mkdir(parents=True, exist_ok=args.resume)
        bind_inputs(args, settings)
        if args.resume:
            check_prefix(args)
    summary, raw, rows, launches = {}, [], [], []
    previous_start = 0
    label = args.label or args.output.name
    for host in args.hosts:
        for name in args.cases:
            a, b = [], []
            for pair, order in enumerate(ORDERS * args.blocks):
                for pos, arm in enumerate(order):
                    score, samples, timing = trial(args, host, name, pair, arm)
                    (a if arm == "A" else b).append(score)
                    if timing is not None:
                        started = timing["startedNs"]
                        if started <= previous_start or timing["elapsedNs"] <= 0:
                            raise ValueError("invalid or out-of-order regression process")
                        previous_start = started
                        launches.append([label, host, name, pair, pos, arm, started,
                                         timing["elapsedNs"], timing["load"], *samples])
                raw.append([label, host, name, pair, order, a[-1], b[-1]])
            stats = dict(
                medians=[statistics.median(series) for series in (a, b)],
                percent=interval([math.log(y / x) for x, y in zip(a, b)]),
            )
            summary[f"{host}/{name}"] = stats
            rows.append([label, host, name, len(a), *(format(x, ".9g") for x in stats["medians"]),
                         *(round(x, 3) for x in stats["percent"])])
    if launches and len(launches) != 2 * len(raw):
        raise ValueError("incomplete launch records")
    for file, header, records in [
        ("launches", "run host case pair position arm startedNs elapsedNs load ms1 ms2 ms3 ms4 ms5", launches),
        ("pairs", "run host case pair order beforeMs afterMs", raw),
        ("summary", "run host case pairs beforeMs afterMs pct low high", rows),
    ]:
        if not records:
            continue
        with (args.output / (file + ".csv")).open("w", newline="") as stream:
            writer = csv.writer(stream, lineterminator="\n")
            writer.writerow(header.split())
            writer.writerows(records)
    (args.output / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")


if __name__ == "__main__":
    main()
