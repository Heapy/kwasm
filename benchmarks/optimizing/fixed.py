"""Audit paid regions on the register VM, JVM bytecode and Kotlin AOT."""

import argparse
from copy import copy
import hashlib
from pathlib import Path

from profiles import HERE, launch, read, table
from call_report import coverage


def compare(register, actual):
    if not actual or not set(actual).issubset(register):
        raise ValueError(f"unmatched register sites {actual.keys() - register.keys()}")
    for region, stats in actual.items():
        if not stats[0] or not stats[1] or stats[:3] != register[region][:3]:
            raise ValueError(f"unmatched work at {region} {stats} vs {register[region]}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("profiles", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--build", type=Path, default=HERE / "build")
    parser.add_argument("--expanded", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--report", action="store_true")
    args = parser.parse_args()
    args.warmups = 1
    totals, sites = [], []
    for case in ("coremark", "kotlin"):
        digest = hashlib.sha256((args.inputs / (case + ".wasm")).read_bytes()).hexdigest()
        expected = {}
        for host in args.hosts:
            source = read(args.profiles / host / case / "source.tsv")
            if source["PROFILE"] != [[digest, "0", "0"]]:
                raise ValueError("unmatched source digest")
            policies = ["vm", "folded", "fixed-aot"]
            if host == "jvm":
                policies.append("fixed-class")
            if args.expanded:
                policies.append("expanded")
            baseline = {}
            for policy in policies:
                params = copy(args)
                if policy == "expanded":
                    params.build = args.expanded
                    params.output = args.output / policy
                mode = "tier-" + ("vm" if policy == "expanded" else policy)
                data, _ = launch(params, host, case, digest, mode)
                (fields, register, compiled), _ = coverage(source, data, policy)
                (planned, overflow, *sizes), = data["CACHE"]
                if policy == "vm":
                    baseline = register
                    default = fields
                if compiled or policy.startswith("fixed-"):
                    compare(baseline, compiled)
                    if expected.setdefault("fixed", compiled) != compiled:
                        raise ValueError(f"{host}/{policy}: different sets of compiled regions")
                    if {**compiled, **register} != baseline or set(compiled) & set(register):
                        raise ValueError(f"{host}/{policy}: other work moved between tiers")
                elif baseline != register or default != fields:
                    raise ValueError(f"{host}/{policy}: failed to hold VM coverage fixed")
                if expected.setdefault(policy, (fields, register)) != (fields, register):
                    raise ValueError(f"{host}/{policy}: different charges")
                for key, counts in compiled.items():
                    sites.append([host, case, digest, policy, key, *counts])
                prepare, bind = "", ""
                if data["INSTALL"]:
                    (_, _, prepare, bind, _), = data["INSTALL"]
                totals.append([host, case, digest, policy, *fields[:6], planned, overflow, *sizes, prepare, bind])
                print(host, case, policy, *fields[:6], "overflow", overflow, flush=True)
    table(args.output / "fixed.csv",
          "policy total fast register entries paid exits planned overflow codeBytes siteBytes prepareNs bindNs", totals)
    table(args.output / "fixed-sites.csv", "policy site entries paid exits refused", sites)


if __name__ == "__main__":
    main()
