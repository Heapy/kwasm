"""Compile only static host source, then transfer its idle state into an ordinary JVM."""

import argparse
import os
from pathlib import Path
import platform
import subprocess
import zipfile

HERE = Path(__file__).resolve().parent
FIXTURES = HERE.parents[2] / "wasm-compiler/build/generated/kwasm/fixtures"
TARGETS = {
    ("Darwin", "arm64"): "macos_arm64", ("Linux", "aarch64"): "linux_arm64", ("Linux", "x86_64"): "linux_x64",
}


def check_contents(path, guest):
    if path.suffix == ".jar":
        with zipfile.ZipFile(path) as jar:
            if any(name.endswith(".wasm") for name in jar.namelist()):
                raise ValueError(f"{path}: embedded guest")
            data = b"".join(jar.read(name) for name in jar.namelist())
    else:
        data = path.read_bytes()
    if any(item in data for item in (guest, b"io/heapy/kwasm/Store", b"io.heapy.kwasm.Store", b"KwasmCompiler")):
        raise ValueError(f"{path}: unexpected guest or runtime")
    print(path.name, path.stat().st_size, "bytes", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("vm", type=Path, help="directory of the staged VM")
    parser.add_argument("output", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--cross-linux", action="store_true", help="also run Linux targets via Docker")
    args = parser.parse_args()
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=True)
    lib = args.vm / "jvm/lib"
    stdlib, = lib.glob("kotlin-stdlib-*.jar")
    receiver = out / "accept.jar"
    cp = os.pathsep.join(map(str, lib.glob("*.jar")))
    subprocess.run(["kotlinc", "-Xjdk-release=17", "-opt-in=io.heapy.kwasm.ExperimentalKwasmApi",
                    "-opt-in=io.heapy.kwasm.InternalKwasmApi", "-cp", cp, FIXTURES / "Guest.kt",
                    HERE / "Accept.kt", "-d", receiver], check=True)

    def verify(binary, command, expected=None):
        trace = subprocess.check_output(command)
        if expected is not None and trace != expected:
            raise ValueError(f"{binary}: state or result differs from the static JVM host")
        result = binary.with_suffix(".out")
        result.write_bytes(trace)
        guest = out / "guest.wasm"
        subprocess.run([args.java, "-cp", f"{receiver}{os.pathsep}{cp}", "AcceptKt", result, guest], check=True)
        check_contents(binary, guest.read_bytes())
        return trace

    # No kwasm classpath, klibs or other resources on either static build.
    sources = [FIXTURES / "KwasmAot.kt", HERE / "Main.kt"]
    jar = out / "strict.jar"
    subprocess.run(["kotlinc", "-Xjdk-release=17", *sources, "-d", jar], check=True)
    reference = verify(jar, [args.java, "-cp", f"{jar}{os.pathsep}{stdlib}", "MainKt"])
    host = TARGETS[(platform.system(), platform.machine())]
    for target in dict.fromkeys([host] + (["linux_arm64", "linux_x64"] if args.cross_linux else [])):
        binary = out / f"{target}.kexe"
        subprocess.run([os.environ.get("KOTLINC_NATIVE", "kotlinc-native"), "-target", target, "-opt",
                        *sources, "-o", binary], check=True)
        command = [binary]
        if target != host:
            arch = "amd64" if target == "linux_x64" else "arm64"
            command = ["docker", "run", "--rm", "--platform", f"linux/{arch}", "--network=none",
                       "--read-only", "--tmpfs", "/tmp", "-v", f"{binary}:/app:ro", "debian:bookworm-slim", "/app"]
        verify(binary, command, reference)


if __name__ == "__main__":
    main()
