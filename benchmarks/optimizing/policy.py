"""Train site prices on independent observations. Compare masks without retiming aliases."""

import argparse
import csv
from collections import defaultdict
import hashlib
import json
import math
from pathlib import Path
from statistics import median
import subprocess
import sys

from profiles import HERE, command, environment, GUESTS, read, check_run
from call_report import coverage
from lifetime import CALLS
from process_receipts import command_artifacts
from process_order import faster_from

FEATURES = "register scalar managed entry direct typed branch other dispatch".split()
TRAIN = {"coremark": 1, "kotlin": 1, "scroll": 64}
HOLDOUT = {"kotlin-echo": "kotlin", "fuel": "coremark", "compile": "scroll"}


def feature_row(kind, paid, entries, exits):
    row = [0] * len(FEATURES)
    row[FEATURES.index(kind)] = paid
    row[3] = -entries
    for op, count in exits:
        index = 4 if op in (16, 18) else 5 if op in (17, 19, 20, 21) else 6 if 12 <= op <= 15 else 7
        row[index] -= count
    return row


def union(sites, mask):
    if not 0 < mask < 1 << len(sites):
        raise ValueError(f"unknown mask {mask}")
    row = [sum(site["features"][j] for i, site in enumerate(sites) if mask & (1 << i)) for j in range(len(FEATURES))]
    row[-1] = -1
    return row


def fit(rows, penalty=0.1):
    """Scaled ridge regression. Work can lose time. Overheads cannot make time."""
    if not rows or penalty <= 0 or any(len(row) != len(FEATURES) for row, _ in rows):
        raise ValueError("invalid calibration design")
    columns = list(zip(*(x for x, _ in rows)))
    scale = [math.hypot(*col) or 1. for col in columns]
    price = [0.] * len(columns)
    residual = [y for _, y in rows]
    for _ in range(500):
        delta = 0.
        for j, column in enumerate(columns):
            old = price[j]
            dot = sum(a * b for a, b in zip(column, residual)) / scale[j]
            updated = (old + dot) / (1 + penalty)
            if j >= 3:
                updated = max(0., updated)
            price[j] = updated
            diff = (updated - old) / scale[j]
            residual = [r - x * diff for x, r in zip(column, residual)]
            delta = max(delta, abs(updated - old))
        if delta < 1e-5:
            break
    return [p / s for p, s in zip(price, scale)]


def trace(path, digest, source):
    text = path.read_text()
    legacy, sep, body = text.partition("kwasm-profile-1 " + digest + "\n")
    if not sep or legacy.strip():
        raise ValueError(f"{path}: wrong training input")
    raw, sep, records = body.partition("kwasm-regions-1 " + digest + "\n")
    if not sep:
        raise ValueError(f"{path}: missing schema")
    old, _, labels = raw.partition("INPUT ")
    name, expected, fuel = labels.splitlines()[0].split()
    if source["RESULT"] != [[fuel, fuel, expected]] or source["PROFILE"] != [[digest, "0", "0"]]:
        raise ValueError(f"{path}: inconsistent stepped charge or result")
    sites = []
    for line in labels.splitlines()[1:]:
        tag, index, key, size, closed, kind = line.split()
        if tag != "SITE" or int(index) != len(sites) or kind not in FEATURES[:3]:
            raise ValueError(f"{path}: malformed site {line}")
        sites.append(dict(key=key, size=int(size), closed=closed, kind=kind))
    if not sites or len({site["key"] for site in sites}) != len(sites):
        raise ValueError(f"{path}: missing or duplicate sites")
    by_key = {}
    _, measured = records.split("execution\n")
    current = None
    paid = 0
    guards = []
    for line in measured.splitlines():
        tag, *r = line.split()
        if tag == "r":
            key, tier, _, _, entries, done, work, lengths = r
            paid += int(work)
            current = None
            if tier == "Compiled" and int(entries):
                if key in by_key:
                    raise ValueError(f"{path}: ambiguous compiled region {key}")
                current = by_key[key] = (int(work), int(entries), int(done), [], lengths)
        elif tag == "x" and current is not None:
            current[3].append((int(r[2]), int(r[3])))
        elif tag == "c" and int(r[3]):
            guards.append(r)
    if paid > int(fuel) or not by_key:
        raise ValueError(f"{path}: failed to exercise the generated regions")
    for item in sites:
        work, entries, done, exits, buckets = by_key.pop(item["key"], (0, 0, 0, [], "-"))
        if done + sum(n for _, n in exits) != entries:
            raise ValueError(f"{path}: unbalanced transitions")
        item["features"] = feature_row(item["kind"], work, entries, exits)
        item["lengths"] = buckets
    if by_key:
        raise ValueError(f"{path}: unexpected compiled coverage {list(by_key)}")
    return dict(name=name, expected=int(expected), digest=digest, sites=sites, guards=guards,
                sparse=("kwasm-profile-1 " + digest + "\n" + old).strip().replace("\n", "|"), rich=sep + records)


