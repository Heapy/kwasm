"""Replay a training-derived priority section. The modified inputs are correctness tests only."""

import argparse
import csv
from hashlib import sha256
from math import log2
from pathlib import Path
import shutil
import subprocess
import sys

from compact import MAGIC, Reader, seq, uint, vector

STUDY = Path(__file__).resolve().parents[1] / "module-study"
sys.path.insert(0, str(STUDY))
from measure import check_coverage, command, environment, fields, parse, verify

ARMS = {"original": ("kotlin", "pgo", "priority"), "valid": ("priority",), "truncated": ("priority",)}
BUDGET = 16384


def with_priorities(raw, payload):
    cur = Reader(raw)
    if cur.take(len(MAGIC)) != MAGIC:
        raise ValueError("expected Core")
    while cur.pos < len(raw):
        start = cur.pos
        if cur.take(1) == b"\x0a":
            section = b"\x00" + seq(seq(b"metadata.code.compilation_priority") + payload)
            return raw[:start] + section + raw[start:]
        cur.blob()
    raise ValueError("no code section")


def priorities(raw, profile):
    header, *samples = profile.splitlines()
    if header != f"kwasm-profile-1 {sha256(raw).hexdigest()}":
        raise ValueError("profile and module must match")
    weights = {}
    for sample in samples:
        index, calls, loops = map(int, sample.split())
        if index in weights or min(index, calls, loops) < 0:
            raise ValueError(sample)
        if calls or loops:
            weights[index] = calls + loops
    total = sum(weights.values())
    if not total:
        raise ValueError("empty profile")
    # Optimistic bound. Keep the training order even inside each quantized bucket.
    ranks = sorted(weights, key=lambda i: (-weights[i], i))
    hints = {i: uint(rank) + uint(round(log2(total / weights[i]))) for rank, i in enumerate(ranks)}
    return vector(uint(i) + vector([uint(0) + seq(hints[i])]) for i in sorted(hints))


def prepare(source, dest):
    raw = (source / "guest.wasm").read_bytes()
    profile = source / "guest.profile"
    payload = priorities(raw, profile.read_text())
    for arm, data in (("original", raw), ("valid", with_priorities(raw, payload)),
                      ("truncated", with_priorities(raw, payload[:-1]))):
        inputs = dest / arm / "inputs"
        inputs.mkdir(parents=True, exist_ok=True)
        (inputs / "guest.wasm").write_bytes(data)
        if arm == "original":
            shutil.copyfile(profile, inputs / "guest.profile")
        print(arm, len(data), sha256(data).hexdigest())


def canonical(folder, position, digest):
    registry = f"Guest0_{position}"
    body = {}
    for file in sorted(folder.glob("*.kt")):
        if file.stem == registry or file.stem.startswith("_" + registry + "_"):
            name = file.name.replace(registry, "Guest")
            body[name] = file.read_bytes().replace(registry.encode(), b"Guest").replace(digest.encode(), b"SHA256")
    if len(body) < 2:
        raise ValueError("empty compilation")
    return sha256(b"".join(k.encode() + b"\0" + body[k] for k in sorted(body))).hexdigest()


def build(dest, java, arms):
    root = STUDY.parents[1]
    for arm in arms:
        folder = dest / arm
        subprocess.run([sys.executable, STUDY / "stage.py", folder / "inputs", folder / "stage",
                        "--root", root, "--java", java, "--cases", "compile",
                        "--budget", str(BUDGET), "--policies", *ARMS[arm]], check=True)
        shutil.copytree(STUDY / "build/generated/kwasm", folder / "sources")


def check(dest, java, target):
    rows, code, observed, references = [], {}, {}, {}
    for arm, policies in ARMS.items():
        folder = dest / arm
        inputs = folder / "inputs"
        raw = (inputs / "guest.wasm").read_bytes()
        digest = sha256(raw).hexdigest()
        for policy in ("vm", *policies):
            key = "pgo" if arm == "valid" or policy == "pgo" else "kotlin"
            generated = ""
            if policy != "vm":
                generated = canonical(folder / "sources", policies.index(policy), digest)
                if generated != code.setdefault(key, generated) or code.get("kotlin") == code.get("pgo"):
                    raise ValueError(f"{arm} {policy}: unexpected selection {generated} vs {code}")
            for host in ("jvm", "native"):
                for case in ("compile", "scroll", "layout"):
                    cmd = command(folder / "stage", host, java)
                    out = subprocess.check_output([*cmd, policy, case, "0", "0", "1", "breakdown"],
                                                  text=True, env=environment(inputs))
                    result = parse(out, case, 0)
                    if result["hash"] != digest or result["bytes"] != len(raw):
                        raise ValueError("wrong runtime input")
                    counts = fields(out, "BREAKDOWN")
                    check_coverage(policy, case, counts)
                    expected = references.setdefault(case, (result, counts["source"]))
                    verify(expected[0], dict(result, bytes=expected[0]["bytes"], hash=expected[0]["hash"]), "module")
                    if expected[1] != counts["source"]:
                        raise ValueError("different fuel")
                    if generated:
                        if observed.setdefault((case, key), counts) != counts:
                            raise ValueError(f"{case}: different coverage under {arm}/{policy} on {host}")
                    rows.append(dict(module=arm, sha256=digest, policy=policy, generated=generated, host=host,
                                     case=case, result=result["result"], **counts))
    if not all(observed["compile", arm]["compiled"] > 0 for arm in code):
        raise ValueError("compiled path was never reached")
    with target.open("w", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=rows[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)
    print(len(rows), "checks", code)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("--prepare", type=Path)
    parser.add_argument("--build", nargs="+", choices=ARMS)
    parser.add_argument("--check", type=Path)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    if args.prepare:
        prepare(args.prepare, args.work)
    if args.build:
        build(args.work, args.java, args.build)
    if args.check:
        check(args.work, args.java, args.check)
