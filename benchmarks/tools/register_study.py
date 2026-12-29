"""Build and measure the four register VM variants on one host. Run from the repository root."""

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import platform
import shutil
import statistics
import subprocess
import sys
import time


VARIANTS = "ABCD"
# Each variant occupies each position once and follows every other variant once.
ORDERS = ("ABDC", "BCAD", "CDBA", "DACB")
CASES = ("coremark", "fuel", "kotlin", "compile", "layout", "scroll", "suspend", "state", "mixed")
HOSTS = ("jvm", "native")
JAVA_MAIN = "io.heapy.kwasm.benchmarks.study.RegisterStudyKt"
JAVA_OPTIONS = ("-Xms64m", "-Xmx512m", "-Xbatch")
METRICS = ("coldNs", "setupNs", "processNs", "warmNs", "coldRssBytes", "rssBytes")
COUNTERS = ("plans", "code", "sites", "scratch", "ir", "fusion", "acc", "fused")
BUILD = Path("benchmarks/build")
GUEST = Path("benchmarks/guest/build/compileSync/wasmWasi/main/productionExecutable/kotlin/kwasm-benchmark-guest.wasm")
KOTLIN = Path("wasm-bindgen-api/build/compileSync/wasmWasi/test/testDevelopmentExecutable/kotlin/kwasm-bindgen-api-test.wasm")


def describe(root):
    return {
        str(path.relative_to(root)): {
            "size": path.stat().st_size,
            "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
        }
        for path in sorted(root.rglob("*")) if path.is_file() and path != root / "files.json"
    }


def write(path, data):
    path.write_text(json.dumps(data, indent=2, sort_keys=True, allow_nan=False) + "\n")


def build(root, offline, kotlin_guest=None, shared_dispatch=False, only_c=False, guests=None, vector_fusion=None):
    target = {
        ("Darwin", "arm64"): "macosArm64",
        ("Linux", "aarch64"): "linuxArm64",
        ("Linux", "x86_64"): "linuxX64",
    }[(platform.system(), platform.machine())]
    root.mkdir(parents=True)
    gradle = ["./gradlew", "--console=plain", "-Pkotlin.compiler.execution.strategy=in-process"]
    if offline:
        gradle.append("--offline")
    if vector_fusion is not None:
        gradle.append(f"-Pkwasm.vectorFusion={str(vector_fusion).lower()}")
    if guests:
        for name in ("coremark.wasm", "guest.wasm", "kotlin.wasm"):
            shutil.copyfile(guests / name, root / name)
    else:
        coremark = subprocess.check_output(["scripts/prepare-benchmark-upstreams.sh"], text=True).strip()
        tasks = [":benchmark-guest:compileProductionExecutableKotlinWasmWasi"]
        if kotlin_guest is None:
            tasks.append(":bindgen-api:compileTestDevelopmentExecutableKotlinWasmWasi")
        subprocess.run(gradle + tasks, check=True)
        shutil.copyfile(coremark, root / "coremark.wasm")
        shutil.copyfile(GUEST, root / "guest.wasm")
        shutil.copyfile(kotlin_guest or KOTLIN, root / "kotlin.wasm")
    modes = ("C",) if only_c else ("shared",) if shared_dispatch else VARIANTS
    for mode in modes:
        print(f"Building {mode}", flush=True)
        subprocess.run(gradle + [
            f"-Pkwasm.registerVariant={mode}", "-Pkwasm.validatedStackChecks=false",
            ":benchmarks:stageRegisterStudyJvm",
            ":benchmarks:linkRegisterStudyReleaseExecutable" + target[0].upper() + target[1:],
        ], check=True)
        shutil.copytree(BUILD / "register-study/jvm", root / mode / "jvm")
        executable = BUILD / "bin" / target / "registerStudyReleaseExecutable/register-study.kexe"
        shutil.copy2(executable, root / mode / "native")
    write(root / "files.json", describe(root))


