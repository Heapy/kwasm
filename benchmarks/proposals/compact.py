"""Compare ordinary and grouped encodings of the exact same import bindings."""

import argparse
import csv
import hashlib
from itertools import groupby
import json
import os
from pathlib import Path
import platform
import shutil
import statistics
import subprocess
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "vector-study"))
sys.path.insert(0, str(HERE.parent / "optimizing"))
from baseline import OMIT, fingerprint
from study import execute, order, paired
from register_study import JAVA_OPTIONS

MAGIC = b"\x00asm\x01\0\0\0"
MAIN = "io.heapy.kwasm.benchmarks.proposals.DecodeKt"
CASES = ("bindings", "kotlin", "guest", "cli")
ARMS = ("original", "off", "enabled", "module", "type")


def uint(n):
    if not 0 <= n < 1 << 32:
        raise ValueError(n)
    return bytes([n]) if n < 128 else bytes([n & 127 | 128]) + uint(n >> 7)


def seq(data):
    return uint(len(data)) + data


def vector(records):
    items = list(records)
    return uint(len(items)) + b"".join(items)


class Reader:
    def __init__(self, data):
        self.data = data
        self.pos = 0

    def take(self, n):
        if self.pos + n > len(self.data):
            raise ValueError("unexpected end")
        self.pos += n
        return self.data[self.pos - n:self.pos]

    def read(self):
        value = 0
        for shift in range(0, 35, 7):
            b = self.take(1)[0]
            value |= (b & 127) << shift
            if b < 128 and value < 1 << 32:
                return value
        raise ValueError("bad u32")

    def blob(self):
        return self.take(self.read())

    def bindings(self):
        for _ in range(self.read()):
            module, name = self.blob(), self.blob()
            if self.take(1) != b"\0":
                raise ValueError("only ordinary function imports in these fixtures")
            yield module, name, self.read()
        if self.pos != len(self.data):
            raise ValueError("trailing bytes in imports")


