"""Recompute the module study's published medians and paired effects using CSV files only."""

import argparse
from collections import Counter, defaultdict
import math
from pathlib import Path
from statistics import median

from collate import Archive, comparisons, read
import matrix
from measure import FIELDS, GUESTS
from observations import COST
from process_order import crossover, delays, interval, lifetime_batches, series_by_case
import retry
from recovery import TIMERS
import single

REPORTS = {
    "calls": ("processes", FIELDS),
    "builds": ("build-pairs", COST),
    "entry": ("entry-processes", (*TIMERS, "coldContinueNs", "reusedContinueNs")),
    "lifetime": ("lifetime-processes", ()),
}
EFFECT = ("pct", "low", "high")


def indexed(rows, *columns):
    result = {}
    for row in rows:
        key = (row["target"], row["group"], row["host"], row.get("case") or row["guest"],
               row["policy"], *(row[k] for k in columns))
        if key in result:
            raise ValueError(f"{key}: duplicate summary")
        result[key] = row
    return result


def check(key, row, **fields):
    for field, expected in fields.items():
        value = row[field]
        if not isinstance(expected, str):
            value = float(value) if value else None
        if value != expected:
            raise ValueError(f"{key}: {field} expected {expected}, found {row[field]}")


def measurements(rows, metric):
    data = [row[metric] for row in rows]
    if not any(data):
        return []
    if not all(data):
        raise ValueError(f"{metric}: partial observations")
    values = [float(x) for x in data]
    if not all(math.isfinite(x) and x >= 0 for x in values):
        raise ValueError(f"{metric}: invalid measurement")
    return values


def effects(a, b):
    if not a or not b or min(a + b) == 0:
        return (None,) * 3
    if len(a) != len(b):
        raise ValueError("incomplete pairs")
    return tuple(round(x, 3) for x in interval([math.log(x / y) for x, y in zip(a, b)]))


def contrasts(table, data, base):
    result = {}
    for field, values in data.items():
        if table == "builds" and field not in ("cleanNs", "editNs", "bytes"):
            continue
        change = (None,) * 3 if table == "builds" and data is base else effects(values, base[field])
        for column, value in zip(EFFECT, change):
            result[field + column.title()] = value
    return result


def check_phases(key, table, row):
    if table in ("calls", "lifetime"):
        total = sum(int(row[k]) for k in ("decodeNs", "linkNs", "coldNs"))
        check(key, row, **{"setupNs" if table == "calls" else "total1Ns": total})
    if table == "calls":
        for phase in ("reused", "cold"):
            if row[phase + "RecoveryNs"]:
                total = sum(int(row[phase + p + "Ns"]) for p in ("Setup", "Restore", "Resume"))
                check(key, row, **{phase + "RecoveryNs": total})
    elif table == "entry":
        for phase in ("cold", "reused"):
            total = sum(int(row[phase + p + "Ns"]) for p in ("Restore", "Resume"))
            check(key, row, **{phase + "ContinueNs": total})


def check_series(table, key, names, base, runs, group, summaries, archive):
    anchor = key["target"], key["group"], key["host"], key["case"]
    expected = [n for n in group.policies.split() if table != "builds" or n != "kernels"]
    if names != expected:
        raise ValueError(f"{anchor}: expected {expected}, found {names}")
    guest = GUESTS.get(key["case"], key["case"])
    check(anchor, key, sha256=archive.digests.setdefault(guest, key["sha256"]))
    columns = REPORTS[table][1]
    if table == "lifetime":
        steps, _ = lifetime_batches(key, names, runs)
        columns = [f"total{n}Ns" for n in steps]
    trials = {name: [run[name][1] for run in runs] for name in names}
    data = {n: {m: measurements(rows, m) for m in columns} for n, rows in trials.items()}
    for name, rows in trials.items():
        arm = (*anchor, name)
        for trial in rows:
            check_phases(arm, table, trial)
        if table == "lifetime":
            for step, metric in zip(steps, columns):
                row = summaries.pop((*arm, str(step)))
                delta = effects(data[name][metric], data[base][metric])
                check((*arm, metric), row, reference=base, rounds=len(runs), totalNs=median(data[name][metric]),
                      **dict(zip(EFFECT, delta)))
            continue
        row = summaries.pop(arm)
        check(arm, row, sha256=key["sha256"], rounds=len(runs), **contrasts(table, data[name], data[base]))
        for metric, series in data[name].items():
            value = median(series) if series else None
            if table == "calls" and series:
                value = round(value, 1)
            check(arm, row, **{metric: value})
        if table == "entry":
            for trial in rows:
                check(arm, row, entries=int(trial["entries"]), snapshotSha256=trial["snapshotSha256"])
            continue
        check(arm, row, reference=base)
        if table == "calls":
            warm = data[name]["warmNs"]
            check(arm, row, opsPerSecond=round(1e9 / median(warm), 2) if warm else None,
                  outsideVmPercent=round(100 * (int(row["compiled"]) + int(row["kernels"])) / int(row["source"]), 5))
        for control, selected in comparisons(key["group"], group).items():
            if name in selected:
                entry = dict(**key, policy=name, reference=control, rounds=len(runs),
                             **contrasts(table, data[name], data[control]))
                archive.relative(*anchor[:2], [entry], selected)
    if table == "lifetime":
        typed = [dict(host=key["host"], case=key["case"], policy=name, round=row["round"],
                      **{m: int(row[m]) for m in columns}) for name, rows in trials.items() for row in rows]
        archive.reuse_effects(*anchor[:2], group, typed)


