"""Build a frozen set of JVM and/or Native study binaries and record the selected module identities."""

import argparse
import hashlib
from pathlib import Path
import platform
import shutil
import subprocess

from build_cost import NATIVE, TARGET, size
from measure import COUNTS, GUESTS, command, write

BUILTIN = ("scalar", "audio", "audio-simd", "fib", "state", "suspend", "procedures", "binding")
STUDY = Path("benchmarks/module-study/build")


def prepare(jvm, java, inputs):
    inputs.mkdir(parents=True, exist_ok=True)
    for name in BUILTIN:
        result = subprocess.check_output([*command(jvm, "jvm", java), "vm", name, "wasm"], text=True)
        data = bytes.fromhex(result.strip())
        file = inputs / f"{name}.wasm"
        if file.exists() and file.read_bytes() != data:
            raise ValueError(f"{name}: different guest already exists, select a new input directory")
        file.write_bytes(data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--root", type=Path, default=Path.cwd())
    parser.add_argument("--java", default="java")
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--cases", nargs="+", choices=COUNTS, default=[])
    parser.add_argument("--policies", nargs="+", default=["vm"])
    parser.add_argument("--prepare", action="store_true", help="export built-in fixtures from a JVM vm build")
    parser.add_argument("--budget", type=int, default=2**31 - 1)
    args = parser.parse_args()
    if args.prepare and ("jvm" not in args.hosts or args.policies != ["vm"]):
        parser.error("--prepare needs a vm build with the jvm host")
    if args.policies != ["vm"] and not args.cases:
        parser.error("specify --cases to compile")
    if ("jvm" in args.hosts and NATIVE.intersection(args.policies)
            or "native" in args.hosts and {"jit", "jit-closed", "class"}.intersection(args.policies)):
        parser.error("restrict --hosts to the selected platform")
    if args.budget < 0 or len(set(args.policies)) != len(args.policies):
        parser.error("expected a nonnegative budget and distinct policies")
    names = sorted({GUESTS.get(c, c) for c in args.cases})
    hashes = {name: hashlib.sha256((args.inputs / f"{name}.wasm").read_bytes()).hexdigest() for name in names}
    cmd = ["./gradlew", "--no-watch-fs", "--max-workers=3", "-Pkotlin.compiler.execution.strategy=in-process",
           "-Pkwasm.moduleStudy=true", "-Pkwasm.validatedStackChecks=false", "-Pkwasm.registerVariant=C",
           f"-Pkwasm.moduleInputs={args.inputs.resolve()}", f"-Pkwasm.moduleCases={','.join(names)}",
           f"-Pkwasm.modulePolicies={','.join(args.policies)}", f"-Pkwasm.moduleBudget={args.budget}",
           ":module-study:clean"]
    if "jvm" in args.hosts:
        cmd.append(":module-study:stageJvm")
    if "native" in args.hosts:
        target = TARGET[(platform.system(), platform.machine())]
        native = target[0].lower() + target[1:]
        if NATIVE.intersection(args.policies):
            cmd.append(f"-Pkwasm.moduleNative={native}")
        cmd.append(f":module-study:linkReleaseExecutable{target}")
    project = args.root / STUDY
    args.output.mkdir(parents=True)
    log = args.output / "build.log"
    with log.open("wb") as stream:
        result = subprocess.run(cmd, cwd=args.root, stdout=stream, stderr=subprocess.STDOUT)
    if result.returncode:
        raise RuntimeError(f"build failed, see {log}")
    sizes = {}
    if "jvm" in args.hosts:
        shutil.copytree(project / "stage", args.output / "jvm")
        sizes["jvm"] = size(args.output / "jvm")
    if "native" in args.hosts:
        exe = project / f"bin/{native}/releaseExecutable/module-study.kexe"
        shutil.copy2(exe, args.output / "native")
        sizes["native"] = exe.stat().st_size
    if args.prepare:
        prepare(args.output, args.java, args.inputs)
    code = {name: size(project / "generated" / name) for name in
            ("kwasm", "jvmRegistry", "jvmClasses", "nativeRegistry", "foreign")}
    write(args.output / "build.json", dict(command=cmd, guests=hashes, generated=code, bytes=sizes))
    print(args.output, sizes, code, flush=True)


if __name__ == "__main__":
    main()
