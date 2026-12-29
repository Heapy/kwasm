"""Measure WASI guests in fresh JVM and Native release processes. Run from the repository root."""

import argparse
import hashlib
import math
from pathlib import Path
import platform
import re
import shutil
import statistics
import subprocess
import sys
import tempfile

from register_study import interval, write

HERE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(HERE / "vector-study"))
sys.path.insert(0, str(HERE / "module-study"))
import process_receipts
from study import execute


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
METRICS = ("coldNs", "warmNs", "coldRss", "warmRss", "coldCpuNs", "warmCpuNs",
           "coldInstructions", "warmInstructions")


def runtime_id(root):
    digest = hashlib.sha256()
    for module in ("wasm-core", "wasm-snapshot", "wasm-component", "wasm-wasi", "wasm-wasi-components"):
        directory = root / module
        inputs = [directory / "build.gradle.kts", *(p for p in (directory / "src").rglob("*") if p.is_file())]
        for path in sorted(inputs):
            digest.update(path.relative_to(root).as_posix().encode() + b"\0")
            digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()


def check_driver(before, after):
    def sources(root):
        harness = root / MODULE
        driver = root / "benchmarks/src"
        files = [harness / "build.gradle.kts", *(harness / "src").rglob("*.kt"),
                 *driver.glob("*/kotlin/io/heapy/kwasm/benchmarks/PlatformBinary*.kt"),
                 *driver.glob("*/kotlin/io/heapy/kwasm/benchmarks/wasi/**/*.kt")]
        return {p.relative_to(root): p.read_bytes() for p in files}
    if sources(before) != sources(after):
        raise ValueError("use identical WASI measurement drivers for both checkouts")


def prepare_baseline(root):
    # Overlay the identical measurement harness onto the last commit before this series.
    archive = root / "source.tar"
    subprocess.run(["git", "archive", "--output", archive, BASE], check=True)
    subprocess.run(["tar", "-xf", archive, "-C", root], check=True)
    shutil.copytree(MODULE / "src", root / MODULE / "src")
    shutil.copy(MODULE / "build.gradle.kts", root / MODULE)
    streams = Path("benchmarks/src/commonMain/kotlin/io/heapy/kwasm/benchmarks/wasi/Streams.kt")
    (root / streams.parent).mkdir(parents=True, exist_ok=True)
    shutil.copy(streams, root / streams)
    with (root / "settings.gradle.kts").open("a") as out:
        out.write(f'\ninclude(":wasi-study")\nproject(":wasi-study").projectDir = file("{MODULE}")\n')


def build(root, target, offline, services=False):
    command = ["./gradlew", "--console=plain", "-Pkotlin.compiler.execution.strategy=in-process",
               "--max-workers=3", "--no-watch-fs", "-Pkwasm.validatedStackChecks=false",
               "-Pkwasm.wasiStudy=true", ":wasi-study:stageJvm",
               ":wasi-study:linkReleaseExecutable" + target[0].upper() + target[1:]]
    if services:
        command.append("-Pkwasm.wasiServiceStudy=true")
    if offline:
        command.append("--offline")
    subprocess.run(command, cwd=root, check=True)
    output = root / MODULE / "build"
    stage = output / "stage"
    return {
        "jvm": JAVA + ["-cp", f"{stage}:{stage}/lib/*", MAIN],
        "native": [output / "bin" / target / "releaseExecutable/wasi-study.kexe"],
    }


def probe(log, command, *args):
    text, metrics = process_receipts.run(execute, list(map(str, (*command, *args))), log, None)
    saved = process_receipts.read(log, text)
    return text.splitlines(), dict(metrics, load=saved.get("load"), startedNs=saved.get("startedNs"))


def sample(folder, fork, command, iterations, samples):
    lines, cold = probe(folder / f"{fork}-cold.log", command, "cold")
    if lines != ["OK"]:
        raise ValueError(f"unexpected cold result {lines}")
    lines, warm = probe(folder / f"{fork}-warm.log", command, "warm", iterations, samples)
    if len(lines) != samples or not all(re.fullmatch(rf"SAMPLE [1-9]\d* {iterations}", line) for line in lines):
        raise ValueError(f"unexpected warm results {lines}")
    batches = [int(line.split()[1]) for line in lines]
    row = {"coldNs": cold["process"], "warmProcessNs": warm["process"],
           "batchesNs": batches, "warmNs": statistics.median(batches) / iterations}
    for prefix, process in (("cold", cold), ("warm", warm)):
        for suffix, key in (("Rss", "rss"), ("CpuNs", "processCpuNs"), ("Instructions", "instructions"),
                            ("StartedNs", "startedNs"), ("Load", "load")):
            row[prefix + suffix] = process[key]
    return row


