"""Compare two prebuilt checkouts or the two checkpoint modes on one host."""

import argparse
from datetime import datetime, timezone
import json
import math
from pathlib import Path
import shutil
import statistics
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "benchmarks/tools"))
import performance_gate as gate


ORDER = "ABBABAABBAABABBA"
OUTPUT = Path("benchmarks/build/performance")
RAW = Path("benchmarks/build/reports/benchmarks/main")
INIT = Path(__file__).with_name("benchmark-history.init.gradle").resolve()
WORKLOADS = gate.REQUIRED_SUFFIXES + (
    "ExternalCoreMarkBenchmark.coreMarkWasm",
    "PackedOpcodeDispatchBenchmark.firstInvokeCheckpointEnabled",
    "PackedOpcodeDispatchBenchmark.localTransferCheckpointEnabled",
    "PackedOpcodeDispatchBenchmark.localTransferCheckpointCompiledOutEquivalent",
    "TypedNumericStackBenchmark.mixedI64F32F64",
)
PROFILES = {
    "jvm": {
        "forks": 1, "threads": 1, "warmupTime": "1 s", "measurementTime": "1 s",
        "warmupBatchSize": 1, "measurementBatchSize": 1,
    },
    "native": {
        "compilationMode": "Release", "configurationName": "main",
        "warmupTime": "1 sec", "measurementTime": "1 sec",
    },
}


def scores(path, target):
    raw = json.loads(path.read_text())
    # The standard normalizer also rejects empty reports and duplicate names.
    gate.normalize_report(raw, target, str(path))
    profile = PROFILES["jvm" if target == "jvm" else "native"]
    results = {}
    for row in raw:
        name = row["benchmark"]
        if (row.get("mode") != "avgt" or row.get("warmupIterations") != 3
                or row.get("measurementIterations") != 5 or row.get("params", {}) != {}
                or any(row.get(k) != v for k, v in profile.items())):
            raise ValueError(f"{path}: unexpected benchmark profile for {name}")
        if target == "jvm":
            if "-Xbatch" not in row.get("jvmArgs", []):
                raise ValueError(f"{path}: missing -Xbatch for {name}")
        else:
            advanced = row.get("advanced", {})
            if advanced.get("nativeFork") != "perBenchmark" or advanced.get("nativeGCAfterIteration") != "true":
                raise ValueError(f"{path}: unexpected Native settings for {name}")
        metric = row["primaryMetric"]
        data = metric.get("rawData")
        if (metric["scoreUnit"] != "ms/op" or not isinstance(data, list) or len(data) != 1
                or not isinstance(data[0], list) or len(data[0]) != 5
                or not all(type(v) in (float, int) and math.isfinite(v) and v > 0 for v in data[0])
                or not math.isclose(statistics.mean(data[0]), metric["score"], rel_tol=1e-10)):
            raise ValueError(f"{path}: invalid measurements for {name}")
        results[name] = metric["score"]
    return results


def mean_row(name, values):
    if len(values) != 8:
        raise ValueError(f"{name}: expected eight process means")
    return {"benchmark": name, "primaryMetric": {
        "scoreUnit": "ms/op",
        "score": statistics.mean(values),
        # Approximate 95% half-width across eight process means (t, df=7).
        "scoreError": 2.364624252 * statistics.stdev(values) / math.sqrt(len(values)),
    }}


def average(runs, version, target):
    if len(runs) != len(ORDER) or any(row.keys() != runs[0].keys() for row in runs):
        raise ValueError("all sixteen profiles must contain identical workloads")
    rows = []
    for name in sorted(runs[0]):
        values = [run[name] for key, run in zip(ORDER, runs) if key == version]
        rows.append(mean_row(name, values))
    return gate.normalize_report(rows, target, f"mean of eight {version} runs in {OUTPUT}/history/{target}/rounds")


