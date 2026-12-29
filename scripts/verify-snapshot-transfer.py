"""Compare live portable snapshot bytes across test targets or verify a transfer."""

import argparse
import hashlib
import json
from pathlib import Path
import re

from pinned_wasm import COMPONENT_IMAGES, CORE_IMAGES, SERVICE_IMAGES, save_evidence, test_output


def snapshots(target, received, http=False, reports=None):
    lines = test_output(target, "GeneratedSpecCorpus").splitlines()
    prefix = "kwasm portable snapshot hex: "
    encoded = [line[len(prefix):] for line in lines if line.startswith(prefix)]
    if len(encoded) != 1 or not re.fullmatch(r"(?:[a-f0-9]{2}){1,4096}", encoded[0]):
        raise SystemExit(f"{target}: missing, duplicate or invalid portable snapshot")
    if received and lines.count("kwasm portable snapshot: restored external bytes") != 1:
        raise SystemExit(f"{target}: did not restore the incoming snapshot")
    results = {"portable.bin": bytes.fromhex(encoded[0])}
    for kind in CORE_IMAGES:
        name = f"{kind}.bin"
        payload = Path("wasm-tck/build/transfer", target, name).read_bytes()
        low, high = (0, 4096) if kind in {"continuation", "handoff", "segment", "descriptor", "numeric"} else (65536, 131072)
        if kind == "threads":
            low, high = 131072, 147456
        if not low < len(payload) <= high:
            raise SystemExit(f"{target}: invalid {kind} snapshot size")
        if received and lines.count(f"kwasm {kind} snapshot: restored external bytes") != 1:
            raise SystemExit(f"{target}: did not restore the incoming {kind} snapshot")
        results[name] = payload
    for stop in COMPONENT_IMAGES:
        name = f"{stop}.bin"
        payload = Path("wasm-tck/build/transfer", target, name).read_bytes()
        maximum = 131072 if stop in ("timer", "write") else 4096
        if not 0 < len(payload) <= maximum:
            raise SystemExit(f"{target}: invalid {name} snapshot size")
        if received and lines.count(f"kwasm {name} snapshot: restored external bytes") != 1:
            raise SystemExit(f"{target}: did not restore {name}")
        results[name] = payload
    records = {}
    if http:
        for minor, guest in SERVICE_IMAGES.items():
            name = f"http-p{minor}.bin"
            payload = Path("wasm-tck/build/transfer", target, name).read_bytes()
            if not 0 < len(payload) <= 16 * 1024 * 1024:
                raise SystemExit(f"{target}: invalid {name} service snapshot size")
            prefix = f"kwasm {name} transfer: {guest} "
            fields = [line[len(prefix):] for line in lines if line.startswith(prefix)]
            pattern = (r"sha256=([a-f0-9]{64}) fuel=(\d+),(\d+) "
                       r"calls=([1-9]\d*)/([a-f0-9]{64}) final=([a-f0-9]{64})")
            match = re.fullmatch(pattern, fields[0]) if len(fields) == 1 else None
            if not match or not 100_000_000 > int(match[2]) > int(match[3]) >= 0:
                raise SystemExit(f"{target}: missing or invalid post-restore request for {guest}")
            if received and lines.count(f"kwasm {name} snapshot: restored external bytes") != 1:
                raise SystemExit(f"{target}: did not restore {name}")
            records[guest] = dict(sha256=match[1], before=int(match[2]), after=int(match[3]),
                                  calls=int(match[4]), imports=match[5], final=match[6])
            results[name] = payload
        save_evidence(reports, target, "http-transfer", records)
    return results, records


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--write", type=Path, help="save the matching bytes from both producers")
    mode.add_argument("--received", type=Path, help="check the incoming bytes against the receiving test")
    parser.add_argument("--reply-dir", type=Path, help="export bytes captured by one receiving host for the return trip")
    parser.add_argument("targets", nargs="+", help="Gradle TCK tasks or linuxArm64")
    parser.add_argument("--http", action="store_true", help="require the two pinned HTTP service snapshots")
    parser.add_argument("--reports", type=Path, help="write per-target JSON evidence")
    args = parser.parse_args()
    targets = [name.removeprefix(":tck:") for name in args.targets]
    if args.reply_dir and (not args.received or len(targets) != 1):
        parser.error("a reply requires one receiving host")
    if args.write and len(set(targets)) < 2:
        parser.error("two different producers are required")
    expected = None
    proof = "http-requests.json"
    reference = None
    if args.http and args.received:
        path = args.received.with_name(proof)
        try:
            reference = json.loads(path.read_text())
        except (OSError, ValueError) as error:
            raise SystemExit(f"{path}: missing or invalid post-restore checks") from error
        if not isinstance(reference, dict):
            raise SystemExit(f"{path}: expected HTTP request observations")
    for target in targets:
        actual, records = snapshots(target, bool(args.received), args.http, args.reports)
        if reference is None:
            reference = records
        if records != reference:
            raise SystemExit(f"{target}: HTTP fuel, guest, imports or final snapshot differ")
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
    mode = "restored and matched" if args.received else "matched"
    print(f"- {len(expected)} portable snapshots {mode} on {', '.join(targets)}")
    if args.reply_dir:
        args.reply_dir.mkdir(parents=True, exist_ok=True)
        for name, payload in actual.items():
            (args.reply_dir / name).write_bytes(payload)
    if args.write:
        for name, payload in expected.items():
            path = args.write if name == "portable.bin" else args.write.with_name(name)
            path.write_bytes(payload)
    if args.http and (args.reply_dir or args.write):
        folder = args.reply_dir or args.write.parent
        (folder / proof).write_text(json.dumps(reference, sort_keys=True, indent=2) + "\n")


if __name__ == "__main__":
    main()
