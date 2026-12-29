"""Assemble the counted-loop archive. Neither code loading nor machine templates are built for iOS."""

import argparse
import os
from pathlib import Path
import subprocess
import tempfile
import time

INCLUDE = Path(__file__).resolve().parent / "src/nativeInterop/cinterop"
TARGETS = {
    "macosArm64": ("arm64-apple-macos12", "macosx"),
    "iosSimulatorArm64": ("arm64-apple-ios15.0-simulator", "iphonesimulator"),
    "iosArm64": ("arm64-apple-ios15.0", "iphoneos"),
    "linuxArm64": ("aarch64-unknown-linux-gnu", None),
    "linuxX64": ("x86_64-unknown-linux-gnu", None),
}


def flags(target):
    triple, sdk = TARGETS[target]
    result = [os.environ.get("KWASM_CC", "/usr/bin/clang"), "-target", triple, "-O3", "-fPIC", "-I", str(INCLUDE)]
    if sdk:
        root = subprocess.check_output(["xcrun", "--sdk", sdk, "--show-sdk-path"], text=True).strip()
        result += ["-isysroot", root]
    elif os.environ.get("KWASM_SYSROOT"):
        result.append("--sysroot=" + os.environ["KWASM_SYSROOT"])
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=TARGETS)
    parser.add_argument("sources", type=Path)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--jit", action="store_true")
    args = parser.parse_args()
    sources = sorted(f for f in args.sources.iterdir() if f.suffix in (".c", ".ll"))
    if args.jit:
        if args.target.startswith("ios"):
            parser.error("JIT unavailable on iOS")
        sources += [INCLUDE / "stencils.S", INCLUDE / "jit.c"]
    cc = flags(args.target)
    args.archive.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.archive.parent) as tmp:
        objects = []
        for i, source in enumerate(sources):
            obj = Path(tmp) / f"part{i}.o"
            options = ["-Wno-override-module"] if source.suffix == ".ll" else []
            start = time.monotonic_ns()
            subprocess.run([*cc, *options, "-c", source, "-o", obj], check=True)
            print(f"NATIVE file={source.name} ns={time.monotonic_ns() - start} bytes={obj.stat().st_size}")
            objects.append(obj)
        archive = Path(tmp) / "libkwasm.a"
        subprocess.run([os.environ.get("KWASM_AR", "ar"), "rcs", archive, *objects], check=True)
        archive.replace(args.archive)


if __name__ == "__main__":
    main()
