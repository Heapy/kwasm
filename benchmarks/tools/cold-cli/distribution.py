"""Measure the actual JVM and Kotlin/Native command distributions, without benchmark libraries."""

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
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from wasi_study import runtime_id, process_receipts
from build_cost import TARGET, size
from process_order import by_round, effect
from study import execute, order

SAMPLE = Path("samples/wasi-cli")
MAIN = "io.heapy.kwasm.cli.MainKt"
OMIT = shutil.ignore_patterns(".git", ".gradle", ".kotlin", "build", "projects", "node_modules", "__pycache__")
METRICS = ("process", "processCpuNs", "rss", "instructions")
EXPECTED = "sum = 42\n"


def launcher(image, host, java):
    if host == "native":
        return [str(image / "kwasm.kexe")]
    directory = image / "jvm"
    return [java, "-cp", os.pathsep.join(str(directory / p) for p in ("classes", "lib/*")), MAIN]


def package(image, host, components):
    if host == "native":
        return (image / "kwasm.kexe").stat().st_size
    folder = image / "jvm"
    entries = set()
    for jar in (folder / "lib").glob("*.jar"):
        with zipfile.ZipFile(jar) as archive:
            entries.update(archive.namelist())
    for name in ("chasm", "jmh", "benchmarks", "optimizing", "compiler", "wat"):
        prefix = ("io/heapy/kwasm/" if name not in ("chasm", "jmh") else "") + name + "/"
        if any("/" + prefix in "/" + p for p in entries):
            raise ValueError(f"{image}: unnecessary {name} dependency")
    for path, needed in (("Store", True), ("wasi/WasiPreview1", True), ("component/Component", components),
                         ("wasi/components/WasiComponents", components), ("snapshot/KwasmSnapshot", components)):
        if (f"io/heapy/kwasm/{path}.class" in entries) != needed:
            raise ValueError(f"{image}: unexpected classpath for {path}")
    return size(folder)


def prepare(root, driver, work):
    """Overlay only the current command. Preserve the 64 MiB limit on the older page-based API."""
    if work.exists():
        raise ValueError(f"stage in a new directory: {work}")
    for source in (root, driver / SAMPLE):
        if work.resolve().is_relative_to(source.resolve()):
            relative = work.resolve().relative_to(source.resolve())
            if not OMIT("", relative.parts):
                raise ValueError("use a work directory outside the copied sources")
    shutil.copytree(root, work, ignore=OMIT)
    shutil.copytree(driver / SAMPLE, work / SAMPLE, ignore=OMIT, dirs_exist_ok=True)
    policy = (work / "wasm-core/src/wasm/core/StoreConfig.kt").read_text()
    if "val maxMemoryPages:" in policy:
        path = work / SAMPLE / "src/hostMain/kotlin/io/heapy/kwasm/cli/Command.kt"
        field = "maxMemoryBytes = 64L * 1024 * 1024,"
        text = path.read_text()
        if text.count(field) != 1:
            raise ValueError("unrecognized memory budget")
        path.write_text(text.replace(field, "maxMemoryPages = 1024,"))
    if runtime_id(work) != runtime_id(root):
        raise ValueError("staging changed the runtime")


def driver_id(work):
    base = work / SAMPLE
    digest = hashlib.sha256()
    for path in [base / "build.gradle.kts", *sorted((base / "src").rglob("*.kt"))]:
        if path.suffix == ".kt" and path.relative_to(base).parts[1].endswith("Test"):
            continue
        data = path.read_bytes()
        if path.name == "Command.kt":
            data = data.replace(b"maxMemoryPages = 1024,", b"maxMemoryBytes = 64L * 1024 * 1024,")
        digest.update(path.relative_to(base).as_posix().encode() + b"\0" + hashlib.sha256(data).digest())
    return digest.hexdigest()


def build(work, output, target, components):
    image = output / ("full" if components else "preview1")
    image.mkdir(parents=True)
    options = ["./gradlew", "--max-workers=3", "--no-watch-fs", "-Pkotlin.compiler.execution.strategy=in-process",
               "-Pkwasm.registerVariant=C", "-Pkwasm.validatedStackChecks=false",
               "-Pkwasm.cliComponents=" + str(components).lower(), ":samples-wasi-cli:stageJvmCommand",
               ":samples-wasi-cli:linkReleaseExecutable" + target]
    with (image / "build.log").open("xb") as log:
        proc = subprocess.run(options, cwd=work, stdout=log, stderr=subprocess.STDOUT)
    if proc.returncode:
        raise RuntimeError(f"see {image}/build.log")
    artifacts = work / SAMPLE / "build"
    shutil.copytree(artifacts / "command", image / "jvm")
    binary = artifacts / "bin" / (target[0].lower() + target[1:]) / "releaseExecutable/kwasm.kexe"
    shutil.copy2(binary, image / "kwasm.kexe")
    sizes = {h: package(image, h, components) for h in ("jvm", "native")}
    info = dict(sizes=sizes, target=target, options=options, runtime=runtime_id(work),
                driver=driver_id(work),
                jvm=process_receipts.artifact_hash(image / "jvm"),
                native=process_receipts.artifact_hash(image / "kwasm.kexe"))
    (image / "image.json").write_text(json.dumps(info, indent=2) + "\n")
    print(image, sizes, flush=True)


