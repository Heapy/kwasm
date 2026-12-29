"""Run one EEMBC multi-context guest on a cooperative VM and a fixed-memory parallel prototype."""

import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import statistics
import subprocess
import sys

HERE = Path(__file__).resolve().parent
PROJECT = HERE.parents[1]
sys.path.insert(0, str(HERE.parent / "tools"))
sys.path.insert(0, str(HERE.parent / "vector-study"))
sys.path.insert(0, str(HERE.parent / "optimizing"))
from baseline import OMIT, fingerprint
from register_study import JAVA_OPTIONS
from study import execute, order, paired

MAIN = "io.heapy.kwasm.benchmarks.threads.ThreadsKt"
VARIANTS = ("cooperative", "trial", "returned")
ARMS = {
    "original": ("cooperative", "cooperative", 4096),
    "off": ("trial", "cooperative", 4096),
    "parallel": ("trial", "parallel", 4096),
    "short": ("cooperative", "cooperative", 128),
    "long": ("cooperative", "cooperative", 16384),
    "returned": ("returned", "cooperative", 4096),
    "small": ("returned", "cooperative", 1024),
    "fair": ("returned", "cooperative", 16384),
    "serial": ("returned", "cooperative", 16777216),
}


def stage(args):
    out = args.work / args.variant
    root = out / "source"
    if root.exists() or (out.resolve().is_relative_to(PROJECT) and
                         "build" not in out.resolve().relative_to(PROJECT).parts):
        raise ValueError(f"{root} must be fresh and outside the project or under build/")
    shutil.copytree(PROJECT, root, ignore=OMIT)
    if args.variant != "returned":
        subprocess.run(["git", "apply", "--no-index", "-"], cwd=root, input=(HERE / "unwind.patch").read_bytes(), check=True)
    if args.variant == "trial":
        subprocess.run(["git", "apply", "--no-index", "-"], cwd=root, input=(HERE / "parallel.patch").read_bytes(), check=True)
        shutil.copy2(HERE / "patch/SharedSegment.kt", root / "wasm-core/src/wasm/core")
    return root


def binaries(directory):
    return [directory / "native", *(p for p in (directory / "jvm").rglob("*") if p.is_file())]


def build(args):
    out = args.work / args.variant
    root = out / "source"
    if not root.exists():
        stage(args)
    target = {("Darwin", "arm64"): "macosArm64", ("Linux", "aarch64"): "linuxArm64",
              ("Linux", "x86_64"): "linuxX64"}[platform.system(), platform.machine()]
    suffix = target[0].upper() + target[1:]
    driver_mode = "trial" if args.variant == "trial" else "cooperative"
    cmd = ["./gradlew", "-Pkotlin.compiler.execution.strategy=in-process", "--max-workers=3", "--no-watch-fs",
           "-Pkwasm.registerVariant=C", "-Pkwasm.validatedStackChecks=false", "-Pkwasm.threadStudy=" + driver_mode,
           ":benchmarks:stageRegisterStudyJvm", f":benchmarks:linkThreadStudyReleaseExecutable{suffix}"]
    subprocess.run(cmd, check=True, cwd=root)
    b = root / "benchmarks/build"
    shutil.copytree(b / "register-study/jvm", out / "jvm")
    shutil.copy2(b / "bin" / target / "threadStudyReleaseExecutable/thread-study.kexe", out / "native")
    files = binaries(out)
    driver = root / "benchmarks/threads"
    records = dict(command=cmd, target=target,
                   driver=fingerprint(root, [p for d in ("src", "native", "jvm", driver_mode)
                                             for p in (driver / d).rglob("*.kt")]),
                   runtime=fingerprint(root, (root / "wasm-core/src").rglob("*.kt")),
                   native=(out / "native").stat().st_size,
                   jvm=sum(p.stat().st_size for p in files[1:]), binary=fingerprint(out, files))
    (out / "build.json").write_text(json.dumps(records, indent=2) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("stage", "build", "run"))
    parser.add_argument("work", type=Path)
    parser.add_argument("--variant", choices=VARIANTS, default="cooperative")
    parser.add_argument("--java", default="java")
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--workers", nargs="+", type=int, choices=(1, 2, 4), default=(1, 4))
    parser.add_argument("--modes", nargs="+", choices=("trace", "step", "alloc", "time", "stop"),
                        default=("trace", "step", "alloc", "time", "stop"))
    parser.add_argument("--arms", nargs="+", choices=tuple(ARMS), default=("original", "off", "parallel"))
    parser.add_argument("--iterations", type=int, choices=(1, 2, 4, 8), default=4)
    parser.add_argument("--rounds", type=int, choices=(2, 4, 8, 12, 16), default=4)
    parser.add_argument("--series", default="paired")
    args = parser.parse_args()
    {"stage": stage, "build": build, "run": run}[args.action](args)