def calibration(paths, sample, repetitions, operations):
    deltas = defaultdict(list)
    pairs = []
    costs = defaultdict(list)
    shared = []
    sites = sample["sites"]
    masks = {1 << i for i in range(len(sites))} | {(1 << len(sites)) - 1}
    for process, path in enumerate(paths):
        hits, seen = {}, set()
        for line in path.read_text().splitlines():
            tag, *fields = line.split()
            if tag == "SHARED":
                shared.append(int(fields[0]))
            elif tag == "PAIR":
                mask, count, base, run = map(int, fields)
                if count != operations or mask not in masks or min(base, run) <= 0:
                    raise ValueError(f"{path}: invalid pair {fields}")
                deltas[mask].append((base - run) / count)
                n = hits.get(mask, 0)
                pairs.append((process, mask, n, int((n + process) % 2 == 0), count, base, run))
                hits[mask] = n + 1
            elif tag == "COST":
                mask, lookup, bind, n, result = map(int, fields)
                if result != sample["expected"] or mask in seen or mask not in masks:
                    raise ValueError(f"{path}: invalid cost control")
                claimed = -union(sites, mask)[3] * repetitions * operations
                if n != claimed:
                    raise ValueError(f"{path}: expected {claimed} actual entries for {mask}, got {n}")
                seen.add(mask)
                costs[mask].append((lookup, bind))
            else:
                raise ValueError(f"{path}: unknown training row {tag}")
        if hits != {mask: repetitions for mask in masks} or seen != masks:
            raise ValueError(f"{path}: incomplete calibration")
    if len(shared) != len(paths):
        raise ValueError("missing lookup time")
    for i, item in enumerate(sites):
        item["prepare"], item["bind"] = [round(median(v)) for v in zip(*costs[1 << i])]
    sample["pairs"] = pairs
    sample["shared"] = round(median(shared))
    sample["deltas"] = {mask: median(deltas[mask]) for mask in sorted(masks)}
    return [(union(sites, mask), sample["deltas"][mask]) for mask in sorted(masks)]


def sensitivity_rows(sample, split):
    """Refit without additional runs. Keep deployment and binding costs fixed."""
    pairs = sample["pairs"]
    scale = median(base / n for _, _, _, _, n, base, _ in pairs)
    deltas = defaultdict(list)
    for process, mask, _, _, n, base, run in pairs:
        if split == "relative":
            deltas[mask].append(scale * (base - run) / base)
        elif process == split:
            deltas[mask].append((base - run) / n)
    if set(deltas) != set(sample["deltas"]):
        raise ValueError(f"{split}: missing calibration observations")
    return [(union(sample["sites"], mask), median(values)) for mask, values in sorted(deltas.items())]


def weighted_rows(workloads):
    """Scale each error by the VM duration of the same workload and mask."""
    for sample in workloads.values():
        baselines = defaultdict(list)
        for _, mask, _, _, n, base, _ in sample["pairs"]:
            baselines[mask].append(base / n)
        for mask, delta in sample["deltas"].items():
            vm = median(baselines[mask])
            yield [v / vm for v in union(sample["sites"], mask)], delta / vm


