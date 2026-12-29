"""Join separate source, transition and guest sampling processes for identical guest inputs."""

import argparse
import csv
import hashlib
import os
from pathlib import Path
import platform
import subprocess
import sys
import time
from collections import defaultdict

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "module-study"))
from measure import GUESTS, environment as guest_environment, JAVA_OPTIONS

MAIN = "io.heapy.kwasm.optimizing.MainKt"
CASES = ("kotlin", "kotlin-echo", "compile", "scroll", "coremark")
TAGS = {"MODULE", "RESULT", "PROFILE", "REGION", "EXIT", "CALL", "REFUSAL", "CPU", "SAMPLES", "MANAGED", "INSTALL", "PROCEDURE", "PLACE", "GUARD", "CACHE"}


def environment(inputs):
    return dict(guest_environment(inputs), KWASM_PLUGIN_MODULE=str(inputs / "plugin.wasm"),
                KWASM_PLUGIN_GRAPH=str(inputs / "graph.bin"), KWASM_PLUGIN_LABELS=str(inputs / "labels.bin"))


def command(args, host):
    if host == "native":
        target = {("Darwin", "arm64"): "macosArm64", ("Linux", "aarch64"): "linuxArm64",
                  ("Linux", "x86_64"): "linuxX64"}[platform.system(), platform.machine()]
        return [str(args.build / "bin" / target / "releaseExecutable" / "optimizing-study.kexe")]
    stage = args.build / "stage"
    return [args.java, *JAVA_OPTIONS, "-cp", os.pathsep.join(str(stage / p) for p in ("classes", "lib/*")), MAIN]


def read(path):
    rows = defaultdict(list)
    for line in path.read_text().splitlines():
        key, *fields = line.split("\t")
        if key in TAGS:
            rows[key].append(fields)
    return rows


def check_run(data, case, digest, mode):
    if data["MODULE"] != [[case, digest, mode]]:
        raise ValueError(f"{case}/{mode}: unexpected guest or mode {data['MODULE']}")
    if mode == "sample":
        (total, overflow, n, result), = data["SAMPLES"]
        if int(n) < 1 or int(overflow) or not int(total) or sum(int(r[1]) for r in data["CPU"]) != int(total):
            raise ValueError(f"{case}: invalid sampling profile {data['SAMPLES']}")
        return result
    (spent, assigned, result), = data["RESULT"]
    (sha, overflow, dropped), = data["PROFILE"]
    if sha != digest or int(overflow) or int(dropped) or int(assigned) != sum(int(r[4]) for r in data["REGION"]):
        raise ValueError(f"{case}/{mode}: incomplete profile {data['PROFILE']}")
    if int(assigned) > int(spent) or mode == "source" and spent != assigned:
        raise ValueError(f"{case}/{mode}: overlapping work {assigned}/{spent}")
    return result


def launch(args, host, case, digest, mode):
    path = args.output / host / case / (mode + ".tsv")
    path.parent.mkdir(parents=True, exist_ok=True)
    if not args.report:
        cmd = command(args, host) + [mode, case, str(args.ms if mode == "sample" else args.warmups)]
        with path.open("x") as stream:
            subprocess.run(cmd, check=True, stdout=stream, env=environment(args.inputs))
    data = read(path)
    return data, check_run(data, case, digest, mode)


def join(source, tier, sample, top):
    if source["RESULT"][0][0] != tier["RESULT"][0][0]:
        raise ValueError("stepped and fast fuel differ")
    total = int(sample["SAMPLES"][0][0])
    paid = int(source["RESULT"][0][0])
    refusal = {key: row for key, *row in source["REFUSAL"]}
    regions = {key: row for key, *row in source["REGION"]}
    runs = defaultdict(lambda: [0] * 6)
    for key, _, *details in tier["REGION"]:
        runs[key] = [n + int(extra) for n, extra in zip(runs[key], details[:6])]
    sampled = {key: (int(own), int(inclusive), name) for key, own, inclusive, name in sample["CPU"]}
    ids = set(regions) | set(sampled)
    by_cpu = sorted(ids, key=lambda k: (-sampled.get(k, (0, 0))[0], k))
    by_paid = sorted(regions, key=lambda k: (-int(regions[k][3]), k))
    selected = set(by_cpu[:top] + by_paid[:top])
    for key in by_cpu:
        own, inclusive, name = sampled.get(key, (0, 0, "-"))
        _, entries, completed, work, *_, original = regions.get(key, ["-", 0, 0, 0, name])
        if key not in selected and "regionMatchesImpl" not in original:
            continue
        entered, finished, optimized, missing, refused, exits = runs[key]
        yield [key, original, entries, completed, work, round(int(work) * 100 / paid, 4), total, own, inclusive,
               round(own * 100 / total, 3), round(inclusive * 100 / total, 3), missing, refused, entered,
               finished, optimized, exits, *refusal.get(key, ["-"] * 6)]


