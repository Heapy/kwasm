"""Compare export-entry images and restore them in cold processes and subsequent stores."""

import argparse
import csv
import hashlib
from pathlib import Path
import re
import statistics

from measure import COUNTS, GUESTS, check_entry, command, environment, execute, fields, order, paired, write
from publish import change

# The two server cases have dedicated mid-loop stops, measured by measure.py --restores.
CASES = [case for case in COUNTS if case not in ("state", "suspend")]
TIMERS = ("coldRestoreNs", "coldResumeNs", "reusedRestoreNs", "reusedResumeNs")


def image_header(text, digest):
    header, = [line for line in text.splitlines() if line.startswith("IMAGE ")]
    match = re.fullmatch(r"IMAGE sha256=(\w+) result=(-?\d+) bytes=(\d+)", header)
    if not match or match[1] != digest or int(match[3]) == 0:
        raise ValueError(f"invalid capture: {header}")
    return int(match[2]), int(match[3])


def replay(text, policy, case, expected):
    sample = {}
    for phase in ("cold", "reused"):
        row = fields(text, phase.upper())
        if row["result"] != expected or min(row["restoreNs"], row["resumeNs"]) <= 0:
            raise ValueError(f"{case}/{policy}: invalid replay {row}")
        check_entry(policy, dict(name=case, compiledEntries=row["entries"]))
        if sample.setdefault("entries", row["entries"]) != row["entries"]:
            raise ValueError(f"{case}/{policy}: inconsistent compiled entries")
        for key in ("restoreNs", "resumeNs"):
            sample[phase + key[0].upper() + key[1:]] = row[key]
    return sample


def run(args, case, hosts):
    base = args.output / case
    base.mkdir()
    guest = GUESTS.get(case, case)
    digest = hashlib.sha256((args.inputs / (guest + ".wasm")).read_bytes()).hexdigest()
    env = environment(args.inputs)
    image = base / "entry.bin"
    expected = None
    for host in hosts:
        commands = {p: command(args.root / args.artifacts[p], host, args.java) + [p, case, "0", "0", "1"]
                    for p in args.policies}
        for p, cmd in commands.items():
            compare = [str(image)] if image.exists() else []
            text, _ = execute([*cmd, "capture", *compare], base / f"{host}-{p}.log", env)
            header = image_header(text, digest)
            if expected is None:
                expected = header
                payload = bytes.fromhex(text.split("IMAGE ", 1)[1].split("\n", 1)[1])
                if len(payload) != header[1]:
                    raise ValueError(f"{case}: incomplete entry image")
                image.write_bytes(payload)
                signature = hashlib.sha256(payload).hexdigest()
            elif header != expected:
                raise ValueError(f"{case}/{p}: different entry state or result")
        trials = {p: [] for p in commands}
        for r in range(args.rounds):
            for p in order(list(commands), r):
                text, _ = execute([*commands[p], "replay", str(image)], base / f"{host}-{r}-{p}.log", env)
                trials[p].append(replay(text, p, case, expected[0]))
        write(base / f"{host}.json", trials)
        for p, series in trials.items():
            entries, = {s["entries"] for s in series}
            row = dict(host=host, case=case, policy=p, rounds=args.rounds, sha256=digest,
                       snapshot=expected[1], snapshotSha256=signature, entries=entries)
            for key in TIMERS:
                row[key] = statistics.median(s[key] for s in series)
                change(row, key, paired(series, trials["vm"], key))
            yield row
        print(host, case, expected[1], signature, flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--policies", nargs="+", choices=("vm", "kernels", "portable"), default=["vm", "kernels", "portable"])
    parser.add_argument("--cases", nargs="+", choices=CASES, default=CASES)
    parser.add_argument("--rounds", type=int, choices=(4, 8, 12, 16), default=8)
    parser.add_argument("--artifact", action="append", default=[], metavar="POLICY=DIRECTORY")
    args = parser.parse_args()
    args.artifacts = dict(vm="vm", kernels="vm", portable="portable")
    args.artifacts.update(item.split("=", 1) for item in args.artifact)
    if "vm" not in args.policies or len(set(args.policies)) != len(args.policies):
        parser.error("require distinct policies including the VM reference")
    args.output.mkdir(parents=True, exist_ok=True)
    with (args.output / "results.csv").open("x", newline="") as out:
        writer = None
        for n, case in enumerate(args.cases):
            for row in run(args, case, args.hosts[::1 if n % 2 == 0 else -1]):
                if writer is None:
                    writer = csv.DictWriter(out, fieldnames=row, lineterminator="\n")
                    writer.writeheader()
                writer.writerow(row)
            out.flush()


if __name__ == "__main__":
    main()
