"""Link a single trained registry in a compiler-free module-study host and check its first export."""

import argparse
import csv
import hashlib
import io
import json
from pathlib import Path
import platform
import re
import shutil
import subprocess
from zipfile import ZipFile

from compare import PLUGIN_FILES, coverage_log, guest_inputs, paid_work
from profiles import environment
from measure import command, parse
from process_receipts import artifact_hash, bind
from register_study import verify

PACKAGE = "io.heapy.kwasm.optimizing.generated"
MODULE = "benchmarks/module-study"


def selection(generated, registry, digest, terminal):
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*", registry):
        raise ValueError(f"{registry}: invalid registry")
    main = generated / f"{registry}.kt"
    text = main.read_text()
    if (f"package {PACKAGE}\n" not in text or f"public object {registry} " not in text or
            re.findall(r'CompilationId\("([0-9a-f]{64})",', text) != [digest]):
        raise ValueError(f"{main}: registry does not match guest or package")
    pieces = sorted(generated.glob(f"_{registry}_*.kt"))
    if not pieces:
        raise ValueError("no generated code")
    procedures = generated / f"_{registry}Procedures.kt"
    if procedures.is_file():
        pieces.append(procedures)
    files = {path.name: path.read_bytes() for path in [main, *pieces]}
    enable = "s.enableTerminalExits()" if terminal else ""
    files["Registry.kt"] = f"""package io.heapy.kwasm.study
import io.heapy.kwasm.Store
import io.heapy.kwasm.binary.Module
internal fun install(policy: String, name: String, m: Module, s: Store): Boolean {{
    if (policy != "prepared") return installPlatform(policy, name, m, s)
    {enable}
    return {PACKAGE}.{registry}.install(s, m)
}}
""".encode()
    return files


def text_bytes(symbols):
    """Approximate linked instructions by the distance to the next text symbol, including alignment."""
    starts, selected = set(), set()
    for line in symbols.splitlines():
        fields = line.split(maxsplit=2)
        if len(fields) != 3 or fields[1] not in ("T", "t"):
            continue
        address = int(fields[0], 16)
        starts.add(address)
        name = fields[2].removeprefix("_")
        if name.startswith((f"kfun:{PACKAGE}.", f"kfun:{PACKAGE}#")):
            selected.add(address)
    if not starts or max(starts) in selected:
        raise ValueError("missing text symbol boundary")
    addresses = sorted(starts)
    return sum(b - a for a, b in zip(addresses, addresses[1:]) if a in selected)


def payload(package, host):
    if host == "native":
        raw = subprocess.check_output(["nm", "-n", package], text=True)
        if "kfun:io.heapy.kwasm.compiler.KwasmCompiler" in raw:
            raise ValueError("compiler linked into native host")
        return package.stat().st_size, text_bytes(raw)
    classes = package / "classes"
    for jar in (package / "lib").glob("*.jar"):
        with ZipFile(jar) as archive:
            if "io/heapy/kwasm/compiler/KwasmCompiler.class" in archive.namelist():
                raise ValueError(f"{jar}: compiler on runtime classpath")
    def size(root):
        return sum(p.stat().st_size for p in root.rglob("*") if p.is_file())
    return size(package), size(classes / PACKAGE.replace(".", "/"))


def assemble(args, folder, files):
    if files:
        sources = folder / "sources"
        sources.mkdir(exist_ok=True)
        for name, data in files.items():
            (sources / name).write_bytes(data)
        if {p.name for p in sources.iterdir()} != set(files):
            raise ValueError(f"{folder}: stale registry sources")
    build = args.root / MODULE / "build"
    gradle = ["./gradlew", "--max-workers=3", "--no-watch-fs", "--no-configuration-cache",
              "-Pkotlin.compiler.execution.strategy=in-process", "-Pkwasm.registerVariant=C",
              "-Pkwasm.validatedStackChecks=false", "-Pkwasm.moduleStudy=true", "-Pkwasm.modulePolicies=vm",
              f"-Pkwasm.moduleInputs={args.inputs}", "-Pkwasm.moduleCases="]
    if files:
        gradle += ["-I", str(Path(__file__).resolve().with_name("isolated-registry.gradle")), f"-Pkwasm.registryDir={sources}"]
    with (folder / "gradle.log").open("w") as stream:
        subprocess.run(gradle + [":module-study:stageJvm", ":module-study:linkReleaseExecutableMacosArm64"],
                       cwd=args.root, stdout=stream, stderr=subprocess.STDOUT, check=True)
    actual = {p.name: p.read_bytes() for p in (build / "generated/kwasm").glob("*.kt")}
    if (files and files != actual) or (not files and set(actual) != {"Registry.kt"}):
        raise ValueError("unexpected linked source files")
    shutil.copytree(build / "stage", folder / "jvm")
    shutil.copy2(build / "bin/macosArm64/releaseExecutable/module-study.kexe", folder / "native")


def staged(args, name, files):
    directory = args.output / name
    directory.mkdir(exist_ok=True)
    path = directory / "package.json"
    hashes = {key: hashlib.sha256(value).hexdigest() for key, value in files.items()}
    if not path.exists():
        if args.report or (directory / "jvm").exists() or (directory / "native").exists():
            raise ValueError(f"{directory}: missing package record")
        assemble(args, directory, files)
    evidence = dict(sources=hashes, binaries={host: artifact_hash(directory / host) for host in ("jvm", "native")})
    bind(path, evidence, args.report or args.resume)
    return directory


