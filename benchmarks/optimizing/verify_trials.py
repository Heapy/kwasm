"""Recalculate the comparisons in a published optimizing-study table."""

import argparse
import csv
import json
import math
from pathlib import Path
import re
from statistics import median

from compare import HERE, METRICS, PLUGIN_FILES, check_policy
from process_order import effect, lifetime_batches, series_by_case


def read(path):
    with path.open(newline="") as stream:
        table = csv.DictReader(stream)
        if not table.fieldnames or len(set(table.fieldnames)) != len(table.fieldnames):
            raise ValueError(f"{path}: missing or duplicate columns")
        rows = list(table)
        if not rows or any(None in r or None in r.values() for r in rows):
            raise ValueError(f"{path}: empty or ragged table")
        return rows


def identity(row):
    return tuple(row.get(k, "") for k in ("host", "case", "sha256", *PLUGIN_FILES))


def index(rows, *columns):
    result = {}
    for row in rows:
        key = (*identity(row), *(row[k] for k in columns))
        if key in result:
            raise ValueError(f"duplicate observation {key}")
        result[key] = row
    return result


def check_times(row):
    if int(row["setupNs"]) + int(row["coldNs"]) != int(row["firstNs"]):
        raise ValueError("first call does not include setup")
    if row.get("total1Ns") and row["total1Ns"] != row["firstNs"]:
        raise ValueError("cumulative time starts at a different call")
    if row.get("reusedFirstNs") and (
            int(row["reusedLinkNs"]) + int(row["reusedInvokeNs"]) != int(row["reusedFirstNs"])):
        raise ValueError("reused store does not include linking")


def check_pair(row, runs, arm, base, metric, *, rounded=True):
    values = [float(run[arm][1][metric]) for run in runs]
    if not math.isclose(float(row["median"]), median(values), rel_tol=1e-14) or int(row["pairs"]) != len(runs):
        raise ValueError(f"{arm}/{metric}: wrong median or round count")
    if metric == "instructions" and any(float(run[p][1][metric]) == 0 for run in runs for p in (arm, base)):
        if any(row[k] for k in ("pct", "low", "high")):
            raise ValueError("unavailable instruction counter has an interval")
        return
    stats = effect(runs, arm, base, metric) if arm != base else dict(pct=0, low=0, high=0)
    for k in ("pct", "low", "high"):
        value = float(row[k])
        matches = value == round(stats[k], 3) if rounded else math.isclose(value, stats[k], rel_tol=1e-14, abs_tol=1e-12)
        if not matches:
            raise ValueError(f"{arm}/{base}/{metric}: inconsistent {k}")