def summarize(data):
    summary = {}
    for key, row in data.items():
        stats = {metric: statistics.median(sample[metric] for sample in row["processes"])
                 for metric in METRICS if all(s.get(metric, 0) > 0 for s in row["processes"])}
        base = key.removesuffix("current") + "base"
        measurements = tuple(stats)
        stats["snapshotBytes"] = row["snapshotBytes"]
        if key.endswith("/current") and base in data:
            before = data[base]["processes"]
            stats["pairedChangePct"] = {
                metric: interval([math.log(new[metric] / old[metric]) for old, new in zip(before, row["processes"], strict=True)])
                for metric in measurements if all(s.get(metric, 0) > 0 for s in before)
            }
        summary[key] = stats
    return summary


def report(result):
    yield f'## WASI measurements on {result["target"]}'
    yield ""
    yield f'Baseline `{result["baseline"]}`. Candidate `{result["revision"]}`.'
    yield (f'Medians over {result["forks"]} processes per mode. Each warm process runs '
           f'{4 * result["iterations"]} warmups then {result["samples"]} × {result["iterations"]} calls.')
    yield ""
    yield "| Host / case / build | Cold ms | Warm ms/op | Cold peak MiB | Warm peak MiB | Snapshot bytes |"
    yield "| --- | ---: | ---: | ---: | ---: | ---: |"
    for key, row in result["summary"].items():
        yield (f'| {key} | {row["coldNs"] / 1e6:.2f} | {row["warmNs"] / 1e6:.3f} | '
               f'{row["coldRss"] / 2**20:.1f} | {row["warmRss"] / 2**20:.1f} | {row["snapshotBytes"]} |')
    yield ""
    yield "Paired geometric changes and approximate 95% intervals. Positive values mean higher costs."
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
    settings = {
        "target": target, "platform": platform.platform(), "baseline": args.baseline,
        "revision": args.revision,
        "jvm": subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True).strip(),
        "jvmOptions": JAVA[1:], "iterations": args.iterations, "samples": args.samples, "forks": args.forks,
        "sha256": {name: hashlib.sha256((args.suite / name).read_bytes()).hexdigest() for name in GUESTS.values()},
    }
    programs = [list(map(str, cmd)) for build in commands.values() for cmd in build.values()]
    identity = dict(settings, commands=programs, artifacts=process_receipts.command_artifacts(programs))
    manifest = args.output / "settings.json"
    if not manifest.exists() and any((args.output / h).exists() for h in ("jvm", "native")):
        raise ValueError(f"{args.output}: missing checkpoint identity")
    process_receipts.bind(manifest, identity, args.resume)
    data = {}
    for case, name in GUESTS.items():
        builds = ["base", "current"] if case == "p1" or args.base_tree else ["current"]
        for host in ("jvm", "native"):
            print(f"Measuring {host}/{case}", flush=True)
            selected = {
                build: commands[build][host] + [case, args.suite / name]
                for build in builds
            }
            for build, command in selected.items():
                folder = args.output / host / case / build
                folder.mkdir(parents=True, exist_ok=True)
                lines, _ = probe(folder / "snapshot.log", command, "snapshot")
                if len(lines) != 1 or not re.fullmatch(r"SNAPSHOT [1-9]\d*", lines[0]):
                    raise ValueError(f"missing snapshot for {host}/{case}/{build}: {lines}")
                size = int(lines[0].split()[1])
                if host == "native" and size != data[f"jvm/{case}/{build}"]["snapshotBytes"]:
                    raise ValueError(f"{case}/{build}: different snapshot sizes on JVM and Native")
                data[f"{host}/{case}/{build}"] = {"snapshotBytes": size, "processes": []}
            for fork in range(args.forks):
                for build in builds[::1 if fork % 2 == 0 else -1]:
                    row = sample(args.output / host / case / build, fork, selected[build], args.iterations, args.samples)
                    data[f"{host}/{case}/{build}"]["processes"].append(row)
    result = dict(settings, data=data, summary=summarize(data))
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
    parser.add_argument("--base-tree", type=Path, help="frozen checkout with the same component benchmark driver")
    parser.add_argument("--candidate-tree", type=Path, default=Path.cwd())
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--resume", action="store_true", help="reuse complete matching processes with --base-tree")
    args = parser.parse_args()
    if args.resume and not args.base_tree:
        parser.error("resuming needs a persistent --base-tree because the archived baseline is a temporary build")
    candidate = args.candidate_tree.resolve()
    args.revision = runtime_id(candidate)
    args.baseline = BASE
    if args.base_tree:
        args.base_tree = args.base_tree.resolve()
        if args.base_tree == candidate:
            parser.error("base and candidate must be different checkouts")
        check_driver(args.base_tree, candidate)
        args.baseline = runtime_id(args.base_tree)
    if args.iterations < 1 or args.samples < 1 or args.samples % 2 == 0:
        parser.error("use positive iterations and a positive odd sample count")
    for name in GUESTS.values():
        if not (args.suite / name).is_file():
            parser.error(f"stage {name} with scripts/wasi_components.py first")
    target = TARGETS[platform.system(), platform.machine()]
    args.output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output) as directory:
        baseline = args.base_tree or Path(directory).resolve()
        if not args.base_tree:
            prepare_baseline(baseline)
        commands = {"base": build(baseline, target, args.offline), "current": build(candidate, target, args.offline)}
        measure(args, commands, target)


if __name__ == "__main__":
    main()
