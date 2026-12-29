"""Inspect JDK 17 C2 integer vector kernels with hsdis or the host disassembler."""

import argparse
import os
from pathlib import Path
import platform
import re
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent


def instructions(text, loop, operation="add"):
    blocks = re.split(r"(?=Compiled method \(c2\))", text)
    method = "run" if loop else operation
    kernels = [block for block in blocks if block.startswith("Compiled method (c2)")
               and f"VectorOps::{method} " in block.splitlines()[0]
               and (not loop or "([BIILio/heapy/kwasm/ir/VectorPoll;)I" in block)]
    if not kernels:
        raise ValueError(f"no C2 compilation of VectorOps.{method}")
    block = kernels[-1].split("[/MachCode]")[0]
    arm = platform.machine().lower() in ("arm64", "aarch64")
    x86 = {"add": "paddd", "sub": "psubd", "mul": "pmulld"}[operation]
    expected = rf"\b{operation}(?:\.4s\s+|\s+v\d+\.4s)" if arm else rf"\bv?{x86}\b"
    asm = disassemble(block, expected)
    if not re.search(expected, asm):
        raise ValueError(f"no packed i32 {operation} in C2 output")
    return asm


def disassemble(block, expected):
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
    return asm


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    root = HERE / "build/stage"
    cp = os.pathsep.join(map(str, (root, root / "lib/*")))
    output = HERE / "build/assembly"
    output.mkdir(parents=True, exist_ok=True)
    trials = [("vector", "add"), ("generated", "add"), ("loop-vector", "add"),
              ("loop-vector", "sub"), ("loop-vector", "mul")]
    for mode, operation in trials:
        loop = mode == "loop-vector"
        method = "run" if loop else operation
        cmd = [args.java, "-Xbatch", "--add-modules", "jdk.incubator.vector", "-XX:-TieredCompilation",
               f"-XX:CompileCommand=print,io.heapy.kwasm.vector.VectorOps::{method}"]
        if not loop:
            cmd.append("-XX:CompileCommand=dontinline,io.heapy.kwasm.vector.VectorOps::add")
        cmd.extend(["-cp", cp, "io.heapy.kwasm.study.StudyKt", mode, "probe", operation])
        data = subprocess.check_output(cmd, text=True)
        label = f"{mode}-{operation}"
        (output / f"{label}.log").write_text(data)
        asm = instructions(data, loop, operation)
        (output / f"{label}.asm").write_text(asm)
        print(label, [line.strip() for line in asm.splitlines() if re.search(r"\.4s|p(addd|subd|mulld)", line)])


if __name__ == "__main__":
    main()
