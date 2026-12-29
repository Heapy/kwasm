"""Generate diagnostic guests for COREMARK-PROFILE.md with WABT 1.0.42."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess


def inline_scanner(wat):
    start, scanner, end = (wat.index(f"  (func (;{i};)") for i in (7, 8, 9))
    signature, locals_line, body = wat[start:scanner].split("\n", 2)
    if locals_line.count("i32") != 4 or body.count("call 8\n") != 2:
        raise ValueError("unexpected scanner call sites")
    # Function 7 has six parameters and four locals. Reserve ten more slots
    # for function 8 and initialize them on every trip through either loop.
    code = wat[scanner:end].split("\n", 2)[2].rstrip().removesuffix(")")
    code = re.sub(r"local\.(get|set|tee) (\d+)", lambda m: f"local.{m[1]} {10 + int(m[2])}", code)
    code = code.replace("return", "br $done")
    reset = "\n".join(f"i32.const 0\nlocal.set {i}" for i in range(12, 20))
    expansion = f"local.set 11\nlocal.set 10\n{reset}\nblock $done (result i32)\n{code}\nend\n"
    locals_line = locals_line.removesuffix(")") + " i32" * 10 + ")"
    return wat[:start] + signature + "\n" + locals_line + "\n" + body.replace("call 8\n", expansion) + wat[scanner:]


def split_exit(wat):
    # The final merge reaches this suffix only when the sort has finished.
    # The unconditional return makes the following unreachable instruction dead.
    start = wat.index("                local.get 4\n", wat.index("br_if 4 (;@2;)"))
    end = wat.index("                return\n", start) + len("                return\n")
    suffix = wat[start:end]
    if suffix.count("call 12\n") != 1 or len(suffix.splitlines()) != 23:
        raise ValueError("unexpected merge exit")
    return wat[:start] + "i32.const 1\nif\n" + suffix + "unreachable\nend\n" + wat[end:]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixture", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    lock = Path(__file__).resolve().parents[1] / "upstreams.lock.json"
    pin = json.loads(lock.read_text())["sources"]["chasm"]["coreMarkFixture"]
    original = args.fixture.read_bytes()
    if hashlib.sha256(original).hexdigest() != pin["sha256"]:
        raise ValueError("expected the pinned CoreMark module")
    wat = subprocess.check_output(["wasm2wat", args.fixture], text=True)
    inline = inline_scanner(wat)
    args.output.mkdir(parents=True, exist_ok=False)
    for name, text in (("control", wat), ("inline", inline), ("exit", split_exit(wat)), ("both", split_exit(inline))):
        source = args.output / f"{name}.wat"
        source.write_text(text)
        subprocess.run(["wat2wasm", source, "-o", source.with_suffix(".wasm")], check=True)
    if (args.output / "control.wasm").read_bytes() != original:
        raise ValueError("WABT changed the control module")


if __name__ == "__main__":
    main()
