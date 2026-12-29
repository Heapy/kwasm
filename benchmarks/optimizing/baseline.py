"""Build the unmodified runtime with the comparison's guest driver in an isolated checkout."""

import argparse
import hashlib
import json
from pathlib import Path
import platform
import shutil
import subprocess

HERE = Path(__file__).resolve().parents[2]
DRIVER = Path("benchmarks/src/commonMain/kotlin/io/heapy/kwasm/benchmarks")
FILES = (DRIVER / "study/RegisterStudy.kt", DRIVER / "study/plugin/PluginBatch.kt", DRIVER / "PinnedChasmBenchmark.kt")
OMIT = shutil.ignore_patterns(".git", ".gradle", ".kotlin", "build", "projects", "node_modules", "__pycache__")


def fingerprint(root, paths):
    digest = hashlib.sha256()
    for path in sorted(paths):
        digest.update(str(path.relative_to(root)).encode() + b"\x00")
        digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()


def stage(root, directory, build_host=True):
    code = [p for d in ("wasm-core", "wasm-snapshot", "wasm-vector") for p in (root / d).rglob("*.kt")
            if "build" not in p.relative_to(root).parts]
    if not code:
        raise ValueError(f"{root}: no runtime sources")
    records = {"runtime": fingerprint(root, code),
               "driver": fingerprint(root, [root / path for path in FILES])}
    target = {("Darwin", "arm64"): "macosArm64", ("Linux", "aarch64"): "linuxArm64",
              ("Linux", "x86_64"): "linuxX64"}[platform.system(), platform.machine()]
    records["target"] = target
    case = target[:1].upper() + target[1:]
    command = ["./gradlew", "-Pkotlin.compiler.execution.strategy=in-process", "--max-workers=3", "--no-watch-fs",
               "-Pkwasm.registerVariant=C", "-Pkwasm.validatedStackChecks=false",
               ":benchmarks:stageRegisterStudyJvm", f":benchmarks:linkRegisterStudyReleaseExecutable{case}"]
    if build_host:
        subprocess.run(command, cwd=root, check=True)
        build = root / "benchmarks/build"
        directory.mkdir(parents=True, exist_ok=True)
        shutil.copytree(build / "register-study/jvm", directory / "jvm")
        shutil.copy2(build / "bin" / target / "registerStudyReleaseExecutable/register-study.kexe", directory / "native")
    records["command"] = command
    records["binary"] = fingerprint(directory, [directory / "native",
        *(p for p in (directory / "jvm").rglob("*") if p.is_file())])
    return records


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("original", type=Path, help="frozen checkout before introducing region profiling")
    parser.add_argument("work", type=Path, help="new directory outside original")
    args = parser.parse_args()
    root = args.original.resolve()
    folder = args.work.resolve()
    if not (root / "gradlew").is_file() or folder.is_relative_to(root) or folder.exists():
        parser.error("supply an existing checkout and a new work folder outside it")
    src = folder / "source"
    shutil.copytree(root, src, ignore=OMIT)
    for path in FILES:
        (src / path).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(HERE / path, src / path)
    records = stage(src, folder / "control")
    (folder / "control/baseline.json").write_text(json.dumps(records, indent=2) + "\n")


if __name__ == "__main__":
    main()
