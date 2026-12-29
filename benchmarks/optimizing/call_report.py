"""Audit matched calls, unpaid exits and independently profiled VM work before timing."""

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path

from profiles import HERE, GUESTS, launch, read, check_run, table


def placements(data):
    stream = []
    for i, (ordinal, args) in enumerate(data["PLACE"]):
        values = [int(x) for x in args.split(",")]
        if int(ordinal) != i or len(values) != 5:
            raise ValueError(f"invalid placement at {i}")
        stream.append(values)
    if len(stream) != 119:
        raise ValueError("incomplete placement stream")
    return stream


def coverage(source, data, policy):
    (total, total_fast, result), = data["RESULT"]
    if source.get("PLACE") and placements(source) != placements(data):
        raise ValueError(f"{policy}: different UI arguments")
    if source["RESULT"] != [[total, total, result]]:
        raise ValueError(f"{policy}: stepped fuel or result mismatch")
    rows = data["REGION"]
    register, compiled = {}, {}
    for key, tier, entered, done, paid, missing, refused, exited, buckets, name in rows:
        if int(entered) != int(exited) + int(done):
            raise ValueError(f"{policy}: unbalanced transitions at {key}")
        if tier in ("Register", "Compiled") and int(entered):
            region = register if tier == "Register" else compiled
            if key in region:
                raise ValueError(f"{policy}: duplicate counter at {key}")
            region[key] = (int(entered), int(paid), int(exited), int(refused))
    ops = Counter()
    for owner, body, pc, op, count in data["EXIT"]:
        if owner in compiled:
            ops[op] += int(count)
    entries, paid, exits, refused = (sum(r[i] for r in compiled.values()) for i in range(4))
    if sum(ops.values()) != exits:
        raise ValueError(f"{policy}: unattributed exit or overlapping owners")
    (nested, missed, inside, slots), = data.get("PROCEDURE") or [[0] * 4]
    nested, missed, inside, slots = map(int, (nested, missed, inside, slots))
    if not 0 <= inside <= paid <= int(total_fast) <= int(total) or not 0 <= missed <= nested or slots > 128:
        raise ValueError(f"{policy}: invalid nested charge or workspace")
    if policy.startswith(("typed-", "edge-", "layout-", "outer-", "recursive")):
        (mode, reused, prepare, bind, size), = data["INSTALL"]
        if mode != policy or reused != "false" or not paid:
            raise ValueError(f"{policy}: no compiled work")
        linked = policy.split("+")[0] not in (
            "edge-dispatch", "edge-small", "layout-dispatch", "outer-dispatch", "outer-reg", "recursive",
        )
        if linked != bool(nested) or linked != bool(inside):
            raise ValueError(f"{policy}: unexpected child count {nested}")
    else:
        prepare, bind = "", ""
    encoded = ",".join(f"{key}={ops[key]}" for key in sorted(ops, key=int))
    active = {k: v for k, v in register.items() if v[1]}
    fields = [total, total_fast, sum(r[1] for r in active.values()), entries, paid, exits, refused,
              nested, missed, inside, slots, encoded]
    return (fields, active, compiled), [prepare, bind]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("profiles", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--build", type=Path, default=HERE / "build")
    parser.add_argument("--java", default="java")
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--case", required=True, choices=["coremark", "kotlin", "scroll", "fib", "compile"])
    parser.add_argument("--policies", required=True, nargs="+")
    parser.add_argument("--warmups", type=int, default=1)
    parser.add_argument("--report", action="store_true")
    args = parser.parse_args()
    case = args.case
    digest = hashlib.sha256((args.inputs / (GUESTS.get(case, case) + ".wasm")).read_bytes()).hexdigest()
    outputs, details, matched = [], [], {}
    for host in args.hosts:
        path = args.profiles / host / case / "source.tsv"
        if path.is_file() and case != "scroll":
            source = read(path)
            check_run(source, case, digest, "source")
        else:
            source, _ = launch(args, host, case, digest, "source")
        if case == "scroll":
            stream = placements(source)
            if matched.setdefault("positions", stream) != stream:
                raise ValueError("source UI arguments differ across hosts")
            (args.output / "placements.json").write_text(json.dumps(stream, separators=(",", ":")) + "\n")
        for policy in args.policies:
            mode = "tier-" + policy
            data, _ = launch(args, host, case, digest, mode)
            counters, timing = coverage(source, data, policy)
            if matched.setdefault(policy, counters) != counters:
                raise ValueError(f"{policy}: host statistics differ")
            fields, register, compiled = counters
            print(host, case, policy, *fields[:11], flush=True)
            outputs.append([host, case, digest, policy, *fields, *timing])
            for tier, regions in (("Compiled", compiled), ("Register", register)):
                for key in sorted(regions):
                    details.append([host, case, digest, policy, tier, key, *regions[key]])
    if "terminal" in matched and case == "coremark":
        new = matched["terminal"][1].keys() - matched["vm"][1].keys()
        if not new:
            raise ValueError("terminal projection did not admit any loop")
        for policy, (_, register, _) in matched.items():
            if "terminal" in policy.split("+") and not new.issubset(register):
                raise ValueError(f"{policy}: displaced a sibling loop")
    table(args.output / (case + "-calls.csv"),
          "policy total fast register entries paid exits refused calls missed inside slots exitOpcodes prepareNs bindNs",
          outputs)
    table(args.output / (case + "-sites.csv"), "policy tier region entries paid exits refused", details)


if __name__ == "__main__":
    main()
