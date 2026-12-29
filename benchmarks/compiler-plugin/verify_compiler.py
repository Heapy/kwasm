"""Check the published compiler trials using only the CSV tables and pinned input manifest."""

import argparse
import csv
import json
import math
from pathlib import Path
import re
from statistics import median
import sys

from compiler import ARMS, METRICS, SPANS, TIERS, check_work, contrasts, spans

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "tools"))
from process_order import by_round, effect


def read(path):
    with path.open(newline="") as stream:
        return list(csv.DictReader(stream))


def require(matches, context):
    for field, value in matches.items():
        if context.get(field) != str(value):
            raise ValueError(f"{field}: different input or observation")


def verify_case(pins, summary, processes, audit):
    names, runs = by_round([dict(r, policy=r["arm"]) for r in processes])
    variants = names[len(ARMS):]
    if tuple(names[:len(ARMS)]) != ARMS or not set(variants) <= {"original", *TIERS}:
        raise ValueError(f"unrecognized compiler comparison {names}")
    proofs = {r["arm"]: r for r in audit}
    if set(proofs) != {"source", "plugin", *variants} or len(proofs) != len(audit):
        raise ValueError("incomplete compiler audit")
    paid = None
    for arm, proof in proofs.items():
        require(pins, proof)
        if arm != "original":
            paid = check_work(arm, {k: int(v) for k, v in proof.items()
                                    if v and k not in {*pins, "arm", "case", "host"}}, paid)
    libraries = {p["library"] for p in processes}
    if len(libraries) != 1 or not re.fullmatch("[0-9a-f]{64}", next(iter(libraries))):
        raise ValueError("compiler outputs differ")
    artifacts = {}
    sizes = {}
    for p in processes:
        arm = p["arm"]
        hosted = arm not in ("plain", "collect")
        require(dict(sources=pins["sources"], module=pins["module"] if hosted else "",
                     host=proofs[arm]["host"] if hosted else ""), p)
        if int(p["startedNs"]) <= 0:
            raise ValueError("missing launch time")
        for field, key in (("plugin", "pluginBytes"), ("host", "runtimeBytes"), ("module", "guestBytes")):
            digest, size = p[field], int(p[key])
            active = arm != "plain" if field == "plugin" else hosted
            slot = "original" if arm == "original" and field == "host" else field
            if active:
                if not re.fullmatch("[0-9a-f]{64}", digest) or size <= 0 or (
                        artifacts.setdefault(slot, (digest, size)) != (digest, size)):
                    raise ValueError(f"{arm}: inconsistent {field} artifact")
            elif digest or size:
                raise ValueError(f"{arm}: unexpected {field} artifact")
        sizes[arm] = int(p["pluginBytes"]) + int(p["runtimeBytes"]) if hosted else ""
        actual = {k: int(p[k]) if p[k] else None for k in (*METRICS, *SPANS, "extensionNs")}
        if (spans(actual, arm) != actual or any(int(p[k]) <= 0 for k in ("process", "processCpuNs", "rss"))
                or int(p["instructions"]) < 0):
            raise ValueError(f"{arm}: inconsistent measurement")
    rows = {(r["arm"], r["reference"]): r for r in summary}
    if len(rows) != len(summary):
        raise ValueError("duplicate compiler comparison")
    guest = {k: v for k, v in pins.items() if k not in ("module", "sources")}
    for base, arms in contrasts(variants):
        for arm in arms:
            rec = rows.pop((arm, base), None)
            if rec is None:
                raise ValueError(f"{arm}/{base}: missing compiler comparison")
            require(dict(guest, rounds=len(runs), hostBytes=sizes[arm], library=next(iter(libraries))), rec)
            for key in (*METRICS, *SPANS, "extensionNs"):
                data = [run[arm][1][key] for run in runs]
                if bool(rec[key]) != all(data) or (all(data) and float(rec[key]) != median(map(int, data))):
                    raise ValueError(f"{arm}/{key}: wrong median")
                valid = all(int(run[label][1][key] or 0) > 0 for label in (arm, base) for run in runs)
                stats = effect(runs, arm, base, key) if valid and arm != base else {}
                for suffix in ("Pct", "Low", "High"):
                    value = rec[key + suffix]
                    if bool(value) != valid or (valid and not math.isclose(
                            float(value), stats.get(suffix.lower(), 0), rel_tol=1e-12, abs_tol=1e-12)):
                        raise ValueError(f"{arm}/{base}/{key}: wrong {suffix}")
    if rows:
        raise ValueError("unmatched compiler comparisons")
    return artifacts


def check(folder):
    pins = json.loads((HERE / "inputs/manifest.json").read_text())
    tables = [read(folder / f"compiler{suffix}.csv") for suffix in ("", "-processes", "-audit")]
    if any({row["case"] for row in table} != set(pins["cases"]) for table in tables):
        raise ValueError("missing or unexpected module")
    expected = None
    for case, values in pins["cases"].items():
        artifacts = verify_case(dict(values, module=pins["wasm"]),
                                *([r for r in table if r["case"] == case] for table in tables))
        if expected is not None and artifacts != expected:
            raise ValueError("different tools between compiler modules")
        expected = artifacts
    print(len(tables[1]), "compilations,", len(tables[0]), "comparisons,", len(tables[2]), "audited paths")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path, default=HERE / "results", nargs="?")
    check(parser.parse_args().folder)
