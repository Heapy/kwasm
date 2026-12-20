"""Compare live portable snapshot bytes across test targets or verify a transfer."""

import argparse
import hashlib
from pathlib import Path
import re

from pinned_wasm import test_output


def snapshots(target, received):
    lines = test_output(target, "GeneratedSpecCorpus").splitlines()
    prefix = "kwasm portable snapshot hex: "
    encoded = [line[len(prefix):] for line in lines if line.startswith(prefix)]
    if len(encoded) != 1 or not re.fullmatch(r"(?:[a-f0-9]{2}){1,4096}", encoded[0]):
        raise SystemExit(f"{target}: missing, duplicate or invalid portable snapshot")
    if received and lines.count("kwasm portable snapshot: restored external bytes") != 1:
        raise SystemExit(f"{target}: did not restore the incoming snapshot")
    vector = Path("wasm-tck/build/transfer", target, "vector.bin").read_bytes()
    if not 65536 < len(vector) <= 131072:
        raise SystemExit(f"{target}: invalid vector snapshot size")
    if received and lines.count("kwasm vector snapshot: restored external bytes") != 1:
        raise SystemExit(f"{target}: did not restore the incoming vector snapshot")
    return {"portable.bin": bytes.fromhex(encoded[0]), "vector.bin": vector}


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
    expected = None
    for target in targets:
        actual = snapshots(target, bool(args.received))
        if expected is None:
            expected = actual if not args.received else {
                name: (args.received if name == "portable.bin" else args.received.with_name(name)).read_bytes()
                for name in actual
            }
        for name, payload in actual.items():
            if payload != expected[name]:
                raise SystemExit(f"{target}: {name} bytes differ")
            print(f"- `{target}` {name} ({len(payload)} bytes) SHA-256 `{hashlib.sha256(payload).hexdigest()}`")
    if args.write:
        for name, payload in expected.items():
            path = args.write if name == "portable.bin" else args.write.with_name(name)
            path.write_bytes(payload)


if __name__ == "__main__":
    main()
