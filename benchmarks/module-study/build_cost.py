"""Measure clean host builds and guest-only edits with prebuilt runtime dependencies."""

import argparse
import hashlib
import json
from pathlib import Path
import platform
import re
import shutil
import statistics
import sys
import time
import subprocess

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "vector-study"))
from study import order, paired
from register_study import write

GUESTS = ("scalar", "audio", "audio-simd", "mixer", "state", "suspend", "coremark", "guest", "kotlin", "cli", "fib")
DYNAMIC = {"vm", "jit", "jit-closed", "clang", "patch"}
NATIVE = {"c", "llvm", "clang", "patch"}
TARGET = {
    ("Darwin", "arm64"): "MacosArm64", ("Linux", "aarch64"): "LinuxArm64", ("Linux", "x86_64"): "LinuxX64",
}


def size(root):
    return sum(f.stat().st_size for f in root.rglob("*") if f.is_file())


def generation(log, guest, policy, digest):
    rows = re.findall(
        r"^GENERATED guest=(\S+) policy=(\S+) ns=(\d+) (?:regions|functions)=(\d+)/(\d+) bytes=(\d+) sha256=(\w+)",
        log, re.M,
    )
    if not rows and policy in DYNAMIC:
        return dict(generationNs=0, regions=0, emittedBytes=0)
    if len(rows) != 1 or rows[0][:2] != (guest, policy) or rows[0][-1] != digest or policy in DYNAMIC:
        raise ValueError(f"{guest}/{policy}: unexpected generator output {rows}")
    _, _, elapsed, regions, _, emitted, _ = rows[0]
    return dict(generationNs=int(elapsed), regions=int(regions), emittedBytes=int(emitted))


def text_spans(symbols):
    """Approximate linked guest text by spans to the next text symbol, including alignment."""
    starts = set()
    guest = set()
    for line in symbols.splitlines():
        fields = line.split(maxsplit=2)
        if len(fields) != 3 or fields[1] not in ("T", "t"):
            continue
        start = int(fields[0], 16)
        starts.add(start)
        name = fields[2].removeprefix("_")
        if re.match(r"kwasm_(c|llvm)_[0-9a-f]{64}_\d+_\d+$", name) or re.match(
            r"kfun:io\.heapy\.kwasm\.study\.run\d+_\d+(Region\$\$FUNCTION_REFERENCE_FOR\$.*\.run)?#internal", name
        ):
            guest.add(start)
    ordered = sorted(starts)
    if not guest or ordered[-1] in guest:
        return None
    return sum(b - a for a, b in zip(ordered, ordered[1:]) if a in guest)


def guest_code_size(host, binary, policy):
    if host == "jvm":
        root = binary / "classes/io/heapy/kwasm"
        pattern = "compiler/Wasm_*.class" if policy == "class" else "study/_Guest*Kt*.class"
        return sum(f.stat().st_size for f in root.glob(pattern)) or None
    if not shutil.which("nm"):
        return None
    symbols = subprocess.run(["nm", "-n", binary], text=True, capture_output=True)
    return text_spans(symbols.stdout) if symbols.returncode == 0 else None


def build(args, folder, host, guest, policy, source, clean):
    task = "stageJvm" if host == "jvm" else "linkReleaseExecutable" + args.target
    cmd = ["./gradlew", "--no-build-cache", "--no-watch-fs", "--max-workers=3",
           "-Pkotlin.compiler.execution.strategy=in-process", "-Pkwasm.moduleStudy=true",
           "-Pkwasm.validatedStackChecks=false", "-Pkwasm.registerVariant=C",
           f"-Pkwasm.moduleCases={guest}", f"-Pkwasm.moduleInputs={source}", f"-Pkwasm.modulePolicies={policy}"]
    if policy in NATIVE:
        cmd.append("-Pkwasm.moduleNative=" + args.target[0].lower() + args.target[1:])
    if clean:
        cmd.append(":module-study:clean")
    cmd.append(":module-study:" + task)
    path = folder / ("clean.log" if clean else "edit.log")
    with path.open("wb") as out:
        start = time.monotonic_ns()
        process = subprocess.run(cmd, cwd=args.root, stdout=out, stderr=subprocess.STDOUT)
        elapsed = time.monotonic_ns() - start
    if process.returncode:
        raise RuntimeError(f"build failed, see {path}")
    digest = hashlib.sha256((source / (guest + ".wasm")).read_bytes()).hexdigest()
    return elapsed, generation(path.read_text(), guest, policy, digest)


