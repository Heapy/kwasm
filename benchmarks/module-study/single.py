"""Build and measure one shipping policy and one guest binary per host artifact."""

import argparse
from copy import copy
from dataclasses import dataclass, replace
from pathlib import Path

from matrix import invoke
from measure import GUESTS


@dataclass(frozen=True)
class Group:
    cases: str
    policies: str
    hosts: str = "jvm native"
    max_calls: int = 16384


GROUPS = {
    "guests": Group("audio-simd compile layout scroll cli kotlin c-mixer fib", "vm kernels kotlin"),
    "jvm": Group("scalar suspend audio", "vm kotlin class jit", "jvm", 32768),
    "jvm-state": Group("state", "vm kotlin globals class jit", "jvm", 32768),
    "native": Group("scalar suspend", "vm kotlin c llvm clang patch", "native"),
    "native-audio": Group("audio", "vm kotlin c llvm clang", "native"),
    "procedures": Group("procedures binding", "vm kotlin module", max_calls=512),
    "native-state": Group("state", "vm kotlin globals", "native"),
    "core-jvm": Group("coremark", "vm kotlin closed inner class jit jit-closed", "jvm", 64),
    "core-native": Group("coremark", "vm kotlin closed inner", "native", 64),
}


def lifetime_groups(name):
    """Keep the original packages but cap long-running guests separately."""
    group = GROUPS[name]
    label = f"single-{name}-life"
    if name != "guests":
        return {label: group}
    return {
        f"{label}-{limit}": replace(group, cases=cases, max_calls=limit)
        for limit, cases in ((16384, "audio-simd layout scroll c-mixer"), (128, "compile"), (32, "kotlin"), (8, "fib"))
    }


def run(args, name):
    if args.mode == "lifetime":
        for label, group in lifetime_groups(name).items():
            compare(args, name, label, group)
    else:
        compare(args, name, f"single-{name}", GROUPS[name])


def compare(args, name, label, group):
    hosts = group.hosts.split()
    policies = group.policies.split()
    # Kernel installation is a runtime option in the VM binary.
    artifacts = {p: "vm" if p == "kernels" else p for p in policies}
    base = args.run / "single" / name
    stage = base / "hosts"
    if args.mode == "build":
        guests = dict.fromkeys(GUESTS.get(case, case) for case in group.cases.split())
        output = base / "cost"
        invoke("build_cost", args.root, args.inputs, output, "--stage", stage, "--rounds", str(args.rounds or 4),
               "--hosts", *hosts, "--guests", *guests, "--policies", *dict.fromkeys(artifacts.values()))
        publish = ["--build"]
        label = f"{name}-build"
    else:
        output = args.run / "results" / label
        paths = [f"--artifact={p}={folder}/{{guest}}" for p, folder in artifacts.items()]
        options = ["--max-calls", str(group.max_calls)] if args.mode == "lifetime" else ["--restores"]
        logging = "--resume" if args.resume else "--checkpoint"
        invoke(args.mode, stage, args.inputs, output, logging, "--java", args.java, "--rounds", str(args.rounds or 8),
               "--hosts", *hosts, "--cases", *group.cases.split(), "--policies", *policies, *options, *paths)
        if args.mode == "lifetime":
            (args.run / f"{label}.csv").write_bytes((output / "results.csv").read_bytes())
            return
        publish = []
    invoke("publish", output, args.run / f"{label}.csv", *publish)
    invoke("publish", output, args.run / f"{label}-vs-kotlin.csv", *publish, "--reference", "kotlin")


def schedule(args):
    # Complete a forward/reverse pair for every package before extending the
    # series. build_cost reads the completed trials back on the next pass.
    if args.mode == "build" and args.rounds != 2:
        first = copy(args)
        first.rounds = 2
        yield first
    yield args


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("build", "measure", "lifetime"))
    parser.add_argument("inputs", type=Path)
    parser.add_argument("run", type=Path)
    parser.add_argument("--root", type=Path, default=Path.cwd())
    parser.add_argument("--java", default="java")
    parser.add_argument("--groups", nargs="+", choices=GROUPS)
    parser.add_argument("--rounds", type=int, choices=(2, 4, 8, 12, 16))
    parser.add_argument("--resume", action="store_true", help="reuse finished processes of the same experiment")
    args = parser.parse_args()
    if args.mode != "build" and args.rounds == 2:
        parser.error("two rounds are only supported for build pairs")
    for batch in schedule(args):
        for name in args.groups or GROUPS:
            print(name, batch.rounds or (4 if batch.mode == "build" else 8), flush=True)
            run(batch, name)


if __name__ == "__main__":
    main()