def parse(text, case, count, operations=None):
    def fields(line):
        return dict(pair.split("=", 1) for pair in line.split()[1:])

    header, = [fields(line) for line in text.splitlines() if line.startswith("STUDY ")]
    samples = [fields(line) for line in text.splitlines() if line.startswith("SAMPLE ")]
    if header["name"] != case or len(samples) != count:
        raise ValueError(f"{case}: invalid workload or sample count")
    stats = {k: v if k in ("name", "hash", "snapshotHex") else int(v) for k, v in header.items()}
    if any(int(v) <= 0 for s in samples for v in (s["elapsedNs"], s["count"])):
        raise ValueError(f"{case}: expected positive sample durations and operation counts")
    if operations is not None and any(int(s["count"]) != operations for s in samples):
        raise ValueError(f"{case}: expected exactly {operations} operations in every sample")
    if count:
        stats["warmNs"] = statistics.mean(int(s["elapsedNs"]) / int(s["count"]) for s in samples)
    stats["setupNs"] = stats["decodeNs"] + stats["linkNs"] + stats["coldNs"]
    return stats


def run(root, java, host, case, mode, profile, log, reference=False, fixed=False):
    shared = (root / "shared").is_dir()
    base = root / ("shared" if shared else mode)
    if host == "native":
        command = [str(base / "native")]
    else:
        classpath = os.pathsep.join(str(base / "jvm" / part) for part in ("classes", "lib/*"))
        command = [java, *JAVA_OPTIONS, "-cp", classpath, JAVA_MAIN]
    command.extend([case, *map(str, profile)])
    if reference:
        command.append("reference")
    elif fixed:
        command.append("fixed")
    env = dict(os.environ, KWASM_COREMARK_WASM=str(root / "coremark.wasm"),
               KWASM_STUDY_GUEST=str(root / "guest.wasm"), KWASM_KOTLIN_GUEST=str(root / "kotlin.wasm"))
    if shared:
        env["KWASM_REGISTER_SELECTION"] = mode
    with log.open("x") as out:
        # Record ambient load outside the timed interval. A slow process still counts in full.
        try:
            load = os.getloadavg()[0]
        except OSError:
            load = None
        start = time.perf_counter_ns()
        with subprocess.Popen(command, env=env, stdout=out, stderr=subprocess.STDOUT) as proc:
            _, status, usage = os.wait4(proc.pid, 0)
            elapsed = time.perf_counter_ns() - start
            proc.returncode = os.waitstatus_to_exitcode(status)
            if proc.returncode:
                raise RuntimeError(f"benchmark failed, see {log}")
    stats = parse(log.read_text(), case, profile[1], operations=profile[2] if fixed else None)
    stats["processNs"] = elapsed
    stats["processCpuNs"] = round((usage.ru_utime + usage.ru_stime) * 1e9)
    stats["load1"] = load
    stats["rssBytes"] = usage.ru_maxrss * (1 if sys.platform == "darwin" else 1024)
    return stats


def verify(reference, row, mode):
    for key in ("name", "bytes", "hash", "result", "live", "allocated", "snapshot", "snapshotHex"):
        if row[key] != reference[key]:
            raise ValueError(f"{row['name']} {mode}: {key} {row[key]} differs from reference {reference[key]}")
    suspends = row["name"] in ("suspend", "state")
    if len(bytes.fromhex(row["snapshotHex"])) != row["snapshot"] or bool(row["snapshot"]) != suspends:
        raise ValueError(f"{row['name']} {mode}: invalid snapshot payload")
    if (mode in "AC" and row["acc"]) or (mode in "AB" and row["fused"]):
        raise ValueError(f"{row['name']} {mode}: unexpected instruction selection")
    if row["name"] in ("mixed", "coremark", "fuel", "suspend", "state"):
        # In mixed and state, triples can consume every forwardable edge before the accumulator pass.
        expect_acc = mode == "B" or mode == "D" and row["name"] not in ("mixed", "state")
        if expect_acc and not row["acc"] or mode in "CD" and not row["fused"]:
            raise ValueError(f"{mode}: {row['name']} did not use the requested features")


def verify_pair(reference, mode, cold, warm):
    for row in (cold, warm):
        verify(reference, row, mode)
    if "warmNs" in cold or "warmNs" not in warm or any(cold[k] != warm[k] for k in COUNTERS):
        raise ValueError(f"{cold['name']} {mode}: mismatched cold and warm runs")