def trial(args, path, host, guest, policy, source):
    path.mkdir(parents=True, exist_ok=True)
    data = (args.inputs / (guest + ".wasm")).read_bytes()
    wasm = source / (guest + ".wasm")
    wasm.write_bytes(data)
    clean, generated_metrics = build(args, path, host, guest, policy, source, True)
    project = args.root / "benchmarks/module-study/build"
    generated = project / "generated"
    registry = generated / ("jvmRegistry" if policy == "class" else "nativeRegistry" if policy in NATIVE else "kwasm")
    if host == "jvm":
        binary = project / "stage"
        code = size(binary / "classes")
        payload = code + size(binary / "lib")
    else:
        target = args.target[0].lower() + args.target[1:]
        binary = project / f"bin/{target}/releaseExecutable/module-study.kexe"
        payload = code = binary.stat().st_size
    guest_code = guest_code_size(host, binary, policy) if generated_metrics["regions"] else 0
    if args.stage:
        dest = args.stage / policy / guest
        dest.mkdir(parents=True, exist_ok=True)
        if host == "jvm":
            shutil.copytree(binary, dest / "jvm", dirs_exist_ok=True)
        else:
            shutil.copy2(binary, dest / "native")
    body = size(registry)
    if policy in ("c", "llvm"):
        body += size(generated / "foreign")
    if policy == "class":
        body += size(generated / "jvmClasses")
    # A valid, empty custom section changes module identity without changing the amount of guest work.
    changed = data + b"\x00\x02\x01z"
    wasm.write_bytes(changed)
    edit, edit_metrics = build(args, path, host, guest, policy, source, False)
    if policy not in DYNAMIC:
        digest = hashlib.sha256(changed).hexdigest()
        if (edit_metrics["regions"] != generated_metrics["regions"] or
                not any(digest in f.read_text() for f in registry.glob("*.kt"))):
            raise ValueError(f"{path}: stale guest identity")
    return dict(cleanNs=clean, editNs=edit, sourceBytes=body, codeBytes=code, bytes=payload + len(data),
                guestBytes=len(data), digest=hashlib.sha256(data).hexdigest(), guestCodeBytes=guest_code,
                editGenerationNs=edit_metrics["generationNs"], **generated_metrics)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path, help="frozen checkout with the same revision as the performance tests")
    parser.add_argument("inputs", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--stage", type=Path, help="retain the single-guest builds for separate comparisons")
    parser.add_argument("--rounds", type=int, choices=(2, 4, 8, 12, 16), default=4)
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--guests", nargs="+", choices=(*GUESTS, "procedures", "binding"), default=GUESTS)
    parser.add_argument("--policies", nargs="+", default=["vm", "kotlin"])
    args = parser.parse_args()
    if args.policies[0] != "vm" or len(set(args.policies)) != len(args.policies) or len(args.policies) < 2:
        parser.error("specify vm first and distinct variants")
    if ("jvm" in args.hosts and NATIVE.intersection(args.policies)
            or "native" in args.hosts and {"jit", "jit-closed", "class"}.intersection(args.policies)):
        parser.error("restrict --hosts to the selected platform")
    args.target = TARGET[(platform.system(), platform.machine())]
    args.output.mkdir(parents=True, exist_ok=True)
    source = (args.output / "inputs").resolve()
    source.mkdir(exist_ok=True)
    for host in args.hosts:
        # Keep Gradle startup, compiler initialization and dependency work outside measured pairs.
        preheat = args.output / host / "preheat"
        if not (preheat / "complete").exists():
            trial(args, preheat, host, args.guests[0], args.policies[1], source)
            (preheat / "complete").touch()
        for guest in args.guests:
            folder = args.output / host / guest
            trials = {p: [] for p in args.policies}
            for r in range(args.rounds):
                for policy in order(list(trials), r):
                    path = folder / f"{r}-{policy}"
                    saved = path / "trial.json"
                    if saved.is_file():
                        result = json.loads(saved.read_text())
                        if result["digest"] != hashlib.sha256((args.inputs / (guest + ".wasm")).read_bytes()).hexdigest():
                            raise ValueError(f"{path}: guest changed")
                    else:
                        result = trial(args, path, host, guest, policy, source)
                        write(saved, result)
                    trials[policy].append(result)
            report = {}
            for policy, rows in trials.items():
                report[policy] = {key: statistics.median(row[key] for row in rows)
                                  if all(row[key] is not None for row in rows) else None
                                  for key in rows[0] if key != "digest"}
            effects = {p: {k: paired(trials[p], trials["vm"], k) for k in ("cleanNs", "editNs", "bytes")}
                       for p in args.policies[1:]}
            write(folder / "report.json", dict(summary=report, effects=effects, trials=trials))
            print(host, guest, {p: round(data["cleanNs"] / 1e6) for p, data in report.items()}, flush=True)


if __name__ == "__main__":
    main()
