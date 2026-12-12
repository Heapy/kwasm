"""Compare live portable snapshot bytes across test targets or verify a transfer."""

import argparse
import hashlib
from pathlib import Path
import re

from pinned_wasm import test_output


def snapshot(target, received):
    lines = test_output(target, "GeneratedSpecCorpus").splitlines()
    prefix = "kwasm portable snapshot hex: "
    encoded = [line[len(prefix):] for line in lines if line.startswith(prefix)]
    if len(encoded) != 1 or not re.fullmatch(r"(?:[a-f0-9]{2}){1,4096}", encoded[0]):
        raise SystemExit(f"{target}: missing, duplicate or invalid portable snapshot")
    if received and lines.count("kwasm portable snapshot: restored external bytes") != 1:
        raise SystemExit(f"{target}: did not restore the incoming snapshot")
    return bytes.fromhex(encoded[0])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--write", type=Path, help="save the matching bytes from both producers")
    mode.add_argument("--received", type=Path, help="check the incoming bytes against the receiving test")
    parser.add_argument("targets", nargs="+", help="Gradle TCK tasks or linuxArm64")
    args = parser.parse_args()
    targets = [name.removeprefix(":tck:") for name in args.targets]
    if args.write and len(set(targets)) < 2:
        parser.error("two different producers are required")
    expected = args.received.read_bytes() if args.received else None
    for target in targets:
        actual = snapshot(target, bool(args.received))
        if expected is None:
            expected = actual
        if actual != expected:
            raise SystemExit(f"{target}: portable snapshot bytes differ")
        print(f"- `{target}` portable snapshot ({len(actual)} bytes) SHA-256 `{hashlib.sha256(actual).hexdigest()}`")
    if args.write:
        args.write.write_bytes(expected)


if __name__ == "__main__":
    main()
