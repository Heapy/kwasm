"""Measure WASI guests in fresh JVM and Native release processes. Run from the repository root."""

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import platform
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
import time

from register_study import interval, write


BASE = "cfcc42763bc9b0c7a807b1fd5d7b77450eed6720"
MODULE = Path("benchmarks/wasi-study")
GUESTS = {
    "p1": "sum-p1.wasm",
    "p2": "sum-p2.wasm",
    "stream": "cli-stdio-roundtrip.wasm",
    "http": "http-service-echo.wasm",
    "http-large": "http-service-echo.wasm",
}
TARGETS = {("Darwin", "arm64"): "macosArm64", ("Linux", "x86_64"): "linuxX64"}
JAVA = ["java", "-Xms64m", "-Xmx512m"]
MAIN = "io.heapy.kwasm.benchmarks.wasi.WasiStudyKt"
METRICS = ("coldNs", "warmNs", "coldRss", "warmRss")


def prepare_baseline(root):
    # Overlay the identical measurement harness onto the last commit before this series.
    archive = root / "source.tar"
    subprocess.run(["git", "archive", "--output", archive, BASE], check=True)
    subprocess.run(["tar", "-xf", archive, "-C", root], check=True)
    shutil.copytree(MODULE / "src", root / MODULE / "src")
    shutil.copy(MODULE / "build.gradle.kts", root / MODULE)
    with (root / "settings.gradle.kts").open("a") as out:
        out.write(f'\ninclude(":wasi-study")\nproject(":wasi-study").projectDir = file("{MODULE}")\n')


def build(root, target, offline):
    command = ["./gradlew", "--console=plain", "-Pkotlin.compiler.execution.strategy=in-process",
               "-Pkwasm.wasiStudy=true", ":wasi-study:stageJvm",
               ":wasi-study:linkReleaseExecutable" + target[0].upper() + target[1:]]
    if offline:
        command.append("--offline")
    subprocess.run(command, cwd=root, check=True)
    output = root / MODULE / "build"
    stage = output / "stage"
    return {
        "jvm": JAVA + ["-cp", f"{stage}:{stage}/lib/*", MAIN],
        "native": [output / "bin" / target / "releaseExecutable/wasi-study.kexe"],
    }


def execute(command):
    with tempfile.TemporaryFile(mode="w+") as stdout:
        start = time.perf_counter_ns()
        with subprocess.Popen(command, stdout=stdout) as process:
            _, status, usage = os.wait4(process.pid, 0)
            elapsed = time.perf_counter_ns() - start
            process.returncode = os.waitstatus_to_exitcode(status)
            if process.returncode:
                raise subprocess.CalledProcessError(process.returncode, command)
        stdout.seek(0)
        lines = stdout.read().splitlines()
    return lines, elapsed, usage.ru_maxrss * (1 if sys.platform == "darwin" else 1024)


def sample(command, iterations, samples):
    lines, cold_ns, cold_rss = execute(command + ["cold"])
    if lines != ["OK"]:
        raise ValueError(f"unexpected cold result {lines}")
    lines, _, warm_rss = execute(command + ["warm", str(iterations), str(samples)])
    if len(lines) != samples or not all(re.fullmatch(rf"SAMPLE [1-9]\d* {iterations}", line) for line in lines):
        raise ValueError(f"unexpected warm results {lines}")
    batches = [int(line.split()[1]) for line in lines]
    return {"coldNs": cold_ns, "coldRss": cold_rss, "warmRss": warm_rss,
            "batchesNs": batches, "warmNs": statistics.median(batches) / iterations}


def summarize(data):
    summary = {}
    for key, row in data.items():
        stats = {metric: statistics.median(sample[metric] for sample in row["processes"]) for metric in METRICS}
        stats["snapshotBytes"] = row["snapshotBytes"]
        if key.endswith("/p1/current"):
            before = data[key.removesuffix("current") + "base"]["processes"]
            stats["pairedChangePct"] = {
                metric: interval([math.log(new[metric] / old[metric]) for old, new in zip(before, row["processes"], strict=True)])
                for metric in METRICS
            }
        summary[key] = stats
    return summary