def parse(text, request, warmups, samples):
    header, = [dict(pair.split("=") for pair in line.split()) for line in text.splitlines()
               if line.startswith("backend=")]
    for key, value in request.items():
        if header[key] != str(value):
            raise ValueError(f"{key} mismatch in {header}")
    warm = [int(x) for x in header["warm"].split(",") if x]
    values = [int(x) for x in header["values"].split(",")]
    work = [int(x) for x in header["work"].split(",")]
    work.append(int(header["paid"]))
    if (len(work) != samples + 1 or min(work) <= 0 or len(warm) != warmups or len(values) != samples
            or int(header["first"]) <= 0 or int(header["decode"]) <= 0 or any(w <= 0 for w in warm)):
        raise ValueError(header)
    if request["backend"] == "cooperative" and len(set(work)) > 1:
        raise ValueError(f"non-deterministic fuel for {request}: {work}")
    row = dict(minWork=min(work), maxWork=max(work), register=int(header["register"]), exits=int(header["exits"]))
    mode = request["mode"]
    if mode == "trace" and row["register"] <= 0 or mode != "trace" and (row["register"] or row["exits"]):
        raise ValueError(f"unexpected instrumentation {row}")
    if mode == "alloc":
        valid = [n for n in values if n > 0]
        if len(valid) < (samples + 1) // 2 or any(n <= 0 and n != -1 for n in values):
            raise ValueError(f"not enough allocation samples {values}")
        return dict(row, lost=samples - len(valid), allocation=statistics.median(valid))
    if min(values) <= 0:
        raise ValueError(f"invalid samples: {values}")
    if mode == "stop":
        return dict(row, stopNs=statistics.median(values), maxStopNs=max(values))
    elapsed = statistics.mean(values)
    return dict(row, decodeNs=int(header["decode"]), firstNs=int(header["first"]), warmupNs=sum(warm),
                warmNs=elapsed, contextsPerSecond=1e9 * request["count"] * request["iterations"] / elapsed)


def launch(args, source, builds, base, host, arm, count, expected, mode, r):
    variant, backend, quantum = ARMS[arm]
    directory = args.work / variant
    classpath = os.pathsep.join(str(directory / "jvm" / p) for p in ("classes", "lib/*"))
    cmd = [args.java, *JAVA_OPTIONS, "-cp", classpath, MAIN] if host == "jvm" else [str(directory / "native")]
    warmups = (12 if host == "jvm" else 3) if mode in ("time", "alloc") else (1 if mode == "stop" else 0)
    samples = 7 if mode in ("time", "stop") else 5 if mode == "alloc" else 1
    request = dict(backend=backend, mode=mode, count=count, iterations=args.iterations, quantum=quantum, check=expected)
    command = [*cmd, str(args.work / "threads.wasm"), backend, str(warmups), str(samples), mode,
               str(count), str(args.iterations), str(quantum), str(expected)]
    log = base / f"{mode}-{r}-{arm}.log"
    saved = log.with_suffix(".json")
    meta = dict(command=command, build=builds[variant], input=source)
    if saved.is_file():
        metrics = json.loads(saved.read_text())
        if metrics.pop("meta") != meta:
            raise ValueError(f"changed run {saved}")
        text = log.read_text()
    else:
        text, metrics = execute(command, log)
        metrics["load"] = os.getloadavg()[0]
        saved.write_text(json.dumps(dict(metrics, meta=meta)) + "\n")
    return dict(parse(text, request, warmups, samples), **metrics)


