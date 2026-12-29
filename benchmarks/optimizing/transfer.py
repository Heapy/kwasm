"""Cross live-reference and nested callee checkpoints and resume in a fresh VM."""

import argparse
import hashlib
import json
from pathlib import Path
import subprocess

from profiles import HERE, command


def run(cmd, marker):
    text = subprocess.check_output(cmd, text=True, timeout=120)
    row, = [line.split("\t")[1:] for line in text.splitlines() if line.startswith(marker + "\t")]
    return row


def verify(commands, folder, child=False):
    folder.mkdir(parents=True, exist_ok=True)
    records = []
    for poll in (("call", "backedge", "child") if child else ("call", "backedge")):
        image, balance = None, None
        kind = "child" if poll == "child" else "image"
        producers = ["inline", "shared"] if poll == "child" else ["reg", "aot"]
        for host, cmd in commands.items():
            for mode in producers:
                fuel, payload = run([*cmd, kind, mode, "backedge" if poll == "child" else poll], "IMAGE")
                if image is None:
                    image, balance = payload, fuel
                if (payload, fuel) != (image, balance):
                    raise ValueError(f"{host}/{mode}/{poll}: divergent producer")
        raw = bytes.fromhex(image)
        (folder / (poll + ".snapshot")).write_bytes(raw)
        for host, cmd in commands.items():
            if run([*cmd, kind, "restore", image], "RESUMED") != [balance]:
                raise ValueError(f"{host}/{poll}: VM did not restore result and balance")
        record = dict(poll=poll, bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest(),
                      fuel=int(balance), hosts=list(commands), producers=producers, receiver="vm")
        records.append(record)
        print(record)
    if len(set(r["sha256"] for r in records)) != len(records):
        raise ValueError("different checkpoints produced identical state")
    (folder / "transfer.json").write_text(json.dumps(records, indent=2) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--build", type=Path, default=HERE / "build")
    parser.add_argument("--java", default="java")
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--child", action="store_true", help="also interrupt an inlined or shared callee")
    parser.add_argument("--runner", action="append", default=[], help="label=path for additional platform wrappers")
    args = parser.parse_args()
    commands = {host: command(args, host) for host in args.hosts}
    for item in args.runner:
        name, path = item.split("=", 1)
        if name in commands:
            parser.error(f"duplicate host {name}")
        commands[name] = [path]
    verify(commands, args.output, args.child)


if __name__ == "__main__":
    main()
