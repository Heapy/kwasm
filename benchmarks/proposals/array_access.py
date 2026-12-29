"""Generate matched linear-memory and GC-array operations for the proposal TCK."""
import argparse
from pathlib import Path
import subprocess


ELEMENTS = {"i8": 1, "i16": 2, "i32": 4, "i64": 8, "f32": 4, "f64": 8, "v128": 16}
CONSTANTS = {
    "i32": "i32.const 0xa39cb5ff",
    "i64": "i64.const 0xefd1e533a39cb5ff",
    "f32": "f32.const -nan:0x42",
    "f64": "f64.const -0x1.1234568765abcp-100",
    "v128": "v128.const i64x2 0x1122334455667788 0x99aabbccddeeff00",
}


def operations():
    for ty in CONSTANTS:
        yield f"{ty}.load", ELEMENTS[ty]
        yield f"{ty}.store", ELEMENTS[ty]
    for ty in ("i32", "i64"):
        for n in range(3 if ty == "i64" else 2):
            size = 1 << n
            for suffix in ("s", "u"):
                yield f"{ty}.load{size * 8}_{suffix}", size
            yield f"{ty}.store{size * 8}", size
    for width in (8, 16, 32, 64):
        for op in ("load", "store"):
            yield f"v128.{op}{width}_lane", width // 8
        yield f"v128.load{width}_splat", width // 8
        if width >= 32:
            yield f"v128.load{width}_zero", width // 8
        if width <= 32:
            for suffix in ("s", "u"):
                yield f"v128.load{width}x{64 // width}_{suffix}", 8


def compare(ty, left, right):
    if ty == "v128":
        return f"{left} {right} v128.xor v128.any_true"
    cast = f" i{ty[1:]}.reinterpret_{ty}" if ty[0] == "f" else ""
    return f"{left}{cast} {right}{cast} i{ty[1:]}.ne"


def program(element):
    count = 64 // ELEMENTS[element]
    data = "".join(f"\\{(i * 73 + 37) & 255:02x}" for i in range(64))
    lines = ["(module", f"  (type $a (array (mut {element})))", "  (memory 1)",
             '  (global $array (mut (ref null $a)) (ref.null $a))', f'  (data "{data}")',
             '  (func (export "init")',
             '    i32.const 0 i32.const 0 i32.const 64 memory.init 0',
             f'    i32.const 0 i32.const {count} array.new_data $a 0 global.set $array)',
             '  (func (export "different") (result i32) i32.const 0']
    # Compare every element via ordinary array.get and memory load, independent
    # of the instructions being tested. This catches partial stores on a trap.
    narrow = element in ("i8", "i16")
    get = "array.get_u" if narrow else "array.get"
    load = f"i32.load{element[1:]}_u" if narrow else f"{element}.load"
    for i in range(count):
        fields = f"global.get $array i32.const {i} {get} $a"
        memory = f"i32.const {i * ELEMENTS[element]} {load}"
        lines.append("    " + compare("i32" if narrow else element, fields, memory) + " i32.or")
    lines.append("  )")
    checks = []
    calls = []
    for op, size in operations():
        ty = op.split(".")[0]
        store = ".store" in op
        extra = CONSTANTS[ty] if store or op.endswith("_lane") else ""
        lane = f" {16 // size - 1}" if op.endswith("_lane") else ""
        address = f"local.get 0 {extra}"
        args = f"offset=1 align=1{lane}"
        left = f"global.get $array {address} {op} (type $a) {args}"
        right = f"{address} {op} {args}"
        body = f"{left} {right} i32.const 0" if store else compare(ty, left, right)
        lines.append(f'  (func (export "{op}") (param i32) (result i32) {body})')
        checks.append(f'(assert_trap (invoke "{op}" (i32.const -1)) "null reference")')
        for index in (0, 2, 63 - size):
            calls.append(f'(assert_return (invoke "{op}" (i32.const {index})) (i32.const 0))')
            if store:
                calls.append('(assert_return (invoke "different") (i32.const 0))')
        for index in (64 - size, -1):
            calls.append(f'(assert_trap (invoke "{op}" (i32.const {index})) "out of bounds array access")')
            if store:
                calls.append('(assert_return (invoke "different") (i32.const 0))')
    assert len(checks) == 45
    return "\n".join(lines + [")", *checks, '(assert_return (invoke "init"))', *calls, ""])


def generate(root, tools):
    root.mkdir(exist_ok=True, parents=True)
    total = 0
    for name in ELEMENTS:
        script = program(name)
        module = script.partition("\n(assert_")[0].encode()
        subprocess.run([tools, "validate", "--features", "multibyte-array-access"], input=module, check=True)
        (root / f"{name}.wast").write_text(script)
        total += 1 + script.count("(assert_")
    print(f"{len(ELEMENTS)} validated modules, {total} commands")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--tools", default="wasm-tools")
    args = parser.parse_args()
    generate(args.directory, args.tools)
