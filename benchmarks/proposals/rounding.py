"""Independent finite-input oracle for the 60 scalar rounding variants.

Use the converted pinned JSON manifest to check upstream expectations and
generate another WAST script. Feed that directory to the proposal TCK.
"""
import argparse
from fractions import Fraction
import json
from math import isqrt
from pathlib import Path
import random
import struct


def width(kind):
    return int(kind[1:])


def parts(kind):
    return (23, 127) if kind == "f32" else (52, 1023)


def sign(kind):
    return 1 << (width(kind) - 1)


def infinity(kind):
    p, e = parts(kind)
    return (2 * e + 1) << p


def exact(kind, bits, unsigned=False):
    if kind[0] == "i":
        bits &= 2 * sign(kind) - 1
        return Fraction(bits if unsigned or bits < sign(kind) else bits - 2 * sign(kind))
    p, bias = parts(kind)
    raw = bits & (sign(kind) - 1)
    if raw >= infinity(kind):
        raise ValueError(f"non-finite operand {kind} {bits:x}")
    exponent, mantissa = divmod(raw, 1 << p)
    if exponent:
        mantissa += 1 << p
    if bits & sign(kind):
        mantissa = -mantissa
    return mantissa * Fraction(2) ** (max(exponent, 1) - p - bias)


def directed(kind, mode, value, root=False, negative_zero=False):
    p, bias = parts(kind)
    negative = value < 0 or value == 0 and negative_zero
    prefix = sign(kind) if negative else 0
    if not value:
        return prefix
    away = mode == ("floor" if negative else "ceil")
    n, d = abs(value.numerator), value.denominator
    e = n.bit_length() - d.bit_length()
    if (n << max(0, -e)) < (d << max(0, e)):
        e -= 1
    if root:
        e //= 2
    if e > bias:
        return prefix | (infinity(kind) - int(not away))
    e = max(e, 1 - bias)
    shift = (p - e) * (2 if root else 1)
    q, remainder = divmod(n << max(0, shift), d << max(0, -shift))
    integral = isqrt(q) if root else q
    inexact = remainder or root and integral**2 != q
    rounded = integral + int(bool(away and inexact))
    return prefix | (((e + bias - 1) << p) + rounded)


def evaluate(name, kind, a, b=None):
    target, operation = name.split(".")
    op, mode, *_ = operation.split("_")
    x = exact(kind, a, name.endswith("_u"))
    neg = bool(a & sign(kind)) if kind.startswith("f") else False
    if b is None:
        return directed(target, mode, x, op == "sqrt", neg)
    y = exact(kind, b)
    if op in ("add", "sub"):
        return directed(target, mode, x + y if op == "add" else x - y, negative_zero=mode == "floor")
    return directed(target, mode, x * y if op == "mul" else x / y, negative_zero=neg != bool(b & sign(kind)))


def literal(kind, raw):
    if kind.startswith("i"):
        return str(raw)
    value = struct.unpack(">f" if kind == "f32" else ">d", raw.to_bytes(width(kind) // 8, "big"))[0]
    return value.hex()


def cases(name, kind, count, rng):
    n = width(kind)
    top = sign(kind)
    if kind.startswith("i"):
        edges = [0, 1, top, top - 1, top + 1, 2 * top - 1]
        edges += [(1 << k) + i for k in (24, 53) if k < n for i in (-1, 1, 3)]
        for a in edges + [rng.getrandbits(n) for _ in range(count)]:
            yield (a,)
        return
    p, bias = parts(kind)
    one = bias << p
    last = infinity(kind) - 1
    edges = [0, 1, 2, 3, (1 << p) - 1, 1 << p, one - 1, one, one + 1, last - 1, last]
    samples = edges + [x | top for x in edges] + [rng.randrange(last + 1) | rng.choice((top, 0)) for _ in range(count)]
    op = name.split(".")[1].split("_")[0]
    if op == "sqrt":
        for a in samples:
            yield (a if a == top else a & (top - 1),)
    elif op in ("demote", "promote"):
        for a in samples:
            yield (a,)
    else:
        for i, a in enumerate(samples):
            for b in (samples[rng.randrange(len(samples))], edges[i % len(edges)] ^ top, a ^ top, a):
                if op != "div" or b not in (0, top):
                    yield a, b


def generate(manifest, output, count):
    commands = json.loads(manifest.read_text())["commands"]
    module, *checks = commands
    assert len(checks) == 85 and module["module_type"] == "text"
    for check in checks:
        action = check["action"]
        args = action["args"]
        result = evaluate(action["field"], args[0]["type"], *(int(a["value"]) for a in args))
        expected = int(check["expected"][0]["value"])
        if result != expected:
            raise ValueError(f"upstream line {check['line']}: computed {result:x}, expected {expected:x}")
    functions = (manifest.parent / module["filename"]).read_text()
    rng = random.Random(20261227)
    program = ["(module quote " + json.dumps(functions).replace(r"\n", r"\0a") + ")"]
    for line in functions.splitlines():
        if "(func " not in line:
            continue
        name = line.split('"')[1]
        kind = line.split("(param $a ")[1][:3]
        target = name[:3]
        for values in cases(name, kind, count, rng):
            result = evaluate(name, kind, *values)
            args = " ".join(f"({kind}.const {literal(kind, x)})" for x in values)
            program.append(f'(assert_return (invoke "{name}" {args}) ({target}.const {literal(target, result)}))')
    output.parent.mkdir(exist_ok=True, parents=True)
    output.write_text("\n".join(program) + "\n")
    print(f"Matched {len(checks)} pinned expectations, generated {len(program) - 1} exact comparisons")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--count", type=int, default=128)
    args = parser.parse_args()
    generate(args.manifest, args.output, args.count)