def combine(reference, mode, cold, warm):
    """Keep process and cold-start metrics from a process that invoked its guest exactly once."""
    verify_pair(reference, mode, cold, warm)
    return {
        **cold, "warmNs": warm["warmNs"], "coldRssBytes": cold["rssBytes"], "rssBytes": warm["rssBytes"],
        "warmProcessNs": warm["processNs"], "warmProcessCpuNs": warm["processCpuNs"], "warmLoad1": warm["load1"],
    }


def mean_interval(samples):
    # Approximate paired 95% interval across processes, never across iterations of one JVM.
    critical = {2: 12.706205, 4: 3.182446, 6: 2.570582, 8: 2.364624, 12: 2.200985, 16: 2.131450}[len(samples)]
    mean = statistics.mean(samples)
    margin = critical * statistics.stdev(samples) / math.sqrt(len(samples))
    return mean, mean - margin, mean + margin


def interval(log_ratios):
    return [100 * math.expm1(t) for t in mean_interval(log_ratios)]


def schedule(settings):
    for i, order in enumerate(settings["orders"]):
        for case in settings["cases"]:
            for host in HOSTS[::1 if i % 2 == 0 else -1]:
                yield i, case, host, order


def calibrated_operations(summary, cases):
    """Freeze one second of C's typical work per host and guest before testing any variant."""
    counts = {}
    for host in HOSTS:
        for case in cases:
            key = f"{host}/{case}"
            if key not in summary:
                raise ValueError(f"{key}: missing calibration results")
            median = summary[key]["medians"]["C"]["warmNs"]
            if not math.isfinite(median) or median <= 0:
                raise ValueError(f"{key}: invalid calibration time")
            count = math.ceil(1e9 / median)
            if count > 2**31 - 1:
                raise ValueError(f"{key}: calibrated operations must fit in a signed 32-bit counter")
            counts[key] = count
    return counts


def profile_for(settings, host, case):
    warmups, samples, length = settings["profile"]
    if isinstance(length, dict):
        length = length[f"{host}/{case}"]
    return warmups, samples, length