def report(result):
    yield f'## WASI measurements on {result["target"]}'
    yield ""
    yield f'Baseline `{BASE}`. Candidate `{result["revision"]}`.'
    yield (f'Medians over {result["forks"]} processes per mode. Each warm process runs '
           f'{4 * result["iterations"]} warmups then {result["samples"]} × {result["iterations"]} calls.')
    yield ""
    yield "| Host / case / build | Cold ms | Warm ms/op | Cold peak MiB | Warm peak MiB | Snapshot bytes |"
    yield "| --- | ---: | ---: | ---: | ---: | ---: |"
    for key, row in result["summary"].items():
        yield (f'| {key} | {row["coldNs"] / 1e6:.2f} | {row["warmNs"] / 1e6:.3f} | '
               f'{row["coldRss"] / 2**20:.1f} | {row["warmRss"] / 2**20:.1f} | {row["snapshotBytes"]} |')
    yield ""
    yield "Preview 1 paired geometric changes and approximate 95% intervals. Positive values mean higher costs."
    yield ""
    for key, row in result["summary"].items():
        for metric, (mean, low, high) in row.get("pairedChangePct", {}).items():
            yield f"- {key} {metric} {mean:+.1f}% [{low:+.1f}%, {high:+.1f}%]"
    yield ""
    yield ("Cold includes process startup, decoding and exit. Warm commands reuse the decoded guest and "
           "create fresh instances. HTTP reuses an instance for 4 KiB and 262,145-byte requests. Stream echoes 13 bytes to "
           "stdout and stderr. RSS covers the process. Snapshots round-trip before command entry "
           "(Preview 1 paused at `_start`, components initialized before the call).")


def measure(args, commands, target):
    data = {}
    for case, name in GUESTS.items():
        builds = ["base", "current"] if case == "p1" else ["current"]
        for host in ("jvm", "native"):
            print(f"Measuring {host}/{case}", flush=True)
            selected = {
                build: commands[build][host] + [case, args.suite / name]
                for build in builds
            }
            for build, command in selected.items():
                lines, _, _ = execute(command + ["snapshot"])
                if len(lines) != 1 or not re.fullmatch(r"SNAPSHOT [1-9]\d*", lines[0]):
                    raise ValueError(f"missing snapshot for {host}/{case}/{build}: {lines}")
                size = int(lines[0].split()[1])
                if host == "native" and size != data[f"jvm/{case}/{build}"]["snapshotBytes"]:
                    raise ValueError(f"{case}/{build}: different snapshot sizes on JVM and Native")
                data[f"{host}/{case}/{build}"] = {"snapshotBytes": size, "processes": []}
            for fork in range(args.forks):
                for build in builds[::1 if fork % 2 == 0 else -1]:
                    row = sample(selected[build], args.iterations, args.samples)
                    data[f"{host}/{case}/{build}"]["processes"].append(row)
    result = {
        "target": target, "platform": platform.platform(), "baseline": BASE,
        "revision": args.revision,
        "jvm": subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True).strip(),
        "jvmOptions": JAVA[1:], "iterations": args.iterations, "samples": args.samples, "forks": args.forks,
        "sha256": {name: hashlib.sha256((args.suite / name).read_bytes()).hexdigest() for name in GUESTS.values()},
        "data": data, "summary": summarize(data),
    }
    write(args.output / "results.json", result)
    markdown = "\n".join(report(result)) + "\n"
    (args.output / "results.md").write_text(markdown)
    print(markdown)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--suite", type=Path, default=Path("build/wasi-components/suite"))
    parser.add_argument("--output", type=Path, default=Path("build/wasi-study"))
    parser.add_argument("--forks", type=int, choices=[4, 8, 12, 16], default=8)
    parser.add_argument("--iterations", type=int, default=16)
    parser.add_argument("--samples", type=int, default=7)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    args.revision = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    if args.iterations < 1 or args.samples < 1 or args.samples % 2 == 0:
        parser.error("use positive iterations and a positive odd sample count")
    for name in GUESTS.values():
        if not (args.suite / name).is_file():
            parser.error(f"stage {name} with scripts/wasi_components.py first")
    target = TARGETS[platform.system(), platform.machine()]
    args.output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir="build") as directory:
        baseline = Path(directory).resolve()
        prepare_baseline(baseline)
        commands = {"base": build(baseline, target, args.offline), "current": build(Path.cwd(), target, args.offline)}
        measure(args, commands, target)


if __name__ == "__main__":
    main()
