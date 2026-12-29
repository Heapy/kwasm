"""Require a C2-compiled hidden loop with the expected guest operations and a backedge."""

import argparse
from pathlib import Path
import platform
import re
import subprocess

from measure import command
from hotspot import disassemble


def has_loop(assembly, arm):
    """Require a jump to an earlier instruction enclosing the guest XOR, across disassembler formats."""
    opcode = r"\b(?:b(?:\.\w+)?|cbn?z|tbn?z)\s+(?:[wx]\d+,\s*)?(?:#[\dxA-Fa-f]+,\s*)?" if arm else r"\bj\w+\s+"
    jump = re.compile(opcode + r"(?:0x)?([a-fA-F0-9]+)\b")
    seen = set()
    last_xor = -1
    for line in assembly.splitlines():
        instruction = re.match(r"\s*(?:0x)?([a-fA-F0-9]+):?\s+(.*)", line)
        if not instruction:
            continue
        pc = int(instruction[1], 16)
        seen.add(pc)
        if re.search(r"\beor\b" if arm else r"\bxor\w*", instruction[2]):
            last_xor = pc
        branch = jump.search(instruction[2])
        if branch:
            target = int(branch[1], 16)
            if target in seen and target <= last_xor < pc:
                return True
    return False


def guest_code(text, case, hidden):
    kernels = []
    for block in re.split(r"(?=Compiled method \(c2\))", text):
        title = block.partition("\n")[0]
        if title.startswith("Compiled method (c2)") and "Wasm_" in title and "::run " in title:
            if ("0x" in title) == hidden:
                kernels.append((title, block.split("[/MachCode]")[0]))
    if not kernels:
        raise ValueError(f"missing C2 code for {case} hidden={hidden}")
    arm = platform.machine().lower() in ("arm64", "aarch64")
    expected = [r"\beor\b", r"\bmul\b"] if arm else [r"\bxor\w*", r"\bimul\w*"]
    if case == "suspend":
        expected.append(r"\bror\w*" if arm else r"\bro[lr]\w*")
    else:
        expected.extend([r"\bldr\w*", r"\bstr\w*"] if arm else [r"\bmov\w*"])
    title, block = kernels[-1]
    result = disassemble(block, expected[0])
    for pattern in expected:
        if not re.search(pattern, result):
            raise ValueError(f"{title} missing {pattern}")
    if not has_loop(result, arm):
        raise ValueError(f"{title} missing a backedge around the guest operations")
    return title, result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    for case in ("suspend", "scalar"):
        for policy in ("class", "jit"):
            cmd = command(args.stage, "jvm", args.java)
            cmd[1:1] = ["-XX:-TieredCompilation", "-XX:CompileThreshold=1000",
                        "-XX:CompileCommand=print,io.heapy.kwasm.compiler.Wasm_*::run"]
            text = subprocess.check_output([*cmd, policy, case, "3", "5", "256", "fixed"], text=True)
            label = f"{case}-{policy}"
            (args.output / f"{label}.log").write_text(text)
            title, asm = guest_code(text, case, policy == "jit")
            (args.output / f"{label}.asm").write_text(asm)
            print(label, title)


if __name__ == "__main__":
    main()