def summarize(runs, settings=None):
    if settings is not None:
        # A stopped 12-round run may still contain four or eight balanced rounds.
        # Do not silently publish such a prefix, a missing host or the wrong order.
        orders = tuple(settings["orders"])
        cases = settings["cases"]
        if (len(orders) not in (4, 8, 12, 16) or orders != ORDERS * (len(orders) // 4)
                or not cases or len(set(cases)) != len(cases)):
            raise ValueError("the scheduled rounds must use complete balanced blocks and distinct workloads")
        expected = [(i, case, host, mode) for i, case, host, order in schedule(settings) for mode in order]
        if [(r["round"], r["name"], r["host"], r["mode"]) for r in runs] != expected:
            raise ValueError("the run log does not match the scheduled rounds, cases, hosts and process order")
    summary = {}
    selection = {}
    observations = {}
    for row in runs:
        result = tuple(row[k] for k in ("hash", "result", "snapshot", "snapshotHex"))
        if observations.setdefault(row["name"], result) != result:
            raise ValueError(f"{row['name']}: guest, result or snapshot differs between runs")
    for key in sorted({(r["host"], r["name"]) for r in runs}):
        group = [r for r in runs if (r["host"], r["name"]) == key]
        rounds = sorted({r["round"] for r in group})
        cells = {(r["round"], r["mode"]): r for r in group}
        if (len(rounds) not in (4, 8, 12, 16) or rounds != list(range(len(rounds))) or
                len(cells) != len(group) or set(cells) != {(i, m) for i in rounds for m in VARIANTS}):
            raise ValueError(f"{key}: incomplete or duplicate cells")
        for field in ("bytes", "plans", "ir", "fusion", "live", "allocated"):
            if len({r[field] for r in group}) != 1:
                raise ValueError(f"{key}: inconsistent {field} across variants")
        for i in rounds:
            for x, y in ("AB", "CD"):
                if any(cells[i, x][k] != cells[i, y][k] for k in ("code", "sites", "fused")):
                    raise ValueError(f"{key}: accumulator changed superinstruction selection")
        table = {}
        for mode in VARIANTS:
            rows = [cells[i, mode] for i in rounds]
            row = {}
            for field in ("bytes", "live", "allocated", *COUNTERS):
                if len({r[field] for r in rows}) != 1:
                    raise ValueError(f"{key} {mode}: unstable {field}")
                row[field] = rows[0][field]
            if selection.setdefault((key[1], mode), row.copy()) != row:
                raise ValueError(f"{key} {mode}: cache or guest sizes differ between hosts")
            for field in ("decodeNs", "linkNs", *METRICS):
                row[field] = statistics.median(r[field] for r in rows)
            table[mode] = row
        effects = {}
        for metric in METRICS:
            contrasts = {name: [] for name in ("B/A", "C/A", "D/A", "D/C", "D/B", "accumulator", "fused", "interaction")}
            for i in rounds:
                a, b, c, d = (math.log(cells[i, mode][metric]) for mode in VARIANTS)
                for name, value in zip(contrasts, (
                    b - a, c - a, d - a, d - c, d - b,
                    (b - a + d - c) / 2, (c - a + d - b) / 2, d + a - b - c,
                )):
                    contrasts[name].append(value)
            effects[metric] = {name: interval(values) for name, values in contrasts.items()}
        summary["/".join(key)] = {"rounds": len(rounds), "medians": table, "percent": effects}
    return summary


def change(group, metric, ratio):
    pct, lo, hi = group["percent"][metric][ratio]
    return f"{pct:+.1f} [{lo:+.1f}, {hi:+.1f}]"


def report(summary, metric, view="cost"):
    """Render the process medians and the paired changes, which can differ from ratios of medians."""
    if view == "selection":
        print("| Guest | Plans | IR | Fusion | Code A/B | Code C/D | Sites A/B | Sites C/D | Scratch A/B/C/D | Acc B/D | Fused C,D |")
        print("| --- |" + " ---: |" * 10)
        printed = set()
        for label, group in sorted(summary.items()):
            name = label.split("/")[1]
            if name in printed:
                continue
            printed.add(name)
            rows = group["medians"]
            a, b, c, d = (rows[m] for m in VARIANTS)
            scratch = "/".join(str(rows[m]["scratch"]) for m in VARIANTS)
            cells = (name, a["plans"], a["ir"], a["fusion"], a["code"], c["code"], a["sites"], c["sites"],
                     scratch, f"{b['acc']}/{d['acc']}", c["fused"])
            print("| " + " | ".join(map(str, cells)) + " |")
        return
    if view == "effects":
        print("| Host/guest | Accumulator % | Superinstructions % | Interaction % | D/C % | D/B % |")
        print("| --- | ---: | ---: | ---: | ---: | ---: |")
        for label, group in sorted(summary.items()):
            cells = [change(group, metric, k) for k in ("accumulator", "fused", "interaction", "D/C", "D/B")]
            print("| " + " | ".join([label, *cells]) + " |")
        return
    unit, scale = ("MiB", 2**20) if metric.endswith("Bytes") else ("ms", 1e6)
    print(f"| Host/guest | A ({unit}) | B | C | D | B/A % | C/A % | D/A % |")
    print("| --- |" + " ---: |" * 7)
    for label, group in sorted(summary.items()):
        cells = [f"{group['medians'][mode][metric] / scale:.5g}" for mode in VARIANTS]
        cells.extend(change(group, metric, ratio) for ratio in ("B/A", "C/A", "D/A"))
        print("| " + " | ".join([label, *cells]) + " |")


def measure(args):
    root = args.binaries.resolve()
    files = json.loads((root / "files.json").read_text())
    if describe(root) != files:
        raise ValueError("the staged runtimes or guest binaries have changed")
    fixed = args.operations is not None or args.operations_from is not None
    length = args.operations if args.operations is not None else args.ms
    if min(args.warmups, args.samples, length) < 1:
        raise ValueError("warmups, samples and interval length must be positive")
    if args.operations is not None and length > 2**31 - 1:
        raise ValueError("operations must fit in a signed 32-bit counter")
    if len(set(args.cases)) != len(args.cases):
        raise ValueError("each workload can appear only once")
    java = shutil.which(args.java)
    if java is None:
        raise ValueError(f"Java executable not found: {args.java}")
    version = subprocess.check_output([java, "-version"], stderr=subprocess.STDOUT, text=True)
    calibration = {}
    if args.operations_from is not None:
        rows, summary = load_results(args.operations_from, check_logs=True)
        length = calibrated_operations(summary, args.cases)
        calibration = {row["name"]: row for row in rows}
    output = args.output
    output.mkdir(parents=True)
    orders = ORDERS * args.blocks
    settings = {
        "platform": platform.platform(), "java": version, "javaOptions": JAVA_OPTIONS,
        "sharedDispatch": (root / "shared").is_dir(),
        "profile": (args.warmups, args.samples, length), "profileUnit": "operations" if fixed else "ms",
        "orders": orders, "cases": args.cases,
        "files": {name: info for name, info in files.items() if "/jvm/" not in name or "/core-jvm-" in name},
    }
    if calibration:
        settings["calibrationRunsSha256"] = hashlib.sha256((args.operations_from / "runs.jsonl").read_bytes()).hexdigest()
    write(output / "settings.json", settings)
    references = {}
    for case in args.cases:
        for host in HOSTS:
            log = output / f"reference-{host}-{case}.log"
            row = run(root, java, host, case, "A", (0, 0, 1), log, reference=True)
            if row["plans"]:
                raise ValueError(f"{case}: reference unexpectedly ran register code")
            verify(references.setdefault(case, row), row, "A")
            if calibration:
                verify(calibration[case], row, "A")
        print(f"Reference matched on both hosts for {case}", flush=True)
    results = []
    with (output / "runs.jsonl").open("x") as stream:
        for i, name, host, order in schedule(settings):
            times = {}
            profile = profile_for(settings, host, name)
            for mode in order:
                prefix = f"{i:02d}-{host}-{name}-{mode}"
                cold = run(root, java, host, name, mode, (0, 0, 1), output / f"{prefix}-cold.log")
                warm = run(root, java, host, name, mode, profile, output / f"{prefix}-warm.log", fixed=fixed)
                row = combine(references[name], mode, cold, warm)
                row.update(host=host, mode=mode, round=i)
                results.append(row)
                print(json.dumps(row), file=stream, flush=True)
                times[mode] = round(row["warmNs"] / 1e6, 6)
            print(f"{i + 1}/{len(orders)} {host} {name} ms/op {times}", flush=True)
    if describe(root) != files:
        raise ValueError("the staged runtimes or guest binaries changed during measurement")
    write(output / "summary.json", summarize(results, settings))


def read_references(folder, cases):
    references = {}
    for case in cases:
        for host in HOSTS:
            ref = parse((folder / f"reference-{host}-{case}.log").read_text(), case, 0)
            if ref["plans"]:
                raise ValueError(f"{case}: reference unexpectedly ran register code")
            verify(references.setdefault(case, ref), ref, "A")
    return references


def verify_trial_logs(folder, row, reference, mode, label, count, operations):
    case = row["name"]
    prefix = f"{row['round']:02d}-{row['host']}-{case}-{label}"
    cold = parse((folder / f"{prefix}-cold.log").read_text(), case, 0)
    warm = parse((folder / f"{prefix}-warm.log").read_text(), case, count, operations)
    verify_pair(reference, mode, cold, warm)
    if any(row[k] != v for k, v in cold.items()) or row["warmNs"] != warm["warmNs"]:
        raise ValueError(f"{prefix}: recorded metrics differ from process logs")


def verify_logs(folder, rows, settings):
    """Recompute the guest metrics from independent reference, cold and warm process logs."""
    references = read_references(folder, settings["cases"])
    for row in rows:
        case, mode = row["name"], row["mode"]
        _, count, length = profile_for(settings, row["host"], case)
        operations = length if settings["profileUnit"] == "operations" else None
        verify_trial_logs(folder, row, references[case], mode, mode, count, operations)


def load_results(folder, check_logs=False):
    rows = [json.loads(line) for line in (folder / "runs.jsonl").read_text().splitlines()]
    settings = json.loads((folder / "settings.json").read_text())
    summary = summarize(rows, settings)
    if check_logs:
        verify_logs(folder, rows, settings)
    return rows, summary


def report_variation(rows, summary, metric):
    """Describe drift relative to the median of each host/guest/variant over all rounds."""
    warmed = metric in ("warmNs", "rssBytes")
    load_key = "warmLoad1" if warmed else "load1"
    cpu, wall = ("warmProcessCpuNs", "warmProcessNs") if warmed else ("processCpuNs", "processNs")
    blocks = {}
    for row in rows:
        host = row["host"]
        median = summary[host + "/" + row["name"]]["medians"][row["mode"]][metric]
        ratios, loads, utilization = blocks.setdefault((row["round"] // 4 + 1, host), ([], [], []))
        ratios.append(row[metric] / median)
        if row.get(load_key) is not None:
            loads.append(row[load_key])
        if cpu in row and wall in row:
            utilization.append(row[cpu] / row[wall])

    def middle(values):
        return f"{statistics.median(values):.2f}" if values else "—"

    print("| Block | Host | Processes | >110% of median | Min % | Max % | Load | CPU/wall |")
    print("| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |")
    for (block, host), (ratios, loads, utilization) in sorted(blocks.items()):
        print(f"| {block} | {host} | {len(ratios)} | {sum(r > 1.1 for r in ratios)} | "
              f"{min(ratios) * 100:.1f} | {max(ratios) * 100:.1f} | {middle(loads)} | {middle(utilization)} |")


def check_selection(rows, other):
    """Compare two complete series with possibly different timing profiles and round counts."""
    fields = ("bytes", "hash", "result", "live", "allocated", "snapshot", "snapshotHex", *COUNTERS)

    def selections(series):
        return {(r["host"], r["name"], r["mode"], key, r[key]) for r in series for key in fields}

    difference = selections(rows) ^ selections(other)
    if difference:
        host, case, mode, field, _ = min(difference)
        raise ValueError(f"{host}/{case} {mode}: {field} differs between studies")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    stage = commands.add_parser("build")
    stage.add_argument("binaries", type=Path)
    stage.add_argument("--offline", action="store_true")
    selection = stage.add_mutually_exclusive_group()
    stage.add_argument("--vector-fusion", action=argparse.BooleanOptionalAction, default=None)
    selection.add_argument("--only-c", action="store_true", help="Build just C for a paired comparison")
    selection.add_argument("--shared-dispatch", action="store_true",
                       help="Use one D dispatcher per host and switch only the register instruction schedule")
    inputs = stage.add_mutually_exclusive_group()
    inputs.add_argument("--guests", type=Path, help="Reuse all three precompiled guests from another staging directory")
    inputs.add_argument("--kotlin-guest", type=Path, help="Reuse a previously linked bindgen test guest")
    timed = commands.add_parser("measure")
    timed.add_argument("binaries", type=Path)
    timed.add_argument("output", type=Path)
    timed.add_argument("--java", default="java")
    timed.add_argument("--blocks", type=int, choices=range(1, 5), default=3)
    timed.add_argument("--warmups", type=int, default=5)
    timed.add_argument("--samples", type=int, default=5)
    interval = timed.add_mutually_exclusive_group()
    interval.add_argument("--ms", type=int, default=1000, help="Minimum milliseconds per interval (default 1000)")
    interval.add_argument("--operations", type=int, help="Fix invocations per interval to compare memory at equal work")
    interval.add_argument("--operations-from", type=Path, metavar="RESULTS",
                          help="Fix calls per host and guest using one second at the recorded C median")
    timed.add_argument("--cases", nargs="+", choices=CASES + ("audio", "audio-simd"), default=CASES)
    table = commands.add_parser("report")
    table.add_argument("output", type=Path)
    table.add_argument("--match-selection", type=Path, metavar="RESULTS",
                       help="Check all guest results, snapshot bytes and static counters against a second series")
    table.add_argument("--verify-logs", action="store_true", help="Recompute guest metrics from individual process logs")
    table.add_argument("--metric", choices=METRICS, default="warmNs")
    table.add_argument("--view", choices=("cost", "effects", "selection", "variation"), default="cost")
    args = parser.parse_args()
    if args.action == "build":
        build(args.binaries, args.offline, args.kotlin_guest, args.shared_dispatch, args.only_c, args.guests, args.vector_fusion)
    elif args.action == "measure":
        measure(args)
    else:
        rows, summary = load_results(args.output, args.verify_logs)
        if args.match_selection:
            other, _ = load_results(args.match_selection, args.verify_logs)
            check_selection(rows, other)
        if args.view == "variation":
            report_variation(rows, summary, args.metric)
        else:
            report(summary, args.metric, args.view)


if __name__ == "__main__":
    main()