def store_series(key, names, _, runs, summaries, digests, after, frames=False):
    """Check cold, cumulative and repeated Store costs against one complete process series."""
    anchor = key["group"], key["host"], key["case"]
    if names != ["original-vm", "original", *retry.policies(frames)]:
        raise ValueError(f"{anchor}: missing control or JIT variant")
    check(anchor, key, sha256=digests[GUESTS.get(key["case"], key["case"])])
    endpoints, _ = lifetime_batches(key, names, runs)
    count = retry.STORES[key["case"]]
    if endpoints[-1] != count:
        raise ValueError(f"{anchor}: missing cumulative costs through store {count}")
    # Reversed positions must agree with the recorded launch chronology.
    start = after
    for run in runs:
        for _, row in sorted(run.values()):
            first, repeated, total = (int(row[k]) for k in ("firstNs", "repeatNs", "totalNs"))
            check(anchor, row, stores=count, total1Ns=first, totalNs=first + repeated, **{f"total{count}Ns": total})
            if int(row["startedNs"]) <= start or total > int(row["process"]):
                raise ValueError(f"{anchor}: reused process or inconsistent launch times")
            start = int(row["startedNs"])
            if int(row["linkNs"]) + int(row["runNs"]) > repeated:
                raise ValueError(f"{anchor}: repeat cost excludes link or execution")
    data = {}
    proof = ("source", "compiled", "kernels", "entries", "exits", "regions", "bytes", "requests",
             "declines", "skipped", "firstRegister", "reusedRegister", "reasons")
    if frames:
        proof += ("armed",)
    for pos, name in enumerate(names):
        rows = [run[name][1] for run in runs]
        identity = {k: rows[0][k] for k in proof}
        for row in rows:
            check(anchor, row, **identity)
        data[name] = {m: measurements(rows, m) for m in retry.METRICS}
        for control in names[:max(pos, 1)]:
            arm = (*anchor, name, control)
            row = summaries.pop(arm)
            check(arm, row, sha256=key["sha256"], stores=count, rounds=len(runs), **identity)
            for metric, series in data[name].items():
                check(arm, row, **{metric: median(series)})
            # The store runner publishes unrounded effects. Use the same precision as the matrix archive.
            for field, value in contrasts("stores", data[name], data[control]).items():
                actual = round(float(row[field]), 3) if row[field] else None
                if actual != value:
                    raise ValueError(f"{arm}: inconsistent {field}")
    return start


def check_sites(key, rows, run):
    """Match the two-store request trace to each policy's independent coverage run."""
    prefix = key["group"], key["host"], key["case"]
    events = {}
    again = {p: {} for p in retry.POLICIES if p != "vm"}
    prechecks = {}
    for position, row in enumerate(rows):
        check(prefix, row, sha256=key["sha256"], position=position)
        site = int(row["function"]), int(row["body"])
        pre = int(row["precheckPosition"])
        if min(site) < 0 or site in events or pre in prechecks or not 0 <= pre < len(rows):
            raise ValueError(f"{prefix}: duplicate site or invalid order")
        events[site] = row["first"]
        prechecks[pre] = site
        for p in again:
            again[p][site] = row[p]
    again["precheck"] = {site: again["precheck"][site] for _, site in sorted(prechecks.items())}
    counts = Counter(events.values())
    built = counts.pop("build", 0)
    declined = len(events) - built
    reasons = " ".join(f"{r}={n}" for r, n in sorted(counts.items()))
    for p, repeated in again.items():
        row = run[p][1]
        retry.check_requests(p, events, repeated, row["firstRegister"], row["reusedRegister"])
        check((*prefix, p), row, requests=len(events), regions=built, declines=declined, reasons=reasons,
              skipped=declined if p in ("bounded", "precheck") else 0)


