"""Aggregate identical cached / on-demand JVM and Native graphs on validated module operands."""

import argparse
from collections import defaultdict
import csv
import hashlib
import json
from pathlib import Path
import subprocess

HERE = Path(__file__).resolve().parent
COUNTERS = "functions bodies maps graphs plans managed managedRows managedCalls terminalPlans terminalFlows".split()
VALID = ("module", "module_definition", "assert_uninstantiable", "assert_unlinkable")


def corpus(root):
    modules, extra = [], []
    for path in sorted(root.rglob("*.json")):
        for command in json.loads(path.read_bytes())["commands"]:
            kind = command["type"]
            if kind not in VALID or not command["filename"].endswith(".wasm"):
                continue
            guest = path.parent / command["filename"]
            if not guest.resolve().is_relative_to(root.resolve()) or not guest.is_file():
                raise ValueError(f"{guest}: missing or outside corpus")
            (modules if kind == "module" else extra).append((kind, guest))
    if not modules:
        raise ValueError("empty Core corpus")
    return sorted(modules) + extra


def manifest(inputs):
    return [[kind, path.name, hashlib.sha256(path.read_bytes()).hexdigest()] for kind, path in inputs]


def aggregate(inputs, output):
    if len(inputs) != len(output):
        raise ValueError(f"expected {len(inputs)} rows, got {len(output)}")
    totals = defaultdict(lambda: [0] * (1 + len(COUNTERS)))
    digests = defaultdict(hashlib.sha256)
    for (group, path), line in zip(inputs, output):
        name, *words = line.split()
        if path.name != name:
            raise ValueError(f"wrong module {name}, expected {path}")
        fields = dict(word.split("=", 1) for word in words)
        for i, count in enumerate([1, *(int(fields[c]) for c in COUNTERS)]):
            totals[group][i] += count
        digests[group].update(hashlib.sha256(path.read_bytes()).digest())
        digests[group].update((line + "\n").encode())
    for name in sorted(totals):
        yield [name, *totals[name], digests[name].hexdigest()]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--corpus", type=Path, default=Path("wasm-tck/build/generated/tck"))
    parser.add_argument("--tools", default="wasm-tools")
    parser.add_argument("--report", action="store_true", help="reuse the checked raw scan")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    inputs = []
    for name, wat in (("views", HERE.parents[1] / "wasm-compiler/src/jvmFixtureGenerator/string-views.wat"),
                      ("allocation", HERE / "allocation.wat")):
        path = args.output / (name + ".wasm")
        if not args.report:
            subprocess.run([args.tools, "parse", wat, "-o", path], check=True)
        inputs.append((name, path))
    inputs.extend((p.stem, p) for p in sorted(args.inputs.glob("*.wasm")))
    inputs.extend(corpus(args.corpus))
    raw = args.output / "scan.txt"
    inventory = args.output / "inputs.json"
    if not args.report:
        with inventory.open("x") as stream:
            json.dump(manifest(inputs), stream, indent=2)
        with raw.open("x") as stream:
            subprocess.run(["bash", HERE.parent / "tools/ir-check/run.sh", *(p for _, p in inputs)],
                           check=True, stdout=stream)
    if json.loads(inventory.read_text()) != manifest(inputs):
        raise ValueError("the IR corpus changed since the scan")
    rows = list(aggregate(inputs, raw.read_text().splitlines()))
    with (args.output / "ir.csv").open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow(["case", "modules", *COUNTERS, "sha256"])
        writer.writerows(rows)
    print(f"{len(inputs)} modules, {sum(row[4] for row in rows)} stack maps")


if __name__ == "__main__":
    main()