def fit_check(workloads, rounds):
    """Leave a process out per workload. Keep replay inputs out of calibration."""
    for held in range(rounds):
        train, test = {}, {}
        for case, sample in workloads.items():
            groups = defaultdict(list)
            for process, mask, _, _, n, base, run in sample["pairs"]:
                groups[mask, process == held].append((base / n, (base - run) / n))
            for mask in sample["deltas"]:
                for flag, target in [(False, train), (True, test)]:
                    rows = groups[mask, flag]
                    if not rows:
                        raise ValueError(f"{case}/{mask}: need measurements on both sides of split {held}")
                    target[case, mask] = (union(sample["sites"], mask),
                                          median(b for b, _ in rows), median(d for _, d in rows))
        absolute = fit([(x, y) for x, _, y in train.values()])
        no_dispatch = fit([(x[:-1] + [0], y) for x, _, y in train.values()])
        weighted = fit([([v / scale for v in x], y / scale) for x, scale, y in train.values()])
        for key, (x, base, measured) in test.items():
            def prediction(prices):
                return round(sum(a * b for a, b in zip(x, prices)))
            yield [*key, held, round(base), round(measured), round(train[key][2]),
                   prediction(absolute), prediction(no_dispatch), prediction(weighted)]


def request(sample, prices):
    lines = [f"{prices[-1]} {sample['shared']}"]
    for site in sample["sites"]:
        rate = prices[FEATURES.index(site["kind"])]
        lines.append(" ".join(map(str, [rate, *prices[3:-1], site["prepare"], site["bind"]])))
    return "\n".join([*lines, sample["sparse"], sample["rich"]])


def choices(text, sites, budget):
    results = {}
    for line in text.splitlines():
        tag, label, mask, size, saved, startup = line.split()
        mask, size = int(mask), int(size)
        selected = [s for index, s in enumerate(sites) if mask & (1 << index)]
        if (tag != "PICK" or label in results or not 0 <= mask < (1 << len(sites)) or
                sum(s["size"] for s in selected) != size or size > budget or
                label == "closed" and any(s["closed"] != "true" for s in selected)):
            raise ValueError(f"invalid selection {line}")
        results[label] = dict(mask=mask, bytes=size, saved=float(saved), startup=float(startup))
    if set(results) != {"frequency", "closed", "entries", "cold", "savings"}:
        raise ValueError("missing policy")
    return results

def run(args, host, case, path, mode, *extra, stdin=None):
    cmd = command(args, host) + [mode, case, *map(str, extra)]
    invocation = [cmd, hashlib.sha256((stdin or "").encode()).hexdigest()]
    meta = path.with_suffix(".json")
    if not meta.exists() and (args.report or path.exists()):
        raise ValueError(f"{path}: missing training receipt")
    trained = HOLDOUT.get(case, case)
    data = args.inputs / (GUESTS.get(trained, trained) + ".wasm")
    record = dict(invocation=invocation, sha256=hashlib.sha256(data.read_bytes()).hexdigest())
    if meta.exists():
        saved = json.loads(meta.read_text())
        if not path.is_file():
            raise ValueError(f"{path}: missing captured output")
        if args.report and saved == invocation:
            return  # Captures predating digests can be reported but never extended.
        if not isinstance(saved, dict):
            raise ValueError(f"{meta}: use --report for unbound training data")
        record["artifacts"] = saved["artifacts"] if args.report else command_artifacts([cmd])
        record["log"] = hashlib.sha256(path.read_bytes()).hexdigest()
        if record != saved:
            raise ValueError(f"{path}: command, guest, artifact or calibration output changed")
        return
    record["artifacts"] = command_artifacts([cmd])
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x") as stream:
        subprocess.run(cmd, check=True, stdout=stream, text=True, input=stdin, env=environment(args.inputs))
    record["log"] = hashlib.sha256(path.read_bytes()).hexdigest()
    pending = meta.with_suffix(".tmp")
    pending.write_text(json.dumps(record))
    pending.replace(meta)


def write_table(path, header, rows):
    with path.open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow(header.split())
        writer.writerows(rows)


