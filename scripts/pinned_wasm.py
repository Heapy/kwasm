"""Stage the pinned Wasm 3 scripts and verify the same directory coverage after conversion."""

import argparse
from collections import Counter
from pathlib import Path
import shutil


SCRIPT_COUNTS = {
    ".": 97,
    "bulk-memory": 8,
    "exceptions": 4,
    "gc": 17,
    "memory64": 25,
    "multi-memory": 41,
}
DEFERRED = {"simd", "relaxed-simd"}


def inventory(root, extension, *, staging=False):
    paths = sorted(path.relative_to(root) for path in root.rglob("*." + extension) if path.is_file())
    if staging:
        paths = [path for path in paths if path.parts[0] not in DEFERRED]
    counts = Counter(path.parent.as_posix() for path in paths)
    if counts != SCRIPT_COUNTS:
        raise SystemExit(f"unexpected {extension} coverage under {root}. Expected {SCRIPT_COUNTS}, got {dict(counts)}")
    return paths


def stage(source, destination):
    paths = inventory(source, "wast", staging=True)
    if destination.exists() and any(destination.iterdir()):
        raise SystemExit(f"staging directory must be empty: {destination}")
    for path in paths:
        target = destination / path
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source / path, target)
    if inventory(destination, "wast") != paths:
        raise SystemExit("staged Wasm script paths differ from the pinned input")
    print(f"Staged {len(paths)} scripts from {source}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="pinned spec/test/core directory")
    parser.add_argument("destination", type=Path, help="empty staging directory")
    args = parser.parse_args()
    stage(args.source, args.destination)
