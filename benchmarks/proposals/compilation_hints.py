"""Audit custom-section availability on unmodified Core inputs."""

import argparse
import csv
import hashlib
from pathlib import Path
from compact import MAGIC, Reader

HINTS = ("compilation_priority", "instr_freq", "call_targets")


def inspect(root, path):
    raw = path.read_bytes()
    source = Reader(raw)
    if source.take(len(MAGIC)) != MAGIC:
        raise ValueError(f"{path} is not a Core module")
    found = {name: 0 for name in HINTS}
    count = 0
    while source.pos < len(raw):
        kind = source.take(1)[0]
        size = source.read()
        end = source.pos + size
        if end > len(raw):
            raise ValueError(path)
        if kind == 0:
            count += 1
            section = source.blob().decode("utf-8")
            if source.pos > end:
                raise ValueError(path)
            if section.startswith("metadata.code."):
                name = section.removeprefix("metadata.code.")
                if name in found:
                    found[name] += 1
        source.pos = end
    return dict(module=path.relative_to(root).as_posix(), sha256=hashlib.sha256(raw).hexdigest(),
                bytes=len(raw), custom=count, **found)


def audit(target, roots):
    rows = []
    for group, root in roots:
        for path in sorted(root.rglob("*.wasm")):
            rows.append(dict(group=group, **inspect(root, path)))
    if not rows:
        raise ValueError("no Core modules")
    target.parent.mkdir(exist_ok=True, parents=True)
    with target.open("w", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=rows[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)
    print(len(rows), "modules,", len({row["sha256"] for row in rows}), "distinct")
    for field in ("bytes", "custom", *HINTS):
        print(field, sum(row[field] for row in rows))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", type=Path)
    parser.add_argument("roots", type=Path, nargs="+")
    args = parser.parse_args()
    audit(args.target, [(f"corpus-{i + 1}", root) for i, root in enumerate(args.roots)])