def train(args):
    examples = defaultdict(list)
    workloads = {}
    prices, site_rows, masks, guards, effects, recorded, sensitivity = [], [], [], [], [], [], []
    for case, ops in TRAIN.items():
        digest = hashlib.sha256((args.inputs / (GUESTS.get(case, case) + ".wasm")).read_bytes()).hexdigest()
        previous = None
        for host in args.hosts:
            root = args.output / host / case
            path = root / "trace.txt"
            run(args, host, case, path, "train-trace")
            sample = trace(path, digest, read(args.profiles / host / case / "source.tsv"))
            if previous is not None and sample != previous:
                raise ValueError(f"{case}: different coverage on the training hosts")
            previous = json.loads(json.dumps(sample))
            trials = []
            for i in range(args.rounds):
                trial = root / f"calibrate-{i}.txt"
                run(args, host, case, trial, "train-time", str(i % 2 == 1).lower(), args.repetitions, ops)
                trials.append(trial)
            examples[host].extend(calibration(trials, sample, args.repetitions, ops))
            workloads[host, case] = sample
            recorded.extend([host, case, *row] for row in sample["pairs"])
            for index, site in enumerate(sample["sites"]):
                site_rows.append([host, case, digest, index, site["key"], site["size"], site["closed"], site["kind"],
                                  site["prepare"], site["bind"], site["lengths"], *site["features"][:-1]])
            for observation in sample["guards"]:
                guards.append([host, case, digest, *observation])
            print(host, case, "calibrated", len(sample["sites"]), "loops", flush=True)
    alternatives = []
    for host in args.hosts:
        rates = fit(examples[host])
        prices.append([host, len(examples[host]), *rates])
        weighted = fit(list(weighted_rows({c: workloads[host, c] for c in TRAIN})))
        alternatives.append([host, len(examples[host]), *weighted])
        for case in TRAIN:
            sample = workloads[host, case]
            for mask, delta in sample["deltas"].items():
                estimate = sum(p * x for p, x in zip(rates, union(sample["sites"], mask)))
                effects.append([host, case, mask, delta, round(estimate), round(estimate) - delta])
            root = args.output / host / case
            path = root / f"selection-{args.budget}.txt"
            run(args, host, case, path, "train-pick", args.budget, stdin=request(sample, rates))
            for label, item in choices(path.read_text(), sample["sites"], args.budget).items():
                masks.append([host, case, sample["digest"], args.budget, label, *item.values()])
            alt = root / f"weighted-{args.budget}.txt"
            run(args, host, case, alt, "train-pick", args.budget, stdin=request(sample, weighted))
            choice = choices(alt.read_text(), sample["sites"], args.budget)["savings"]
            masks.append([host, case, sample["digest"], args.budget, "weighted", *choice.values()])
            print(host, case, path.read_text().strip().replace("\n", " / "), flush=True)
        if args.sensitivity:
            for split in [*range(args.rounds), "relative"]:
                rates = fit([row for case in TRAIN for row in sensitivity_rows(workloads[host, case], split)])
                for case in TRAIN:
                    sample = workloads[host, case]
                    path = args.output / host / case / f"sensitivity-{args.budget}-{split}.txt"
                    run(args, host, case, path, "train-pick", args.budget, stdin=request(sample, rates))
                    for label, item in choices(path.read_text(), sample["sites"], args.budget).items():
                        if label in ("cold", "savings"):
                            sensitivity.append([host, case, split, label, *item.values()])
    if args.sensitivity:
        write_table(args.output / "sensitivity.csv", "host case split policy mask bytes savedNs startupNs", sensitivity)
        if args.rounds > 1:
            write_table(args.output / "validation.csv",
                        "host case mask held vmNs measuredNs previousNs absoluteNs noDispatchNs weightedNs",
                        ([host, *row] for host in args.hosts
                         for row in fit_check({c: workloads[host, c] for c in TRAIN}, args.rounds)))
    write_table(args.output / "pairs.csv", "host case process mask sample vmFirst count vmNs candidateNs", recorded)
    write_table(args.output / "prices.csv", "host observations " + " ".join(FEATURES), prices)
    write_table(args.output / "shared.csv", "host case sha256 prepareNs",
                ([host, case, sample["digest"], sample["shared"]] for (host, case), sample in workloads.items()))
    write_table(args.output / "candidates.csv",
                "host case sha256 position site bytes closed kind prepareNs bindNs lengths " + " ".join(FEATURES[:-1]),
                site_rows)
    write_table(args.output / "guards.csv", "host case sha256 body pc opcode checks misses targets", guards)
    write_table(args.output / "fitted.csv", "host case mask measuredNs fittedNs errorNs", effects)
    write_table(args.output / "weighted.csv", "host observations " + " ".join(FEATURES), alternatives)
    write_table(args.output / "choices.csv", "host case sha256 budget policy mask bytes savedNs startupNs", masks)


