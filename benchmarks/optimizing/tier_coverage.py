"""Confirm execution in a separate process against an existing stepped trace."""

import argparse
import hashlib
from pathlib import Path

from profiles import HERE, CASES, GUESTS, launch, read, check_run, table


def rows(data, source, tier, unused=False):
    (spent, _, result), = data["RESULT"]
    if source["RESULT"] != [[spent, spent, result]]:
        raise ValueError(f"{tier}: different result or fuel")
    observed = []
    for key, kind, entries, done, paid, missing, refused, exits, buckets, name in data["REGION"]:
        if kind == tier:
            if int(entries) != int(exits) + int(done):
                raise ValueError(f"{tier}/{key}: incomplete transitions")
            observed.append([key, name, entries, done, paid, missing, refused, exits, buckets,
                             round(100 * int(paid) / int(spent), 5)])
    if unused:
        if observed or data.get("MANAGED"):
            raise ValueError(f"{tier}: unexpected use on cold control")
        return [["-", "-", 0, 0, 0, 0, 0, 0, "", 0]]
    if not any(int(row[4]) > 0 for row in observed):
        raise ValueError(f"{tier}: optimized path never ran")
    return observed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("profiles", type=Path, help="directory with the corresponding source.tsv files")
    parser.add_argument("output", type=Path)
    parser.add_argument("--build", type=Path, default=HERE / "build")
    parser.add_argument("--java", default="java")
    parser.add_argument("--warmups", type=int, default=1)
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--cases", nargs="+", choices=(*CASES, "plugin"), default=("kotlin", "kotlin-echo", "compile"))
    parser.add_argument("--policy", default="indexed")
    parser.add_argument("--cold-control", nargs="+", choices=CASES, default=[])
    parser.add_argument("--tier", default="Indexed")
    parser.add_argument("--report", action="store_true")
    args = parser.parse_args()
    seen, report, managed = {}, [], []
    for case in args.cases:
        guest = "kotlin" if case == "kotlin-echo" else GUESTS.get(case, case)
        digest = hashlib.sha256((args.inputs / (guest + ".wasm")).read_bytes()).hexdigest()
        for host in args.hosts:
            source = read(args.profiles / host / case / "source.tsv")
            check_run(source, case, digest, "source")
            data, _ = launch(args, host, case, digest, "tier-" + args.policy)
            unused = case in args.cold_control
            values = rows(data, source, args.tier, unused)
            if args.policy.startswith(("reg-", "aot-")):
                (mode, reused, prepare, bind, program), = data["INSTALL"]
                if mode != args.policy or reused != "false" or (int(program) > 0) != mode.startswith("reg-"):
                    raise ValueError(f"{case}: wrong installed policy")
                counts = [0] * 6 if unused else list(map(int, data["MANAGED"][0]))
                operations, _, checks, _, inlined, retained = counts
                if not unused and (not operations or retained or bool(checks) != (mode.split("-")[1] != "dispatch")
                                   or bool(inlined) != mode.endswith("-inline")):
                    raise ValueError(f"{case}: missing path or leaked roots {counts}")
                if seen.setdefault((case, "counts"), counts) != counts:
                    raise ValueError(f"{case}: different managed statistics")
                managed.append([host, case, digest, mode, *counts, prepare, bind, program])
            if seen.setdefault(case, values) != values:
                raise ValueError(f"{case}: different coverage across hosts")
            print(host, case, "completed", sum(int(r[3]) for r in values),
                  "paid", sum(int(r[4]) for r in values), "refused", sum(int(r[6]) for r in values), flush=True)
            report.extend([host, case, digest, args.policy, *r] for r in values)
    if managed:
        table(args.output / (args.policy + "-managed.csv"),
              "policy operations readMisses checks targetMisses inlined retained prepareNs bindNs registerBytes", managed)
    table(args.output / (args.policy + "-coverage.csv"),
          "policy region name entries completed paid noPlan refused exits lengths paidPct", report)


if __name__ == "__main__":
    main()