def class_sizes(survey, layouts):
    """Use module identity as part of the key. A body can be inside other emitted regions."""
    sizes = {}
    counts = Counter()
    for row in layouts:
        site = row["sha256"], row["function"], row["body"]
        size = int(row["classBytes"])
        if (site in sizes or size <= 0 or not row["path"] or
                row["entries"].split(" ")[0] != f'{row["body"]}@0'):
            raise ValueError(f"{site}: invalid JVM layout")
        sizes[site] = size
        counts[row["sha256"]] += 1
    for row in survey:
        if counts.pop(row["sha256"], 0) != int(row["jvm"]):
            raise ValueError(f"{row['guest']}: missing JVM layouts")
    if counts:
        raise ValueError("unmatched JVM layouts")
    return sizes


def check_cache_bytes(rows, sizes, retained):
    total = 0
    for r in rows:
        site = r["sha256"], r["function"], r["body"]
        if r["first"] == "build":
            if site not in sizes:
                raise ValueError(f"{site}: built class missing from survey")
            total += sizes[site]
        elif r["group"] == "jit" and site in sizes:
            raise ValueError(f"{site}: refused eligible class")
    if total != int(retained):
        raise ValueError(f"JIT retained {retained} bytes, expected {total}")


def check_frames(key, rows, unfiltered, selection, run):
    """The selection has to preserve each emitted site, its paid work and cache size."""
    anchor = key["group"], key["host"], key["case"]
    check(anchor, selection, sha256=key["sha256"])
    first, kept = {}, {}
    for before, after in zip(unfiltered, rows, strict=True):
        check(anchor, after, **{k: before[k] for k in ("sha256", "position", "function", "body", "first")})
        site = int(after["function"]), int(after["body"])
        first[site] = after["first"]
        if after["frames"] != "absent":
            kept[site] = after["frames"]
    backend = "jvm" if key["host"] == "jvm" else "patch"
    def snapshot(name, events, column):
        row = run[name][1]
        counts = Counter(events.values())
        built = counts.pop("build", 0)
        reasons = " ".join(f"{r}={n}" for r, n in sorted(counts.items()))
        check((*anchor, name), row, armed=selection[column], requests=len(events), regions=built,
              declines=len(events) - built, skipped=0, reasons=reasons, reusedRegister=row["firstRegister"])
        work = {k: row[k] for k in ("source", "compiled", "kernels", "entries", "exits")}
        cache = {k: row[k] for k in ("regions", "bytes")}
        return work, events, cache, (row["firstRegister"], row["reusedRegister"])
    original = snapshot("stock", first, "loops")
    filtered = snapshot("frames", kept, backend)
    retry.check_filter(original, filtered, int(selection["loops"]), int(selection[backend]), run["vm"][1]["firstRegister"])


def check_store_work(key, run, source):
    vm = run["vm"][1]
    expected = run["stock"][1]
    for name, (_, row) in run.items():
        anchor = key["group"], key["host"], key["case"], name
        work = {k: int(row[k]) for k in ("source", "compiled", "kernels", "entries", "exits")}
        retry.check_charge(key["case"], work)
        check(anchor, row, source=source, kernels=0)
        if name in ("vm", "original-vm"):
            check(anchor, row, compiled=0, entries=0, exits=0, regions=0, bytes=0,
                  firstRegister=vm["firstRegister"], reusedRegister=vm["firstRegister"])
        else:
            check(anchor, row, **{k: expected[k] for k in ("compiled", "entries", "exits", "regions", "bytes")})
            if bool(work["compiled"]) != bool(int(row["regions"])) or bool(int(row["regions"])) != bool(int(row["bytes"])):
                raise ValueError(f"{anchor}: missing compiled work or code")
            if name not in ("precheck", "frames"):
                check(anchor, row, firstRegister=expected["firstRegister"], reusedRegister=expected["firstRegister"])


