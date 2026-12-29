"""Join the recorded sample window to first-export and warmed coverage at fixed sites."""

import argparse
import csv
import json
from pathlib import Path
import re
from collections import Counter

from compare import coverage_log, paid_work
from host_samples import checked_profile, workload


def header(text, tag):
    line, = [s for s in text.splitlines() if s.startswith(tag + " ")]
    return dict(word.split("=", 1) for word in line.split()[1:])


def split_entries(text, proof, digest, case, policy, warm):
    observed, expected = (header(record, "STUDY") for record in (text, proof))
    for k in ("name", "hash", "result", "bytes", "compiledEntries"):
        if observed[k] != expected[k]:
            raise ValueError(f"{case}/{policy}: different {k} in recording and coverage probe")
    if observed["hash"] != digest or observed["name"] != case:
        raise ValueError("unmatched first invocation")
    cold = paid_work(proof, case, policy, None)
    prepared = int(observed["compiledEntries"]) - cold["entries"]
    compiled = policy.startswith("fixed-")
    if (prepared < 0 or warm < 0 or bool(warm) != compiled or bool(cold["entries"]) != compiled
            or (not compiled and prepared) or cold["exits"]):
        raise ValueError(f"{case}/{policy}: inconsistent compiled entries")
    return dict(result=int(observed["result"]), prepareEntries=prepared, firstEntries=cold["entries"],
                warmEntries=warm, firstPaid=cold["compiled"], firstSource=cold["source"])


def read(path):
    with path.open(newline="") as stream:
        return list(csv.DictReader(stream))


def reconcile(rows):
    """Fixed generators must execute the same sites. Cold and steady are separate invocations."""
    seen, work, controls = set(), {}, {}
    for row in rows:
        case, policy, host = row["case"], row["policy"], row["host"]
        key = case, host, policy
        if key in seen:
            raise ValueError(f"{key}: duplicate profile")
        seen.add(key)
        identity = tuple(row[k] for k in ("sha256", "result", "firstSource", "warmSource"))
        if controls.setdefault(case, identity) != identity:
            raise ValueError(f"{key}: changed input, result or fuel")
        compiled = policy.startswith("fixed-")
        counts = tuple(row[k] for k in ("prepareEntries", "firstEntries", "warmEntries", "firstPaid", "warmPaid"))
        if (min(counts) < 0 or row["warmPaid"] > row["warmSource"] or min(identity[-2:]) <= 0
                or bool(row["warmPaid"]) != compiled or work.setdefault((case, compiled), counts) != counts):
            raise ValueError(f"{key}: inconsistent site counts")
    for case in controls:
        for host, modes in [("jvm", ("vm", "folded", "fixed-aot", "fixed-class")),
                            ("native", ("vm", "folded", "fixed-aot"))]:
            for mode in modes:
                if (case, host, mode) not in seen:
                    raise ValueError(f"{case}/{host}: missing {mode}")
    if not seen:
        raise ValueError("no profiles")


def check_lines(rows, lines):
    expected = {(r["case"], r["policy"]): int(r["samples"]) for r in rows if r["host"] == "jvm"}
    counts, visited = Counter(), set()
    for line in lines:
        key = line["case"], line["policy"]
        category = key, line["category"]
        n, total = int(line["samples"]), int(line["total"])
        if (category in visited or expected.get(key) != total or not 0 < n <= total
                or round(100 * n / total, 3) != float(line["pct"])):
            raise ValueError(f"{category}: incompatible JFR summary")
        counts[key] += n
        visited.add(category)
    if counts != expected:
        raise ValueError("unassigned samples or wrong recording")


def combine(args):
    totals, methods = [], []
    builds = {}
    for fixed in read(args.fixed):
        policy, host, case = (fixed[k] for k in ("policy", "host", "case"))
        if policy == "expanded":
            continue
        key = host, case, policy
        guest = (args.inputs / f"{case}.wasm").read_bytes()
        base = args.samples / (("jfr-" if host == "jvm" else "native-") + policy)
        recording = base / host / case / ("vm.jfr" if host == "jvm" else "vm.sample")
        info = checked_profile(recording, policy, case, args.seconds)
        if not info or info["artifacts"] != builds.setdefault(host, info["artifacts"]):
            raise ValueError(f"{key}: unmatched recording or build")
        text = recording.with_name("vm.log").read_text()
        digest = workload(text, case, guest, policy, args.seconds)
        if digest != fixed["sha256"] or info["inputs"] != {case + ".wasm": digest}:
            raise ValueError(f"{key}: changed guest")
        # Profiles retain execution counters. Timed comparisons use a different build.
        proofs = (args.jvm if host == "jvm" else args.native) / host / case
        verified = coverage_log(proofs, case, policy, digest)
        entries = split_entries(text, verified, digest, case, policy, int(fixed["entries"]))
        if int(fixed["exits"]):
            raise ValueError(f"{key}: unexpected warm exit")
        rows = [r for r in read(base / "host.csv") if r["case"] == case and r["host"] == host]
        size, = {int(r["total"]) for r in rows}
        sample = json.loads(recording.with_name("vm.json").read_bytes())
        expected = [(kind, n, method) for kind in ("self", "inclusive")
                    for method, n in sample[kind][:15] if n]
        if (size <= 0 or size != sample["total"] or {r["kind"] for r in rows} != {"self", "inclusive"}
                or expected != [(r["kind"], int(r["samples"]), r["method"]) for r in rows]):
            raise ValueError(f"{key}: incomplete host profile")
        identity = dict(host=host, case=case, sha256=digest, policy=policy)
        window = header(text, "SAMPLE")
        totals.append(dict(**identity, **entries, warmPaid=int(fixed["paid"]), warmSource=int(fixed["total"]),
                           seconds=args.seconds, samples=size, batchCalls=int(window["count"]), batchNs=int(window["elapsedNs"])))
        for r in rows:
            if r["sha256"] != digest or round(100 * int(r["samples"]) / size, 3) != float(r["pct"]):
                raise ValueError(f"{key}: invalid sample record")
            # Hidden class names may include process addresses and transient class IDs.
            name = re.sub(r"(?:\+|/)0x[0-9a-fA-F]+(?:/\d+)?(?=\.)", "", r["method"])
            methods.append(dict(**identity, kind=r["kind"], total=size, samples=r["samples"], pct=r["pct"], method=name))
    reconcile(totals)
    check_lines(totals, read(args.lines))
    return totals, methods


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("inputs", "fixed", "samples", "output"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--jvm", type=Path, required=True, help="directory with first-export proofs")
    parser.add_argument("--native", type=Path, required=True)
    parser.add_argument("--lines", type=Path, required=True, help="JFR categories from jfr_cost.py")
    parser.add_argument("--seconds", type=int, default=16)
    args = parser.parse_args()
    totals, methods = combine(args)
    args.output.mkdir(parents=True, exist_ok=True)
    for name, rows in (("fixed-samples", totals), ("fixed-methods", methods)):
        with (args.output / f"{name}.csv").open("w", newline="") as stream:
            out = csv.DictWriter(stream, fieldnames=rows[0], lineterminator="\n")
            out.writeheader()
            out.writerows(rows)


if __name__ == "__main__":
    main()