def verify(command, suite, components):
    def probe(*args):
        return subprocess.run([*command, *args], capture_output=True, text=True, timeout=90)
    p1, p2 = (str(suite / f"sum-{layer}.wasm") for layer in ("p1", "p2"))
    help_text = probe("--help")
    if help_text.returncode or help_text.stderr or ("--entry=" in help_text.stdout) != components:
        raise ValueError(f"{command}: wrong CLI profile")
    sample = probe("--stats", p1, "10", "-3", "35")
    if sample.returncode or sample.stdout != EXPECTED or "CodeCacheStats(" not in sample.stderr:
        raise ValueError(f"Preview 1 command failed: {sample}")
    component = probe(p2, "13", "29")
    if components:
        if component.returncode or component.stdout != EXPECTED or component.stderr:
            raise ValueError(f"Preview 2 command failed: {component}")
    elif component.returncode != 1 or component.stdout or not component.stderr.startswith("kwasm: "):
        raise ValueError(f"expected a component rejection: {component}")


def effects(rows):
    names, runs = by_round(rows)
    previous = {}
    for name in names:
        lean = name.endswith("-p1")
        refs = {names[0]}
        if lean:
            refs.update((name[:-3], names[0] + "-p1"))
        if lean in previous:
            refs.add(previous[lean])
        previous[lean] = name
        for ref in sorted(refs):
            if name == ref:
                continue
            for key in METRICS:
                series = [r[name][1][key] for r in runs]
                if key == "instructions" and any(not r[n][1][key] for r in runs for n in (name, ref)):
                    continue
                yield dict(policy=name, reference=ref, metric=key, median=statistics.median(series),
                           referenceMedian=statistics.median(r[ref][1][key] for r in runs),
                           **{k: round(v, 3) for k, v in effect(runs, name, ref, key).items()})


def write(output, rows):
    with output.open("w", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=rows[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def compare(args):
    images = {}
    packages = []
    for name in args.names:
        for components in (True, False):
            image = args.output / name / ("full" if components else "preview1")
            label = name if components else name + "-p1"
            record = json.loads((image / "image.json").read_text())
            for host in ("jvm", "native"):
                binary = image / ("jvm" if host == "jvm" else "kwasm.kexe")
                if (record[host] != process_receipts.artifact_hash(binary)
                        or record["sizes"][host] != package(image, host, components)):
                    raise ValueError(f"{image}/{host}: package changed")
                packages.append(dict(host=host, policy=label, target=record["target"], runtime=record["runtime"],
                                     driver=record["driver"], image=record[host], bytes=record["sizes"][host]))
                if args.action == "verify":
                    verify(launcher(image, host, args.java), args.suite, components)
            images[label] = image
    if len({r["driver"] for r in packages}) != 1 or len({r["target"] for r in packages}) != 1:
        raise ValueError("inconsistent launchers or targets")
    for name in args.names:
        if len({r["runtime"] for r in packages if r["policy"] in (name, name + "-p1")}) != 1:
            raise ValueError(f"{name}: profiles use different runtimes")
    if args.action == "verify":
        print(len(packages), "command packages verified")
        return
    results, raw = [], []
    for case in ("p1", "p2"):
        guest = args.suite / f"sum-{case}.wasm"
        digest = hashlib.sha256(guest.read_bytes()).hexdigest()
        for host in ("jvm", "native"):
            folder = args.output / "trials" / case / host
            folder.mkdir(parents=True, exist_ok=True)
            commands = {p: launcher(image, host, args.java) + [str(guest), "13", "29"] for p, image in images.items()
                        if case == "p1" or not p.endswith("-p1")}
            java = subprocess.check_output([args.java, "-version"], text=True, stderr=subprocess.STDOUT)
            identity = dict(sha256=digest, rounds=args.rounds, host=platform.platform(), java=java,
                            commands=list(commands.items()), packages=packages)
            process_receipts.bind(folder / "settings.json", identity, args.resume)
            records = []
            key = dict(host=host, case=case, sha256=digest)
            for r in range(args.rounds):
                for i, policy in enumerate(order(list(commands), r)):
                    log = folder / f"{r}-{policy}.log"
                    text, metrics = process_receipts.run(execute, commands[policy], log, None)
                    if text != EXPECTED:
                        raise ValueError(f"{log}: unexpected output")
                    receipt = process_receipts.read(log, text)
                    records.append(dict(**key, policy=policy, round=r, position=i, startedNs=receipt["startedNs"],
                                        load=receipt["load"], **metrics))
            results.extend(dict(**key, **effect) for effect in effects(records))
            raw.extend(records)
            print(case, host, len(records), flush=True)
    for name, rows in (("packages", packages), ("commands", results), ("command-processes", raw)):
        write(args.output / (name + ".csv"), rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("build", "verify", "measure"))
    parser.add_argument("output", type=Path)
    parser.add_argument("names", nargs="+", help="distinct names for the runtime snapshots, baseline first")
    parser.add_argument("--root", type=Path, help="frozen checkout for a build")
    parser.add_argument("--driver", type=Path, default=Path.cwd())
    parser.add_argument("--suite", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--rounds", type=int, choices=(4, 8, 16), default=16)
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    if len(set(args.names)) != len(args.names) or not all(p.isalnum() for p in args.names):
        parser.error("use distinct alphanumeric names")
    if args.action == "build":
        if len(args.names) != 1 or not args.root:
            parser.error("build needs one name and --root")
        output = args.output / args.names[0]
        work = output / "src"
        prepare(args.root, args.driver, work)
        for components in (True, False):
            build(work, output, TARGET[platform.system(), platform.machine()], components)
    else:
        if len(args.names) < 2 or not args.suite:
            parser.error("use --suite and at least two builds")
        compare(args)


if __name__ == "__main__":
    main()
