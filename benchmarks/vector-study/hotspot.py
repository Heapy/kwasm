"""Inspect the JDK 17 C2 add kernel with hsdis or the system disassembler on an ARM64 or x86-64 host."""

import argparse
import os
from pathlib import Path
import platform
import re
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent


def instructions(text):
    blocks = re.split(r"(?=Compiled method \(c2\))", text)
    kernels = [block for block in blocks if block.startswith("Compiled method (c2)")
               and "VectorOps::add " in block.splitlines()[0]]
    if not kernels:
        raise ValueError("no C2 compilation of VectorOps.add")
    block = kernels[-1].split("[/MachCode]")[0]
    arm = platform.machine().lower() in ("arm64", "aarch64")
    expected = r"\badd(?:\.4s\s+|\s+v\d+\.4s)" if arm else r"\bv?paddd\b"
    if re.search(expected, block):
        return block
    lines = []
    for line in block.splitlines():
        # HotSpot's built-in printer emits groups of up to four bytes in memory order.
        match = re.match(r"\s*0x[0-9a-f]+:\s+([0-9a-f |]+)", line)
        if match:
            value = match[1].replace(" ", "").replace("|", "")
            if len(value) % 2 == 0:
                lines.append(value)
    if not lines:
        raise ValueError("missing machine code")
    # Only repackage the emitted instruction bytes as a text section for objdump.
    with tempfile.TemporaryDirectory() as temp:
        path = Path(temp) / "kernel.o"
        values = ",".join(map(str, bytes.fromhex("".join(lines))))
        subprocess.run(["/usr/bin/clang", "-c", "-x", "assembler", "-o", path, "-"],
                       input=f".text\nkwasm_c2:\n.byte {values}\n", text=True, check=True)
        cmd = ["otool", "-tvV"] if platform.system() == "Darwin" else ["objdump", "-d"]
        asm = subprocess.check_output([*cmd, path], text=True)
    if not re.search(expected, asm):
        raise ValueError("no packed i32 addition in C2 output")
    return asm


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    root = HERE / "build/stage"
    cp = os.pathsep.join(map(str, (root, root / "lib/*")))
    output = HERE / "build/assembly"
    output.mkdir(parents=True, exist_ok=True)
    for mode in ("vector", "generated"):
        cmd = [args.java, "-Xbatch", "--add-modules", "jdk.incubator.vector", "-XX:-TieredCompilation",
               "-XX:CompileCommand=print,io.heapy.kwasm.study.VectorOps::add",
               "-XX:CompileCommand=dontinline,io.heapy.kwasm.study.VectorOps::add",
               "-cp", cp, "io.heapy.kwasm.study.StudyKt", mode, "probe"]
        data = subprocess.check_output(cmd, text=True)
        (output / f"{mode}.log").write_text(data)
        asm = instructions(data)
        (output / f"{mode}.asm").write_text(asm)
        print(mode, [line.strip() for line in asm.splitlines() if ".4s" in line or "paddd" in line])


if __name__ == "__main__":
    main()
