"""Audit redispatch elision on the same captured IR graphs before timing a separate build."""

import argparse
from copy import copy
import csv
from hashlib import sha256
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "optimizing"))
from profiles import HERE, check_run, launch, read


def account(output, data, reference):
    for tag in ("RESULT", "REGION", "EXIT", "CALL", "CACHE"):
        if sorted(data[tag]) != sorted(reference[tag]):
            raise ValueError(f"{tag}: work changed after skipping redispatch")
    counters, = [line.split()[1:] for line in output.splitlines() if line.startswith("CONTINUE\t")]
    total, direct, indirect, typed = map(int, counters)
    if min(direct, indirect, typed) < 0 or total <= 0 or direct + indirect + typed != total:
        raise ValueError(f"incomplete leaf accounting {counters}")
    return dict(leaves=total, call=direct, callIndirect=indirect, callRef=typed)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("captures", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--build", type=Path, default=HERE / "build")
    parser.add_argument("--java", default="java")
    parser.add_argument("--report", action="store_true")
    args = parser.parse_args()
    args.warmups = 1
    rows = []
    for case in ("core", "wat"):
        params = copy(args)
        params.inputs = args.captures / case
        params.output = args.output / case
        digest = sha256((params.inputs / "plugin.wasm").read_bytes()).hexdigest()
        graph = sha256((params.inputs / "graph.bin").read_bytes()).hexdigest()
        for policy, baseline, trace in (("vm", "profiles", "tier"), ("access", "paths", "tier-access")):
            mode = "tier-" + policy
            expected = None
            for host in ("jvm", "native"):
                source = read(params.inputs / "profiles" / host / "plugin/source.tsv")
                check_run(source, "plugin", digest, "source")
                reference = read(params.inputs / baseline / host / "plugin" / (trace + ".tsv"))
                check_run(reference, "plugin", digest, trace)
                data, result = launch(params, host, "plugin", digest, mode)
                output = params.output / host / "plugin" / (mode + ".tsv")
                counts = account(output.read_text(), data, reference)
                paid = data["RESULT"][0][0]
                if source["RESULT"] != [[paid, paid, result]] or expected is not None and counts != expected:
                    raise ValueError(f"{case}/{host}: inconsistent execution")
                expected = counts
                rows.append(dict(case=case, host=host, module=digest, graph=graph, policy=policy,
                                 result=result, fuel=paid, **counts))
                print(case, host, policy, counts, flush=True)
    with (args.output / "continuations.csv").open("w", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=rows[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


if __name__ == "__main__":
    main()