def collect(target, workload, project, dest, *, preserve_existing=False):
    source = project / RAW
    if source.exists() and not preserve_existing:
        raise ValueError(f"refusing to reuse reports in {source}")
    previous = {p: p.stat().st_mtime_ns for p in source.rglob(f"{target}.json")}
    # Excluding the other known rows also exposes any newly added workload.
    # An include-only filter would silently drop a new row from the gate.
    exclude = ",".join(name for name in WORKLOADS if name != workload)
    print(f"{target} {workload} round {dest.parent.name}", flush=True)
    subprocess.run([
        "./gradlew", "--stacktrace", "--no-build-cache", "--daemon", "--init-script", str(INIT),
        f"-Pkwasm.history.exclude={exclude}", f":benchmarks:{target}Benchmark",
    ], cwd=project, check=True)
    reports = [
        p for p in source.rglob(f"{target}.json") if previous.get(p) != p.stat().st_mtime_ns
    ]
    if len(reports) != 1:
        raise ValueError(f"expected exactly one fresh {target}.json in {source}")
    report = dest / reports[0].relative_to(source)
    if preserve_existing:
        report.parent.mkdir(parents=True)
        shutil.copyfile(reports[0], report)
    else:
        source.rename(dest)
    values = scores(report, target)
    if len(values) != 1 or not next(iter(values)).endswith("." + workload):
        raise ValueError(f"{dest}: expected only {workload}, found {list(values)}")
    return values


def checkpoints(target):
    """Balance time drift between modes in this checkout, using the history profile."""
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    folder = OUTPUT / "checkpoints" / target / stamp
    folder.mkdir(parents=True)
    by_name = {}
    for _, enabled, disabled in gate.CHECKPOINT_PAIRS:
        for index, key in enumerate(ORDER, 1):
            workload = enabled if key == "B" else disabled
            dest = folder / "rounds" / f"{index:02d}-{key}" / workload
            values = collect(target, workload, Path("."), dest, preserve_existing=True)
            for name, value in values.items():
                by_name.setdefault(name, []).append(value)
    current = gate.normalize_report(
        [mean_row(name, values) for name, values in sorted(by_name.items())], target, str(folder / "rounds"),
    )
    result = gate.checkpoint_gate(current)
    for name, data in (("current", current), ("gate", result)):
        (folder / f"{name}.json").write_text(json.dumps(data, indent=2, allow_nan=False) + "\n")
    print(f"SUSP-5 {result['status']}: {result['geomeanOverheadPercent']:.2f}% ({folder / 'gate.json'})")
    return 0 if result["limitMet"] else 1


def main(target):
    history = OUTPUT / "history" / target
    rounds = history / "rounds"
    rounds.mkdir()
    runs = []
    for index, key in enumerate(ORDER, 1):
        (rounds / f"{index:02d}-{key}").mkdir()
        runs.append({})
    # Finish all pairs for a workload before starting the next one.
    for workload in WORKLOADS:
        for index, key in enumerate(ORDER, 1):
            dest = rounds / f"{index:02d}-{key}" / workload
            project = Path("build/history-main") if key == "A" else Path(".")
            runs[index - 1].update(collect(target, workload, project, dest))

    baseline = history / "baseline.json"
    current = OUTPUT / f"current-{target}.json"
    for path, key in ((baseline, "A"), (current, "B")):
        path.write_text(json.dumps(average(runs, key, target), indent=2, allow_nan=False) + "\n")
    return gate.main([
        "verify", "--baseline", str(baseline), "--current", str(current),
        "--external-comparisons", str(OUTPUT / f"external-comparisons-{target}.json"),
        "--output", str(OUTPUT / f"gate-{target}.json"), "--advisory-checkpoint-overhead",
    ])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=("jvm", "linuxX64", "macosArm64"))
    parser.add_argument("--checkpoints", action="store_true", help="compare modes in the current checkout")
    args = parser.parse_args()
    sys.exit(checkpoints(args.target) if args.checkpoints else main(args.target))
