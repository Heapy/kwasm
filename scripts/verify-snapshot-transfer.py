"""Compare live portable snapshot bytes across test targets or verify a transfer."""

import argparse
import hashlib
from pathlib import Path
import re

from pinned_wasm import save_evidence, test_output


def snapshots(target, received):
    lines = test_output(target, "GeneratedSpecCorpus").splitlines()
    prefix = "kwasm portable snapshot hex: "
    encoded = [line[len(prefix):] for line in lines if line.startswith(prefix)]
    if len(encoded) != 1 or not re.fullmatch(r"(?:[a-f0-9]{2}){1,4096}", encoded[0]):
        raise SystemExit(f"{target}: missing, duplicate or invalid portable snapshot")
    if received and lines.count("kwasm portable snapshot: restored external bytes") != 1:
        raise SystemExit(f"{target}: did not restore the incoming snapshot")
    results = {"portable.bin": bytes.fromhex(encoded[0])}
    for kind in ("vector", "memory64"):
        name = f"{kind}.bin"
        payload = Path("wasm-tck/build/transfer", target, name).read_bytes()
        if not 65536 < len(payload) <= 131072:
            raise SystemExit(f"{target}: invalid {kind} snapshot size")
        if received and lines.count(f"kwasm {kind} snapshot: restored external bytes") != 1:
            raise SystemExit(f"{target}: did not restore the incoming {kind} snapshot")
        results[name] = payload
    for stop in ("pause", "fuel", "import", "timer", "write"):
        name = f"{stop}.bin"
        payload = Path("wasm-tck/build/transfer", target, name).read_bytes()
        maximum = 131072 if stop in ("timer", "write") else 4096
        if not 0 < len(payload) <= maximum:
            raise SystemExit(f"{target}: invalid {name} snapshot size")
        if received and lines.count(f"kwasm {name} snapshot: restored external bytes") != 1:
            raise SystemExit(f"{target}: did not restore {name}")
        results[name] = payload
    return results


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--write", type=Path, help="save the matching bytes from both producers")
    mode.add_argument("--received", type=Path, help="check the incoming bytes against the receiving test")
    parser.add_argument("--reply-dir", type=Path, help="export bytes captured by one receiving host for the return trip")
    parser.add_argument("targets", nargs="+", help="Gradle TCK tasks or linuxArm64")
    parser.add_argument("--reports", type=Path, help="write per-target JSON evidence")
    args = parser.parse_args()
    targets = [name.removeprefix(":tck:") for name in args.targets]
    if args.reply_dir and (not args.received or len(targets) != 1):
        parser.error("a reply requires one receiving host")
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
        save_evidence(args.reports, target, "snapshots", {
            "mode": "restored" if args.received else "produced",
            "files": {name: {"size": len(data), "sha256": hashlib.sha256(data).hexdigest()}
                      for name, data in actual.items()},
        })
    if args.reply_dir:
        args.reply_dir.mkdir(parents=True, exist_ok=True)
        for name, payload in actual.items():
            (args.reply_dir / name).write_bytes(payload)
    if args.write:
        for name, payload in expected.items():
            path = args.write if name == "portable.bin" else args.write.with_name(name)
            path.write_bytes(payload)


if __name__ == "__main__":
    main()