def verify_stores(folder, digests, frames=False):
    sizes = class_sizes(read(folder / "survey-try.csv"), read(folder / "jvm-loops.csv"))
    required = {("jit", "jvm", case) for case in retry.STORES} | {("jit-closed", "jvm", "coremark")}
    required.update(("patch", "native", case) for case in retry.STORES)
    sites = defaultdict(list)
    for row in read(folder / "retry-sites.csv"):
        sites[row["group"], row["host"], row["case"]].append(row)
    if set(sites) != required:
        raise ValueError("unmatched JIT request traces")
    source = {}
    for row in read(folder / "calls.csv"):
        if source.setdefault(row["case"], row["source"]) != row["source"]:
            raise ValueError(f"{row['case']}: inconsistent source fuel")
    if frames:
        selections = {}
        for row in read(folder / "loop-frames.csv"):
            if row["sha256"] in selections:
                raise ValueError("duplicate module in loop admission survey")
            selections[row["sha256"]] = row
        for row in read(folder / "survey-try.csv"):
            admitted = selections[row["sha256"]]
            check("survey", admitted, guest=row["guest"], loops=row["loops"])
            for name in ("closedKotlin", "jvm", "c", "llvm", "patch"):
                if not int(row[name]) <= int(admitted[name]) <= int(row["loops"]):
                    raise ValueError(f"{row['guest']}: inconsistent selection for {name}")
        observed = defaultdict(list)
        for row in read(folder / "admission-sites.csv"):
            observed[row["group"], row["host"], row["case"]].append(row)
        if set(observed) != required:
            raise ValueError("unmatched frame admission traces")
    after = 0
    experiment = "admission" if frames else "retry"
    for prefix in (experiment, experiment + "-check"):
        if not required:
            return
        trials = read(folder / f"{prefix}-processes.csv")
        summaries = {}
        for row in read(folder / f"{prefix}.csv"):
            k = tuple(row[m] for m in ("group", "host", "case", "policy", "reference"))
            if k in summaries:
                raise ValueError(f"{k}: duplicate summary")
            summaries[k] = row
        last = after
        for key, names, base, runs in series_by_case(trials, None):
            group = key["group"], key["host"], key["case"]
            required.remove(group)
            check_store_work(key, runs[0], source[key["case"]])
            if frames:
                check_frames(key, observed[group], sites[group], selections[key["sha256"]], runs[0])
            else:
                check_sites(key, sites[group], runs[0])
            if key["host"] == "jvm":
                check_cache_bytes(sites[group], sizes, runs[0]["stock"][1]["bytes"])
            last = max(last, store_series(key, names, base, runs, summaries, digests, after, frames))
        if required or summaries:
            raise ValueError(f"{prefix}: unmatched groups or summaries")
        after = last
        gaps = list(delays(trials))
        for label, rows in (("delays", gaps), ("vm-stores", crossover(trials, "vm", "original-vm")),
                            ("jit-stores", crossover(trials, "stock" if frames else "disabled", "original"))):
            published = read(folder / f"{prefix}-{label}.csv")
            for row, expected in zip(published, rows, strict=True):
                check((prefix, label), row, **expected)
        required = {(r["group"], r["host"], r["case"]) for r in gaps if r["flagged"]}
        yield prefix, len(trials)


def verify(folder, stores=False, frames=False):
    archive = Archive()
    primary, = {r["target"] for r in read(folder / "builds.csv")}
    groups = {**matrix.GROUPS, **{"single-" + k: v for k, v in single.GROUPS.items()}}
    count = {}
    for table, (source, _) in REPORTS.items():
        raw = read(folder / (source + ".csv"))
        count[source] = len(raw)
        steps = ("calls",) if table == "lifetime" else ()
        summaries = indexed(read(folder / (table + ".csv")), *steps)
        for key, names, base, runs in series_by_case(raw, None):
            group = groups[key["group"]] if key["target"] == primary else single.GROUPS["native"]
            check_series(table, key, names, base, runs, group, summaries, archive)
        if summaries:
            raise ValueError(f"{table}: unmatched {next(iter(summaries))}")
    columns = ("reference", "metric")
    published = indexed(read(folder / "relative.csv"), *columns)
    count["relative"] = len(published)
    for key, row in indexed(archive.tables["relative"], *columns).items():
        check(key, published.pop(key), **{field: row[field] for field in ("rounds", *EFFECT)})
    if published:
        raise ValueError(f"relative: unmatched {next(iter(published))}")
    if stores or frames:
        count.update(verify_stores(folder, archive.digests))
    if frames:
        count.update(verify_stores(folder, archive.digests, frames=True))
    return count


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--stores", action="store_true", help="also check JIT store trials and confirmations")
    parser.add_argument("--frames", action="store_true", help="include store trials and frame admission")
    args = parser.parse_args()
    for name, n in verify(args.folder, args.stores, args.frames).items():
        print(name, n)