def arms(plan, host, case):
    source = HOLDOUT.get(case, case)
    with (plan / "choices.csv").open() as stream:
        return [r for r in csv.DictReader(stream) if r["host"] == host and r["case"] == source]


def check_mask(candidates, mask, actual, holdout):
    expected = {r["site"]: (-int(r["entry"]), int(r[r["kind"]]))
                for r in candidates if mask & (1 << int(r["position"]))}
    if len(expected) != mask.bit_count() or set(actual) - expected.keys():
        raise ValueError(f"{mask}: unexpected region {actual.keys()} for {expected}")
    if not holdout:
        for site, counts in expected.items():
            if not counts[0] or counts != actual.get(site, ())[:2]:
                raise ValueError(f"{mask}: wrong work at {site}, expected {counts}, got {actual.get(site)}")


def source_work(candidates, hits):
    """Exclusive work that changed tier under one mask, grouped by the original execution path."""
    kinds = {row["site"]: row["kind"] for row in candidates}
    result = dict.fromkeys(FEATURES[:3], 0)
    for site, (_, paid, _, _) in hits.items():
        result[kinds[site]] += paid
    return list(result.values())


def audit(args):
    with (args.plan / "candidates.csv").open() as stream:
        costs = list(csv.DictReader(stream))
    rows = []
    for case in dict.fromkeys("coremark" if c == "fuel" else c for c in args.cases):
        trained = HOLDOUT.get(case, case)
        digest = hashlib.sha256((args.inputs / (GUESTS.get(trained, trained) + ".wasm")).read_bytes()).hexdigest()
        for host in args.hosts:
            root = args.output / host / case
            candidates = [r for r in costs if (r["host"], r["case"], r["sha256"]) == (host, trained, digest)]
            picks = arms(args.plan, host, case)
            if not candidates or not picks or any(r["sha256"] != digest for r in picks):
                raise ValueError(f"{host}/{case}: unmatched training module")
            warmups = 0 if args.first else 1
            source = None if args.first else read(args.profiles / host / case / "source.tsv")
            if source is None or case == "scroll" and not source["PLACE"]:
                raw = root / "source.tsv"
                run(args, host, case, raw, "source", warmups)
                source = read(raw)
            check_run(source, case, digest, "source")
            for mask in sorted({int(p["mask"]) for p in picks} | {0}):
                label = f"take-{mask}" if mask else "vm"
                path = root / (label + ".tsv")
                run(args, host, case, path, "tier-" + label, warmups)
                data = read(path)
                check_run(data, case, digest, "tier-" + label)
                (fields, _, hits), _ = coverage(source, data, label)
                if mask and [r[:2] for r in data["INSTALL"]] != [[label, "false"]]:
                    raise ValueError(f"{host}/{case}/{mask}: selection was not installed")
                # A first invocation may visit a different subset of the installed sites.
                check_mask(candidates, mask, hits, args.first or trained != case)
                rows.append([host, case, digest, mask, *fields[:7], fields[-1], ",".join(sorted(hits)),
                             *source_work(candidates, hits)])
                print(host, case, mask, *fields[:6], flush=True)
    write_table(args.output / "coverage.csv",
                "host case sha256 mask total fast register entries paid exits refused exitOpcodes sites "
                "fromRegister fromScalar fromManaged", rows)


def paired_saving(processes, policy, metric, rounds):
    """Keep process order intact even when host load moves both medians."""
    data = {}
    for row in processes:
        arm = row["policy"]
        if arm not in ("vm", policy):
            continue
        key = (arm, int(row["round"]))
        value = float(row[metric])
        if key in data or not math.isfinite(value) or value <= 0 or not 0 <= key[1] < rounds:
            raise ValueError(f"{metric}: invalid process {key}")
        data[key] = value
    if len(data) != 2 * rounds:
        raise ValueError(f"{metric}: incomplete pairs for {policy}")
    return median(data["vm", r] - data[policy, r] for r in range(rounds))