def invoke(args, directory, host, case, policy, identity):
    cmd = command(directory, host, args.java) + [policy, case, "0", "0", "1", "breakdown"]
    output = directory / f"{host}-{case}.log"
    saved = output.with_suffix(".json")
    if not saved.exists():
        if args.report:
            raise ValueError(f"{output}: missing execution")
        with output.open("x") as stream:
            subprocess.run(cmd, check=True, env=environment(args.inputs), stdout=stream, stderr=subprocess.STDOUT)
    receipt = dict(command=cmd, inputs=identity, log=hashlib.sha256(output.read_bytes()).hexdigest())
    bind(saved, receipt, args.report or args.resume)
    return output.read_text()


def collect(args):
    build = args.root / "benchmarks/optimizing/build/generated/kwasm"
    fixed = {name: (digest, int(count), int(size)) for name, digest, count, size in re.findall(
        r"^FIXED module=\w+ id=(\w+) sha256=(\w{64}) classes=(\d+) bytes=(\d+) ", args.generation.read_text(), re.M)}
    control = staged(args, "vm", {})
    original = {host: payload(control / host, host) for host in ("jvm", "native")}
    if any(n for _, n in original.values()):
        raise ValueError("VM control already contains a registry")
    reference = {}
    seen = set()
    for case, policy, registry, proofs in args.item:
        if registry in seen or registry == "vm":
            raise ValueError(f"{registry}: duplicate registry")
        seen.add(registry)
        _, digest, inputs = guest_inputs(args.inputs, case)
        identity = dict(sha256=digest, **inputs)
        files = selection(build, registry, digest, "terminal" in policy.split("+"))
        source = sum(len(data) for name, data in files.items() if name != "Registry.kt")
        if policy == "fixed-aot" and (registry not in fixed or fixed[registry][0] != digest):
            raise ValueError(f"{case}: missing bytecode comparison")
        directory = staged(args, registry, files)
        if artifact_hash(control / "jvm/lib") != artifact_hash(directory / "jvm/lib"):
            raise ValueError(f"{registry}: JVM dependency bytes changed")
        results = []
        for host in ("jvm", "native"):
            if (host, case) not in reference:
                text = invoke(args, control, host, case, "vm", identity)
                reference[host, case] = parse(text, case, 0), paid_work(text, case, "vm", None)["source"]
            baseline, fuel = reference[host, case]
            proof = Path(proofs.replace("{host}", host)) / host / case
            verified = coverage_log(proof, case, policy, digest, inputs=inputs)
            log = invoke(args, directory, host, case, "prepared", identity)
            run = parse(log, case, 0)
            verify(baseline, run, policy)
            verify(parse(verified, case, 0), run, policy)
            totals = paid_work(log, case, policy, fuel)
            if (totals != paid_work(verified, case, policy, fuel) or not totals["compiled"]
                    or run["hash"] != digest or totals["entries"] <= 0):
                raise ValueError(f"{case}/{policy}: coverage changed")
            results.append((run["result"], totals))
            size, body = payload(directory / host, host)
            if body <= 0:
                raise ValueError(f"{directory}: missing installed code")
            classes, raw = fixed[registry][1:] if host == "jvm" and policy == "fixed-aot" else ("", "")
            print(host, case, policy, size, body, totals, flush=True)
            yield dict(host=host, case=case, sha256=digest, **{k: inputs.get(v) for k, v in PLUGIN_FILES.items()},
                       policy=policy, registry=registry, result=run["result"], **totals, kotlinBytes=source,
                       generatedBytes=body, vmBytes=original[host][0], packageBytes=size, deltaBytes=size-original[host][0],
                       hiddenClasses=classes, hiddenClassBytes=raw)
        if results[0] != results[1]:
            raise ValueError(f"{case}/{registry}: hosts disagree")


def publish(table, rows, report):
    stream = io.StringIO(newline="")
    out = csv.DictWriter(stream, fieldnames=rows[0], lineterminator="\n")
    out.writeheader()
    out.writerows(rows)
    data = stream.getvalue().encode()
    if report:
        if data != table.read_bytes():
            raise ValueError(f"{table}: regenerated size or coverage differs")
        return
    if table.exists() and not data.startswith(table.read_bytes()):
        raise ValueError(f"{table}: cannot change or drop an existing comparison")
    temp = table.with_suffix(".tmp")
    temp.write_bytes(data)
    temp.replace(table)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("root", "inputs", "generation", "output"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--item", action="append", required=True, nargs=4,
                        metavar=("CASE", "POLICY", "REGISTRY", "COMPARISON"))
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--resume", action="store_true")
    modes.add_argument("--report", action="store_true")
    args = parser.parse_args()
    if (platform.system(), platform.machine()) != ("Darwin", "arm64"):
        parser.error("this package comparison targets macOS ARM64")
    for name in ("root", "inputs", "output"):
        setattr(args, name, getattr(args, name).resolve())
    args.output.mkdir(parents=True, exist_ok=True)
    publish(args.output / "registry-sizes.csv", list(collect(args)), args.report)


if __name__ == "__main__":
    main()