def dense():
    # Bindings in batches of 32 with alternating signatures. The two
    # address spaces used in the test are functions and types.
    types = vector([b"\x60\x01\x7f\x01\x7f", b"\x60\x02\x7f\x7f\0"])
    functions = vector(seq(b"kwasm:desktop/widgets@1") + seq(f"op-{i:04d}".encode()) +
                       b"\0" + uint(i // 32 % 2) for i in range(8192))
    return MAGIC + b"\x01" + seq(types) + b"\x02" + seq(functions)


def regroup(data, form):
    r = Reader(data)
    if r.take(8) != MAGIC:
        raise ValueError("wrong header")
    while r.pos < len(data):
        section = r.take(1)
        start = r.pos
        payload = r.blob()
        if section == b"\x02":
            break
    else:
        raise ValueError("missing import section")
    items = list(Reader(payload).bindings())
    if form == "ordinary":
        return data, len(items)
    if form == "module":
        encoded = vector(seq(module) + b"\0\x7f" +
                         vector(seq(name) + b"\0" + uint(t) for _, name, t in group)
                         for module, group in groupby(items, key=lambda x: x[0]))
    elif form == "type":
        encoded = vector(seq(module) + b"\0\x7e\0" + uint(t) + vector(seq(name) for _, name, _ in group)
                         for (module, t), group in groupby(items, key=lambda x: (x[0], x[2])))
    else:
        raise ValueError(form)
    return data[:start] + seq(encoded) + data[r.pos:], len(items)


def make_inputs(args):
    folder = args.work / "inputs"
    folder.mkdir(parents=True, exist_ok=True)
    records = {}
    for case in args.cases:
        data = dense() if case == "bindings" else (args.inputs / (case + ".wasm")).read_bytes()
        for form in ("ordinary", "module", "type"):
            encoded, count = regroup(data, form)
            filename = f"{case}-{form}.wasm"
            p = folder / filename
            p.write_bytes(encoded)
            subprocess.run([args.tools, "validate", "--features", "compact-imports", p], check=True)
            print(filename, len(encoded), count)
            records[filename] = dict(sha256=hashlib.sha256(encoded).hexdigest(), size=len(encoded), imports=count)
    (folder / "manifest.json").write_text(json.dumps(records, indent=2) + "\n")


def build(args):
    target = {("Darwin", "arm64"): "macosArm64", ("Linux", "aarch64"): "linuxArm64",
              ("Linux", "x86_64"): "linuxX64"}[platform.system(), platform.machine()]
    suffix = target[0].upper() + target[1:]
    for label, src in (("original", args.original), ("current", HERE.parents[1])):
        out = args.work / label
        root = out / "source"
        if out.exists() or not (src / "gradlew").is_file() or args.work.resolve().is_relative_to(src.resolve()) and (
                "build" not in args.work.resolve().relative_to(src.resolve()).parts):
            raise ValueError(f"specify fresh work outside {src} or under its build/")
        shutil.copytree(src, root, ignore=OMIT)
        code = root / "benchmarks/proposals/src/Decode.kt"
        code.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(HERE.parent / "build.gradle.kts", root / "benchmarks/build.gradle.kts")
        driver = (HERE / "src/Decode.kt").read_text()
        if label == "original":
            driver = driver.replace("ModuleFeatures(compactImports = enabled)", "ModuleFeatures()")
        code.write_text(driver)
        sampler = Path("benchmarks/src/nativeMain/kotlin/io/heapy/kwasm/benchmarks/study/Allocations.native.kt")
        shutil.copy2(HERE.parents[1] / sampler, root / sampler)
        cmd = ["./gradlew", "-Pkotlin.compiler.execution.strategy=in-process", "--max-workers=3", "--no-watch-fs",
               "-Pkwasm.registerVariant=C", "-Pkwasm.validatedStackChecks=false", "-Pkwasm.proposalStudy=true",
               ":benchmarks:stageRegisterStudyJvm", f":benchmarks:linkProposalStudyReleaseExecutable{suffix}"]
        subprocess.run(cmd, check=True, cwd=root)
        b = root / "benchmarks/build"
        shutil.copytree(b / "register-study/jvm", out / "jvm")
        shutil.copy2(b / "bin" / target / "proposalStudyReleaseExecutable/proposal-study.kexe", out / "native")
        records = dict(command=cmd, target=target, driver=fingerprint(root, [code, root / sampler]),
                       runtime=fingerprint(root, (root / "wasm-core/src").rglob("*.kt")),
                       binary=fingerprint(out, [out / "native", *(p for p in (out / "jvm").rglob("*") if p.is_file())]))
        (out / "build.json").write_text(json.dumps(records, indent=2) + "\n")

def parse(text, record, enabled, mode, warmups, samples):
    header, = [dict(pair.split("=") for pair in line.split()) for line in text.splitlines()
               if line.startswith("mode=")]
    warm = [int(x) for x in header["warm"].split(",")]
    values = [int(x) for x in header["values"].split(",")]
    if (header["mode"] != mode or header["enabled"] != str(enabled).lower()
            or int(header["size"]) != record["size"] or int(header["imports"]) != record["imports"]
            or len(warm) != warmups or min(warm) <= 0 or int(header["first"]) <= 0 or len(values) != samples):
        raise ValueError(f"mismatched input or probe {header}")
    if mode == "alloc":
        valid = [n for n in values if n > 0]
        if len(valid) < (samples + 1) // 2 or any(n <= 0 and n != -1 for n in values):
            raise ValueError(f"not enough allocation samples {values}")
        return dict(check=int(header["check"]), lost=samples - len(valid), allocation=statistics.median(valid))
    if min(values) <= 0:
        raise ValueError(values)
    return dict(check=int(header["check"]), firstNs=int(header["first"]),
                warmupNs=sum(warm), warmNs=statistics.mean(values))


def launch(args, base, host, arm, case, records, mode, r):
    enabled = arm not in ("original", "off")
    form = arm if arm in ("module", "type") else "ordinary"
    path = args.work / "inputs" / f"{case}-{form}.wasm"
    record = records[path.name]
    directory = args.native_alloc_build if host == "native" and mode == "alloc" and args.native_alloc_build else args.work
    program = directory / ("original" if arm == "original" else "current")
    build = json.loads((program / "build.json").read_text())
    if directory != args.work:
        timed = json.loads((args.work / program.name / "build.json").read_text())
        if any(build[key] != timed[key] for key in ("runtime", "target")):
            raise ValueError(f"{program} allocation probe does not match the timed runtime")
    classpath = os.pathsep.join(str(program / "jvm" / p) for p in ("classes", "lib/*"))
    cmd = [args.java, *JAVA_OPTIONS, "-cp", classpath, MAIN] if host == "jvm" else [str(program / "native")]
    warmups = (16 if case == "bindings" else 8) if host == "jvm" else 3
    samples = 7
    full = [*cmd, str(path), str(enabled).lower(), str(warmups), str(samples), mode]
    meta = dict(command=full, build=build, input=record)
    if record["sha256"] != hashlib.sha256(path.read_bytes()).hexdigest():
        raise ValueError(f"{path} changed")
    log = base / f"{mode}-{r}-{arm}.log"
    saved = log.with_suffix(".json")
    if saved.is_file():
        metrics = json.loads(saved.read_text())
        if metrics.pop("meta") != meta:
            raise ValueError(f"changed run {saved}")
        text = log.read_text()
    else:
        text, metrics = execute(full, log)
        saved.write_text(json.dumps(dict(metrics, meta=meta)) + "\n")
    row = parse(text, record, enabled, mode, warmups, samples)
    return dict(row, size=record["size"], **metrics)


def run(args):
    records = json.loads((args.work / "inputs/manifest.json").read_text())
    output = args.work / args.series
    output.mkdir(exist_ok=True)
    data = []
    for case in args.cases:
        expected = None
        for host in args.hosts:
            base = output / host / case
            base.mkdir(parents=True, exist_ok=True)
            print(host, case, flush=True)
            for mode in ("time", "alloc") if case == "bindings" else ("time",):
                trials = {key: [] for key in ARMS}
                rounds = args.rounds if mode == "time" else 2
                for r in range(rounds):
                    for key in order(ARMS, r):
                        row = launch(args, base, host, key, case, records, mode, r)
                        if expected is not None and row["check"] != expected:
                            raise ValueError(f"{case} bindings changed")
                        expected = row["check"]
                        trials[key].append(row)
                unit = "threadBytes" if host == "jvm" else "objects"
                metrics = ("allocation",) if mode == "alloc" else (
                    "size", "firstNs", "warmupNs", "warmNs", "process", "processCpuNs", "rss", "instructions")
                for key, series in trials.items():
                    for metric in metrics:
                        ref = "original" if key in ("original", "off") else "off"
                        delta = paired(series, trials[ref], metric)
                        if delta is None:
                            continue
                        value = statistics.median(row[metric] for row in series)
                        data.append([case, host, key, ref, unit if mode == "alloc" else metric, rounds,
                                     sum(r.get("lost", 0) for r in series),
                                     round(value, 2), *(round(x, 3) for x in delta)])
    with (output / "decode.csv").open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow("case host policy reference metric pairs lost median pct low high".split())
        writer.writerows(data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("inputs", "build", "run"))
    parser.add_argument("work", type=Path)
    parser.add_argument("--original", type=Path)
    parser.add_argument("--native-alloc-build", type=Path, help="Separate diagnostic build of the same runtime")
    parser.add_argument("--inputs", type=Path)
    parser.add_argument("--tools", default="wasm-tools")
    parser.add_argument("--java", default="java")
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--cases", nargs="+", choices=CASES, default=CASES)
    parser.add_argument("--series", default="paired")
    parser.add_argument("--rounds", type=int, choices=(2, 4, 8, 12, 16), default=4)
    args = parser.parse_args()
    if args.action == "inputs" and not args.inputs or args.action == "build" and not args.original:
        parser.error("supply --inputs for inputs and --original for build")
    {"inputs": make_inputs, "build": build, "run": run}[args.action](args)


if __name__ == "__main__":
    main()