def arm_name(mask):
    return "vm" if int(mask) == 0 else f"take-{mask}"


def selected_strategies(policies):
    choices = {p["policy"]: p for p in policies}
    if set(choices) != {"frequency", "closed", "entries", "cold", "savings", "weighted"} or len(choices) != len(policies):
        raise ValueError("incomplete or duplicate selection")
    sizes = {0: 0}
    limit, = {int(p["budget"]) for p in policies}
    for p in policies:
        mask, size = int(p["mask"]), int(p["bytes"])
        if mask < 0 or not 0 <= size <= limit or sizes.setdefault(mask, size) != size:
            raise ValueError(f"{mask}: inconsistent package size or budget")
    return choices


def strategy_effects(choices, keyed, metric):
    """Compare observed pairs directly. Subtracting effects relative to VM loses the pairing."""
    for ref in ("frequency", "closed"):
        base = choices[ref]
        reference = arm_name(base["mask"])
        for label, item in choices.items():
            if label == ref:
                continue
            policy = arm_name(item["mask"])
            same = policy == reference
            interval = ["", "", ""]
            if not same:
                row = keyed[policy, metric, reference]
                interval = [row[k] for k in ("pct", "low", "high")]
            yield [label, item["mask"], item["bytes"], ref, base["mask"], base["bytes"], metric,
                   int(same), *interval]


