"""Reproduce the staged comparisons. Run builds and measurements in separate invocations."""

import argparse
from dataclasses import dataclass
from pathlib import Path
import subprocess
import sys

HERE = Path(__file__).resolve().parent
ALL = "scalar audio audio-simd state suspend compile layout scroll coremark cli kotlin c-mixer fib"
GENERAL = "compile layout scroll cli c-mixer fib coremark kotlin audio-simd"


@dataclass(frozen=True)
class Comparison:
    cases: str
    policies: str
    binary: str
    hosts: str = "jvm native"
    options: str = ""
    mode: str = "measure"


# Multiple policies in one executable keep all other code and dependencies fixed.
# The separate vm build also tests that no compiler or generated code is required.
GROUPS = {
    "initial": Comparison(ALL, "vm kernels kotlin", "full"),
    "entry": Comparison("scalar audio audio-simd compile layout scroll coremark cli kotlin c-mixer fib procedures binding",
                        "vm kernels portable", "portable", mode="recovery"),
    "ablation": Comparison("scalar audio state", "kotlin no-induction no-invariants no-ranges baseline", "ablation"),
    "jvm": Comparison("scalar suspend state audio", "vm baseline kotlin class jit", "jvm", "jvm", "--restores"),
    "native": Comparison("scalar suspend", "vm baseline kotlin c llvm clang patch", "native", "native", "--restores"),
    "native-audio": Comparison("audio", "vm baseline kotlin c llvm clang", "native", "native"),
    "state": Comparison("state", "vm kotlin globals", "state", options="--restores"),
    "passes": Comparison("procedures", "vm kotlin module no-inline no-constants no-dce no-tables no-checks", "passes"),
    "binding": Comparison("binding", "vm kotlin module no-imports", "passes"),
    "pgo": Comparison("compile layout scroll", "vm kotlin pgo module trained closed hot", "pgo"),
    "core-jit": Comparison("coremark", "vm closed inner jit jit-closed", "core-jit", "jvm"),
    "core-life": Comparison("coremark", "vm closed inner jit jit-closed", "core-jit", "jvm", "--max-calls 64", "lifetime"),
    "jvm-life": Comparison("scalar suspend state", "vm kotlin class jit", "jvm", "jvm", "--max-calls 32768", "lifetime"),
    "native-life": Comparison("scalar suspend", "vm kotlin c llvm clang patch", "native", "native", mode="lifetime"),
    "jvm-alloc": Comparison("scalar", "vm kotlin class jit", "jvm", "jvm", "--alloc", "lifetime"),
    "native-alloc": Comparison("scalar", "vm kotlin c llvm clang patch", "native", "native", "--alloc", "lifetime"),
    "pass-life": Comparison("procedures", "vm kotlin module", "passes", options="--max-calls 512", mode="lifetime"),
    "pass-alloc": Comparison("procedures", "vm kotlin module", "passes", options="--alloc --batch 2", mode="lifetime"),
    "general": Comparison(GENERAL, "vm class closed inner", "loops", "jvm"),
    "general-native": Comparison(GENERAL, "vm closed inner", "loops", "native"),
}


def artifact(group, policy):
    if policy in ("vm", "kernels"):
        return "vm"
    if group.binary == "loops" and policy == "class":
        return "direct"
    return group.binary


def invoke(script, *args):
    subprocess.run([sys.executable, HERE / f"{script}.py", *args], check=True)


def build(args):
    groups = [GROUPS[name] for name in args.groups]
    selected = {artifact(group, p) for group in groups for p in group.policies.split()}
    builds = {"vm": dict(hosts="jvm native", cases=[], policies=["vm"])}
    # Always build each comparison binary in full, even when running just one workload.
    for group in GROUPS.values():
        for policy in group.policies.split():
            name = artifact(group, policy)
            if name == "vm" or name not in selected:
                continue
            spec = builds.setdefault(name, dict(hosts=group.hosts, cases=[], policies=[]))
            if group.hosts != spec["hosts"]:
                spec["hosts"] = "jvm native"
            spec["cases"].extend(case for case in group.cases.split() if case not in spec["cases"])
            if policy not in spec["policies"]:
                spec["policies"].append(policy)
    for name, spec in builds.items():
        dest = args.run / name
        options = []
        if name == "vm":
            options = ["--prepare"]
        else:
            options = ["--cases", *spec["cases"]]
        if name == "pgo":
            invoke("train", args.run / "vm", args.inputs, "--java", args.java)
            options += ["--budget", "16384"]
        invoke("stage", args.inputs, dest, "--java", args.java, "--root", args.root,
               "--hosts", *spec["hosts"].split(), "--policies", *spec["policies"], *options)


def measure(args):
    for name in args.groups:
        group = GROUPS[name]
        output = args.run / "results" / name
        policies = group.policies.split()
        paths = [f"--artifact={p}={artifact(group, p)}" for p in policies]
        print(name, flush=True)
        invoke(group.mode, args.run, args.inputs, output, "--java", args.java, "--rounds", str(args.rounds),
               "--hosts", *group.hosts.split(), "--cases", *group.cases.split(), "--policies", *policies,
               *paths, *group.options.split())
        if group.mode == "measure":
            invoke("publish", output, args.run / f"{name}.csv")
        else:
            (args.run / f"{name}.csv").write_bytes((output / "results.csv").read_bytes())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("build", "measure"))
    parser.add_argument("inputs", type=Path)
    parser.add_argument("run", type=Path)
    parser.add_argument("--root", type=Path, default=Path.cwd())
    parser.add_argument("--java", default="java")
    parser.add_argument("--groups", nargs="+", choices=GROUPS, default=list(GROUPS))
    parser.add_argument("--rounds", type=int, choices=(4, 8, 12, 16), default=8)
    args = parser.parse_args()
    if args.mode == "build":
        build(args)
    else:
        measure(args)


if __name__ == "__main__":
    main()
