"""Build the exact Kotlin/Wasm modules used for comparison, outside the working tree."""
import argparse
import hashlib
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BASE = "db9bc2fddd1c586290856c69611b69c494f94920"
HASHES = {
    "kotlin": "c4e611586e6eb7c35934ce36533c312d261ef5e6d021f3df59e3f9484200c095",
    "cli": "e27b6b4fd1a8edee58072c8165272981585f2f6b37de4e5552423374a6dc13cf",
    "guest": "b5e66a551d6ffa5834e91c052163320bcc429a4d07484f257df3e17c8731cc97",
}
REGISTER_CALLS = "d015ac8a5115d8c5114e21e854bb435b67d75561098ed587c862080294fb9a77"


def prepare(tree, register_calls):
    archive = tree / "sources.tar"
    subprocess.run(["git", "archive", "-o", archive, BASE], cwd=ROOT, check=True)
    subprocess.run(["tar", "-xf", archive], cwd=tree, check=True)
    if not register_calls:
        subprocess.run(["git", "apply", "--no-index", f"--directory={tree.relative_to(ROOT)}",
                        Path(__file__).with_name("guest.patch").resolve()], cwd=ROOT, check=True)


def outputs(tree):
    target = "build/compileSync/wasmWasi"
    main = f"{target}/main/productionExecutable/kotlin"
    return {
        "kotlin": tree / "wasm-bindgen-api" / target / "test/testDevelopmentExecutable/kotlin/kwasm-bindgen-api-test.wasm",
        "cli": tree / "samples/wasi-cli" / main / "kwasm-samples-wasi-cli.wasm",
        "guest": tree / "benchmarks/guest" / main / "kwasm-benchmark-guest.wasm",
    }


def verify(files, hashes, *, missing_ok=False):
    for name, file in files.items():
        if missing_ok and not file.exists():
            continue
        actual = hashlib.sha256(file.read_bytes()).hexdigest()
        if actual != hashes[name]:
            raise ValueError(f"{file} has SHA-256 {actual}, expected {hashes[name]}")


def build(inputs, register_calls):
    hashes = HASHES.copy()
    if register_calls:
        hashes["guest"] = REGISTER_CALLS
    inputs.mkdir(parents=True, exist_ok=True)
    files = {name: inputs / f"{name}.wasm" for name in hashes}
    verify(files, hashes, missing_ok=True)
    if all(file.exists() for file in files.values()):
        return
    work = ROOT / "build"
    work.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="module-guests-", dir=work) as directory:
        tree = Path(directory)
        prepare(tree, register_calls)
        subprocess.run(["./gradlew", "--no-watch-fs", ":benchmark-guest:compileProductionExecutableKotlinWasmWasi",
                        ":bindgen-api:compileTestDevelopmentExecutableKotlinWasmWasi",
                        ":samples-wasi-cli:compileProductionExecutableKotlinWasmWasi"], cwd=tree, check=True)
        built = outputs(tree)
        verify(built, hashes)
        for name, file in files.items():
            if not file.exists():
                with file.open("xb") as target:
                    target.write(built[name].read_bytes())
        verify(files, hashes)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("--register-calls", action="store_true", help="use the original study/register-calls guest")
    args = parser.parse_args()
    build(args.inputs, args.register_calls)
    for name in HASHES:
        path = args.inputs / f"{name}.wasm"
        print(hashlib.sha256(path.read_bytes()).hexdigest(), path)