def replay(args):
    combined, checkpoints, recovery, raw = [], [], [], []
    strategy, diagnostics = [], []
    for case in args.cases:
        source_work = None
        for host in args.hosts:
            policies = arms(args.plan, host, case)
            selections = selected_strategies(policies)
            masks = sorted({int(p["mask"]) for p in policies} - {0})
            digest = hashlib.sha256((args.inputs / (GUESTS.get(HOLDOUT.get(case, case), HOLDOUT.get(case, case)) + ".wasm")).read_bytes()).hexdigest()
            if not policies or any(item["sha256"] != digest for item in policies):
                raise ValueError(f"{case}/{host}: training does not match replay")
            path = args.output / f"{case}-{host}"
            controls = ["vm", *(f"take-{mask}" for mask in masks)]
            cmd = [sys.executable, HERE / "compare.py", args.inputs, args.original, path, "--build", args.build,
                   "--java", args.java, "--hosts", host, "--cases", case, "--rounds", str(args.rounds),
                   "--policies", *controls, "--mode", args.mode, "--max-calls", str(args.max_calls)]
            references = {arm_name(selections[k]["mask"]) for k in ("frequency", "closed")} - {"vm"}
            if references:
                cmd.extend(["--contrast", *sorted(references)])
            if args.separate_coverage:
                cmd.extend(["--separate-coverage", *controls])
            if args.coverage_only:
                cmd.append("--coverage-only")
            cmd.append("--report" if args.report or (path / "results.csv").is_file() else "--resume")
            subprocess.run(cmd, check=True)
            if args.coverage_only:
                continue
            with (path / "results.csv").open() as stream:
                trial = csv.DictReader(stream)
                rows = list(trial)
                header = trial.fieldnames
            with (path / "processes.csv").open() as stream:
                trial = csv.DictReader(stream)
                processes = list(trial)
                process_header = trial.fieldnames
            work = []
            if args.separate_coverage:
                with (path / "coverage.csv").open() as stream:
                    trial = csv.DictReader(stream)
                    work = list(trial)
                    work_header = trial.fieldnames
                if sorted(w["policy"] for w in work) != sorted(controls):
                    raise ValueError(f"{host}/{case}: missing mask diagnostics")
                for w in work:
                    if source_work is not None and w["source"] != source_work:
                        raise ValueError(f"{host}/{case}: different source charges")
                    source_work = w["source"]
                diagnostics.extend(w.values() for w in work)
            if any((r["host"], r["case"], r["sha256"]) != (host, case, digest) for r in [*rows, *processes, *work]):
                raise ValueError(f"{host}/{case}: replay uses a different module")
            combined.extend(r.values() for r in rows)
            raw.extend(r.values() for r in processes)
            keyed = {(r["policy"], r["metric"], r["reference"]): r for r in rows}
            metrics = ([(0, "warmNs"), (1, "firstNs")] if args.mode == "steady"
                       else [(n, f"total{n}Ns") for n in CALLS if n <= args.max_calls])
            for _, metric in metrics:
                strategy.extend([host, case, HOLDOUT.get(case, case), *row]
                                for row in strategy_effects(selections, keyed, metric))
            for p in policies:
                saved, startup = float(p["savedNs"]), float(p["startupNs"])
                points = []
                for n, metric in metrics:
                    base = float(keyed["vm", metric, "original"]["median"])
                    forecast = (saved if n == 0 else n * saved - startup)
                    policy = f"take-{p['mask']}"
                    if p["mask"] == "0":
                        observed, pct, low, high = 0., 0, 0, 0
                    else:
                        value = keyed[policy, metric, "vm"]
                        observed = paired_saving(processes, policy, metric, args.rounds)
                        pct, low, high = (value[x] for x in ("pct", "low", "high"))
                    points.append((n, float(high)))
                    # Keep the error exactly reproducible from the two published nanosecond values.
                    predicted_ns, observed_ns = round(forecast), round(observed)
                    checkpoints.append([host, case, p["case"], p["policy"], p["mask"], metric, base,
                                        predicted_ns, observed_ns, predicted_ns - observed_ns, pct, low, high])
                if args.mode == "lifetime":
                    recovery.append([host, case, p["case"], p["policy"], p["mask"], p["bytes"],
                                     math.floor(startup / saved) + 1 if saved > 0 else None,
                                     points[-1][0], faster_from(points)])
    if args.coverage_only:
        return
    if recovery:
        write_table(args.output / "reuse.csv",
                    "host case trained policy mask bytes predictedFrom throughCalls fasterFrom", recovery)
    if diagnostics:
        write_table(args.output / "coverage.csv", " ".join(work_header), diagnostics)
    write_table(args.output / "strategies.csv",
                "host case trained policy mask bytes reference referenceMask referenceBytes metric sameMask pct low high",
                strategy)
    write_table(args.output / "processes.csv", " ".join(process_header), raw)
    write_table(args.output / "results.csv", " ".join(header), combined)
    write_table(args.output / "prediction.csv",
                "host case trained policy mask metric vmNs predictedSavingNs observedSavingNs errorNs pct low high",
                checkpoints)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("step", choices=("train", "audit", "replay"))
    parser.add_argument("inputs", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--profiles", type=Path)
    parser.add_argument("--plan", type=Path)
    parser.add_argument("--original", type=Path)
    parser.add_argument("--build", type=Path, default=HERE / "build")
    parser.add_argument("--java", default="java")
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--cases", nargs="+", choices=(*TRAIN, *HOLDOUT), default=[*TRAIN, *HOLDOUT])
    parser.add_argument("--rounds", type=int)
    parser.add_argument("--repetitions", type=int, default=6)
    parser.add_argument("--budget", type=int, default=32768)
    parser.add_argument("--mode", choices=("steady", "lifetime"), default="steady")
    parser.add_argument("--max-calls", type=int, choices=CALLS, default=32)
    parser.add_argument("--report", action="store_true")
    parser.add_argument("--first", action="store_true", help="audit the first invocation before any warm-up")
    parser.add_argument("--sensitivity", action="store_true", help="refit by process and normalized pair on training data")
    parser.add_argument("--separate-coverage", action="store_true", help="replay on a build with execution counters off")
    parser.add_argument("--coverage-only", action="store_true", help="prepare separate diagnostics for later replay")
    args = parser.parse_args()
    if args.first and args.step != "audit":
        parser.error("--first is an independent audit of trained masks")
    if args.coverage_only and (args.step != "replay" or not args.separate_coverage):
        parser.error("--coverage-only requires replay --separate-coverage")
    if args.step == "train":
        if not args.profiles or args.repetitions < 2:
            parser.error("training needs stepped profiles and at least two observations")
        args.rounds = args.rounds or 2
        train(args)
    elif args.step == "audit":
        if not args.plan or not args.first and not args.profiles:
            parser.error("supply the trained --plan and either --profiles or --first")
        audit(args)
    else:
        if not args.plan or not args.original:
            parser.error("supply the trained --plan and --original checkout")
        args.rounds = args.rounds or 8
        replay(args)


if __name__ == "__main__":
    main()
