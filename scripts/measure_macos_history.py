"""Compare prebuilt Kotlin/Native macOS profiles in a fixed, balanced order."""

import json
import math
from pathlib import Path
import statistics
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "benchmarks/tools"))
import performance_gate as gate


ORDER = "ABBABAABBAABABBA"
OUTPUT = Path("benchmarks/build/performance")
HISTORY = OUTPUT / "history/macosArm64"
RAW = Path("benchmarks/build/reports/benchmarks/main")
WORKLOADS = gate.REQUIRED_SUFFIXES + (
    "ExternalCoreMarkBenchmark.coreMarkWasm",
    "PackedOpcodeDispatchBenchmark.firstInvokeCheckpointEnabled",
    "PackedOpcodeDispatchBenchmark.localTransferCheckpointEnabled",
    "PackedOpcodeDispatchBenchmark.localTransferCheckpointCompiledOutEquivalent",
    "TypedNumericStackBenchmark.mixedI64F32F64",
)
PROFILE = {
    "mode": "avgt", "compilationMode": "Release", "configurationName": "main",
    "warmupIterations": 3, "warmupTime": "1 sec",
    "measurementIterations": 5, "measurementTime": "1 sec", "params": {},
}


def scores(path):
    raw = json.loads(path.read_text())
    # The standard normalizer also rejects empty reports and duplicate names.
    gate.normalize_report(raw, "macosArm64", str(path))
    results = {}
    for row in raw:
        name = row["benchmark"]
        advanced = row.get("advanced", {})
        if (any(row.get(key) != value for key, value in PROFILE.items())
                or advanced.get("nativeFork") != "perBenchmark"
                or advanced.get("nativeGCAfterIteration") != "true"):
            raise ValueError(f"{path}: unexpected benchmark profile for {name}")
        metric = row["primaryMetric"]
        data = metric.get("rawData")
        if (metric["scoreUnit"] != "ms/op" or not isinstance(data, list) or len(data) != 1
                or not isinstance(data[0], list) or len(data[0]) != PROFILE["measurementIterations"]
                or not all(type(v) in (float, int) and math.isfinite(v) and v > 0 for v in data[0])
                or not math.isclose(statistics.mean(data[0]), metric["score"], rel_tol=1e-10)):
            raise ValueError(f"{path}: invalid measurements for {name}")
        results[name] = metric["score"]
    for suffix in WORKLOADS:
        if sum(name.endswith("." + suffix) for name in results) != 1:
            raise ValueError(f"{path}: missing or ambiguous workload {suffix}")
    return results


def average(runs, version):
    if len(runs) != len(ORDER) or any(row.keys() != runs[0].keys() for row in runs):
        raise ValueError("all sixteen profiles must contain identical workloads")
    rows = []
    for name in sorted(runs[0]):
        values = [run[name] for key, run in zip(ORDER, runs) if key == version]
        rows.append({"benchmark": name, "primaryMetric": {
            "scoreUnit": "ms/op",
            "score": statistics.mean(values),
            # Approximate 95% half-width across eight process means (t, df=7).
            "scoreError": 2.364624252 * statistics.stdev(values) / math.sqrt(len(values)),
        }})
    return gate.normalize_report(rows, "macosArm64", f"mean of eight {version} runs in {HISTORY}/rounds")


def main():
    projects = {"A": Path("build/history-main"), "B": Path(".")}
    rounds = HISTORY / "rounds"
    rounds.mkdir()
    runs = []
    for index, key in enumerate(ORDER, 1):
        project = projects[key]
        source = project / RAW
        if source.exists():
            raise ValueError(f"refusing to reuse reports in {source}")
        dest = rounds / f"{index:02d}-{key}"
        print(f"macOS history round {dest.name}", flush=True)
        subprocess.run(["./gradlew", "--stacktrace", "--no-build-cache", "--no-daemon",
                        ":benchmarks:macosArm64Benchmark"], cwd=project, check=True)
        source.rename(dest)
        reports = list(dest.rglob("macosArm64.json"))
        if len(reports) != 1:
            raise ValueError(f"expected exactly one macosArm64.json in {dest}")
        runs.append(scores(reports[0]))

    baseline = HISTORY / "baseline.json"
    current = OUTPUT / "current-macosArm64.json"
    for path, key in ((baseline, "A"), (current, "B")):
        path.write_text(json.dumps(average(runs, key), indent=2, allow_nan=False) + "\n")
    return gate.main([
        "verify", "--baseline", str(baseline), "--current", str(current),
        "--external-comparisons", str(OUTPUT / "external-comparisons-macosArm64.json"),
        "--output", str(OUTPUT / "gate-macosArm64.json"), "--advisory-checkpoint-overhead",
    ])


if __name__ == "__main__":
    sys.exit(main())