def targets(data, top):
    counts = defaultdict(int)
    variants = defaultdict(set)
    for site, pc, op, function, same, count, overflow, name in data["CALL"]:
        if int(overflow):
            raise ValueError(f"target overflow at {site}:{pc}")
        counts[site, pc, op] += int(count)
        variants[site, pc, op].add((function, same))
    order = sorted(counts, key=lambda k: -counts[k])
    selected = set(order[:top]) | set([k for k in order if int(k[2]) in (20, 21)][:top])
    for site, pc, op, function, same, count, _, name in data["CALL"]:
        if (site, pc, op) in selected:
            yield [site, pc, op, function, name, same, count, counts[site, pc, op], len(variants[site, pc, op])]


def table(path, columns, rows):
    with path.open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow(["host", "case", "sha256", *columns.split()])
        writer.writerows(rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--build", type=Path, default=HERE / "build")
    parser.add_argument("--java", default="java")
    parser.add_argument("--ms", type=int, default=8000)
    parser.add_argument("--warmups", type=int, default=1)
    parser.add_argument("--top", type=int, default=20)
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--cases", nargs="+", choices=(*CASES, "plugin"), default=CASES)
    parser.add_argument("--report", action="store_true")
    args = parser.parse_args()
    regions, calls, summaries = [], [], []
    seen = {}
    for case in args.cases:
        guest = "kotlin" if case == "kotlin-echo" else GUESTS.get(case, case)
        digest = hashlib.sha256((args.inputs / (guest + ".wasm")).read_bytes()).hexdigest()
        for host in args.hosts:
            key = [host, case, digest]
            t = time.monotonic()
            (source, a), (tier, b), (sample, c) = (launch(args, host, case, digest, mode)
                                                  for mode in ("source", "tier", "sample"))
            signature = source["RESULT"], source["REGION"], source["CALL"], source["REFUSAL"]
            if a != b or b != c or seen.setdefault(case, signature) != signature:
                raise ValueError(f"{case}: result or source work changed")
            regions.extend(key + r for r in join(source, tier, sample, args.top))
            calls.extend(key + r for r in targets(source, args.top))
            total, _, n, _ = sample["SAMPLES"][0]
            op = source["RESULT"][0][0]
            costs = defaultdict(int)
            for _, kind, _, _, work, *_ in tier["REGION"]:
                costs[kind] += int(work)
            body = costs["Register"]
            dynamic = [r for r in source["CALL"] if int(r[2]) in (20, 21)]
            count = sum(int(r[5]) for r in dynamic)
            modes = defaultdict(set)
            for s, pc, _, target, same, *_ in dynamic:
                modes[s, pc].add((target, same))
            mono = sum(int(r[5]) for r in dynamic if len(modes[r[0], r[1]]) == 1)
            summaries.append(key + [a, op, body, costs["Inline"], costs["Compiled"], count, mono, total, n])
            print(host, case, op, body, count, mono, total, n, round(time.monotonic() - t, 1), flush=True)
    table(args.output / "profiles.csv", "region name entries completed paid paidPct samples self inclusive "
          "selfPct inclusivePct noPlan refused entered finished optimized exits stage reason path pc opcode op", regions)
    table(args.output / "targets.csv", "region pc opcode target name sameInstance count total variants", calls)
    table(args.output / "work.csv", "result paid registerPaid inlinePaid compiledPaid callRef oneTarget samples exports", summaries)


if __name__ == "__main__":
    main()