def verify(processes, results, coverage, *, metered=False, exempt=()):
    summaries = index(results, "policy", "reference", "metric")
    proofs = index(coverage, "policy")
    references = {}
    for row in results:
        references.setdefault(identity(row), set()).add(row["reference"])
    inputs, charges, modes = {}, {}, {}
    for key, names, _, runs in series_by_case(processes, "vm"):
        label = identity(key)
        host, case, digest, graph, expected = label
        if not re.fullmatch("[0-9a-f]{64}", digest) or inputs.setdefault(case, digest) != digest:
            raise ValueError(f"{host}/{case}: inconsistent guest")
        if case == "plugin":
            pins = json.loads((HERE.parent / "compiler-plugin/inputs/manifest.json").read_text())
            if digest != pins["wasm"] or not any((c["graph"], c["labels"]) == (graph, expected)
                                                  for c in pins["cases"].values()):
                raise ValueError(f"{host}: unknown input graph or labels")
        refs = references.get(label, set())
        if not ({"original", "vm"} | ({"chasm", "v8"} & set(names))) <= refs <= set(names):
            raise ValueError(f"{host}/{case}: missing control or comparison")
        required = set(METRICS) - {"warmNs"}
        first = runs[0]["vm"][1]
        phases = ({"firstImportNs"} if case == "scroll" else
                  {"reusedLinkNs", "reusedInvokeNs", "reusedFirstNs", "reusedNextNs"})
        if first.get("total1Ns"):
            counts, _ = lifetime_batches(key, names, runs)
            required.update(f"total{n}Ns" for n in counts)
        elif any(first.get(metric) for metric in phases):
            # Phase runs collect first placement or fresh-store costs instead of warm samples.
            required.update(phases)
        elif case != "cli":
            required.add("warmNs")
        for arm in names:
            proof = proofs.pop((*label, arm), None)
            if proof:
                work = {k: int(proof[k]) for k in ("source", "compiled", "kernels", "entries", "exits")}
                mode = proof.get("mode", arm)
                if not mode or modes.setdefault(arm, mode) != mode:
                    raise ValueError(f"{host}/{case}/{arm}: inconsistent execution mode")
                check_policy(work, case, mode, charges.setdefault(case, work["source"]))
                if mode != arm:
                    check_policy(work, case, arm, charges[case])
            elif not metered and arm not in {"original", "chasm", "v8", *exempt}:
                raise ValueError(f"{host}/{case}/{arm}: missing metered proof")
            for run in runs:
                row = run[arm][1]
                check_times(row)
                for metric in required:
                    value = float(row[metric])
                    if not math.isfinite(value) or value < 0 or value == 0 and metric != "instructions":
                        raise ValueError(f"{arm}: invalid {metric}")
        for arm in names:
            for base in refs:
                if base == arm and arm != "original":
                    continue
                for metric in required:
                    row = summaries.pop((*label, arm, base, metric), None)
                    if row is None:
                        raise ValueError(f"{host}/{case}: missing {arm}/{base}/{metric}")
                    check_pair(row, runs, arm, base, metric)
    if summaries or proofs:
        raise ValueError("unmatched summary or coverage rows")


def verify_checkpoint(processes, results, coverage, *, metered=False, exempt=()):
    if exempt or bool(coverage) == metered:
        raise ValueError("use --metered only for checkpoint series without separate proofs")
    phases = {"park": ("pauseNs", "captureNs"), "continue": ("restoreNs", "resumeNs")}
    identity_keys = ("sha256", "image", "cut", "bytes", "fuel")
    fixed = {name: processes[0][name] for name in identity_keys}
    if not all(re.fullmatch("[0-9a-f]{64}", fixed[k]) for k in ("sha256", "image")) or any(
            int(fixed[k]) < 1 for k in ("cut", "bytes", "fuel")):
        raise ValueError("invalid guest, image, cut or balance")
    for rows, keys in ((processes, identity_keys), (results, identity_keys[:-1]),
                       (coverage, ("sha256", "image", "cut", "fuel"))):
        if any(row[k] != fixed[k] for row in rows for k in keys):
            raise ValueError("different guest, checkpoint or balance")
    if any(row["case"] != "kotlin" or row["group"] not in phases for row in processes):
        raise ValueError("unexpected suspension workload")
    summaries = {(r["host"], r["phase"], r["policy"], r["reference"], r["metric"]): r for r in results}
    proofs = {(r["host"], r["phase"], r["policy"]): r for r in coverage}
    if len(summaries) != len(results) or len(proofs) != len(coverage):
        raise ValueError("duplicate suspension record")
    required = {(r["host"], role) for r in processes for role in phases}
    variants = None
    for key, names, _, runs in series_by_case(processes, "vm"):
        host, role = key["host"], key["group"]
        required.remove((host, role))
        if variants is None:
            variants = names, len(runs)
        if variants != (names, len(runs)) or names[:2] != ["original", "vm"]:
            raise ValueError("different checkpoint policies or rounds")
        timings = {"setupNs", "totalNs", "rss", "instructions", "process", "processCpuNs", *phases[role]}
        if role == "park":
            timings.add("sameStoreNs")
        for arm in names:
            label = (host, role, arm)
            hits = int(runs[0][arm][1]["entries"])
            if not metered and arm != "original":
                proof = proofs.pop(label, None)
                if proof is None:
                    raise ValueError(f"{label}: missing checkpoint proof")
                hits = int(proof["entries"])
            if hits < 0 or bool(hits) != arm.startswith("park-"):
                raise ValueError(f"{label}: unexpected execution tier")
            for run in runs:
                row = run[arm][1]
                if int(row["entries"]) != (hits if metered else 0):
                    raise ValueError(f"{label}: counters in timing or unstable entries")
                if int(row["totalNs"]) != int(row["setupNs"]) + sum(int(row[m]) for m in phases[role]):
                    raise ValueError(f"{label}: wrong total through transfer")
            for ref in {"original", "vm"} - {arm}:
                for metric in timings:
                    row = summaries.pop((*label, ref, metric), None)
                    if row is None or int(row["entries"]) != hits:
                        raise ValueError(f"{label}: missing or inconsistent {ref}/{metric}")
                    check_pair(row, runs, arm, ref, metric, rounded=False)
    if required or summaries or proofs:
        raise ValueError("missing phase or unmatched suspension evidence")