def run(args):
    source = json.loads((args.work / "guest.json").read_text())
    if source["sha256"] != hashlib.sha256((args.work / "threads.wasm").read_bytes()).hexdigest():
        raise ValueError("guest changed")
    builds = {}
    for key in {ARMS[arm][0] for arm in args.arms}:
        directory = args.work / key
        build_meta = json.loads((directory / "build.json").read_text())
        if fingerprint(directory, binaries(directory)) != build_meta["binary"]:
            raise ValueError(f"changed binary {key}")
        builds[key] = build_meta
    reference = [json.loads(line) for line in (args.work / "node.jsonl").read_text().splitlines()]
    output = args.work / args.series
    output.mkdir(exist_ok=True)
    data, diagnostic, processes = [], [], []
    work = {}
    for count in args.workers:
        expected, = [x["result"] for x in reference if x["count"] == count and x["iterations"] == args.iterations]
        for host in args.hosts:
            base = output / host / str(count)
            base.mkdir(parents=True, exist_ok=True)
            for mode in args.modes:
                trials = {key: [] for key in args.arms}
                rounds = args.rounds if mode in ("time", "stop") else 2 if mode == "alloc" else 1
                for r in range(rounds):
                    for key in order(args.arms, r):
                        row = launch(args, source, builds, base, host, key, count, expected, mode, r)
                        if ARMS[key][1] == "cooperative":
                            case = (count, ARMS[key][2])
                            if row["minWork"] != work.setdefault(case, row["minWork"]):
                                raise ValueError(f"changed work: {count} {mode} {key} {row}")
                        trials[key].append(row)
                        if mode in ("time", "stop"):
                            fields = ["firstNs", "warmupNs", "warmNs", "stopNs", "maxStopNs", "instructions",
                                      "rss", "processCpuNs", "process", "minWork", "maxWork", "load"]
                            processes.append([count, args.iterations, host, key, mode, r, *(row.get(k, "") for k in fields)])
                        if mode in ("trace", "step"):
                            diagnostic.append([count, args.iterations, host, key, mode, expected,
                                               *(row[k] for k in ("minWork", "maxWork", "register", "exits"))])
                    metric = dict(time="warmNs", stop="stopNs", alloc="allocation").get(mode, "minWork")
                    print(count, host, mode, r, {k: round(v[-1][metric]) for k, v in trials.items()}, flush=True)
                if mode in ("trace", "step"):
                    continue
                metrics = {"alloc": ("allocation",), "stop": ("stopNs", "maxStopNs"), "time": (
                    "decodeNs", "firstNs", "warmupNs", "warmNs", "contextsPerSecond", "process",
                    "processCpuNs", "rss", "instructions")}[mode]
                for key, series in trials.items():
                    refs = [next(iter(trials))]
                    if key == "parallel":
                        refs += [name for name in ("off", "serial", "fair") if name in trials and name not in refs]
                    if key in ("small", "fair", "serial") and "returned" in trials and "returned" not in refs:
                        refs.append("returned")
                    for ref in refs:
                        for metric in metrics:
                            delta = paired(series, trials[ref], metric)
                            if delta is None:
                                continue
                            value = statistics.median(row[metric] for row in series)
                            unit = "liveThreadBytes" if host == "jvm" else "objects"
                            data.append([count, args.iterations, host, key, ref, unit if mode == "alloc" else metric,
                                         rounds, sum(row.get("lost", 0) for row in series), round(value, 2),
                                         *(round(x, 3) for x in delta)])
    for name, header, rows in (
            ("threads", "workers iterations host policy reference metric pairs lost median pct low high", data),
            ("processes", "workers iterations host policy mode round firstNs warmupNs warmNs stopNs maxStopNs "
                          "instructions rss processCpuNs process minWork maxWork load", processes),
            ("trace", "workers iterations host policy mode checksum minWork maxWork registerEntries exits", diagnostic)):
        if not rows:
            continue
        with (output / (name + ".csv")).open("w", newline="") as stream:
            writer = csv.writer(stream, lineterminator="\n")
            writer.writerow(header.split())
            writer.writerows(rows)


if __name__ == "__main__":
    main()