def verify_registries(registries, coverage):
    """Match the isolated links to the original timed arms, including the plugin's graph and labels."""
    fields = ("source", "compiled", "kernels", "entries", "exits")
    proofs = {}
    for trial in coverage:
        key = (*identity(trial), trial["policy"])
        work = {k: int(trial[k]) for k in fields}
        if proofs.setdefault(key, work) != work:
            raise ValueError(f"{key}: different coverage between trials")
    sizes = {}
    groups = {}
    for key, row in index(registries, "policy").items():
        host, case, *_, policy = key
        work = {k: int(row[k]) for k in fields}
        if proofs.get(key) != work or work["compiled"] <= 0 or work["entries"] <= 0:
            raise ValueError(f"{key}: isolated coverage differs from timed arm")
        check_policy(work, case, policy, work["source"])
        shared = (*key[1:], row["result"], int(row["kotlinBytes"]), *work.values())
        group = groups.setdefault(row["registry"], {})
        if host in group:
            raise ValueError(f"{key}: multiple links for one registry")
        group[host] = shared
        base = int(row["vmBytes"])
        if (min(base, int(row["generatedBytes"]), int(row["kotlinBytes"]), int(row["packageBytes"])) <= 0
                or int(row["packageBytes"]) - base != int(row["deltaBytes"])
                or sizes.setdefault(host, base) != base):
            raise ValueError(f"{key}: inconsistent package size")
        for field in ("hiddenClasses", "hiddenClassBytes"):
            if host == "jvm" and policy == "fixed-aot":
                if not row[field] or int(row[field]) <= 0:
                    raise ValueError(f"{key}: missing hidden class measurement")
            elif row[field]:
                raise ValueError(f"{key}: unexpected hidden class measurement")
    for name, members in groups.items():
        if set(members) != {"jvm", "native"} or members["jvm"] != members["native"]:
            raise ValueError(f"{name}: hosts do not agree on the measured registry")


def check(table, **options):
    prefix = "" if table.stem == "results" else table.stem + "-"
    work = table.with_name(prefix + "coverage.csv")
    coverage = read(work) if work.is_file() else []
    processes = read(table.with_name(prefix + "processes.csv"))
    results = read(table)
    check_rows = verify_checkpoint if "phase" in results[0] else verify
    check_rows(processes, results, coverage, **options)
    return len(processes), len(results), len(coverage)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tables", type=Path, nargs="+")
    parser.add_argument("--metered", action="store_true", help="permit timing arms with inline instrumentation")
    parser.add_argument("--exempt", action="append", default=[], help="name a control with no separate proof")
    parser.add_argument("--registries", type=Path, help="check the linked packages against the supplied timed arms")
    args = parser.parse_args()
    evidence = []
    for path in args.tables:
        n, m, c = check(path, metered=args.metered, exempt=args.exempt)
        print(f"{path}: {n} processes, {m} comparisons, {c} separate coverage records")
        if args.registries and c:
            prefix = "" if path.stem == "results" else path.stem + "-"
            evidence.extend(read(path.with_name(prefix + "coverage.csv")))
    if args.registries:
        packages = read(args.registries)
        verify_registries(packages, evidence)
        print(f"{args.registries}: {len(packages)} isolated links")
