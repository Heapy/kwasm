"""Preserve individual rounds and validate their relationship to the published summaries."""

import hashlib
import json
from statistics import median

from lifetime import CALLS, cumulative
from measure import FIELDS, GUESTS, check_entry, order, paired, parse, recovery_totals, verify
from publish import change
import process_receipts
import recovery

COST = ("cleanNs", "editNs", "generationNs", "editGenerationNs", "regions", "emittedBytes", "sourceBytes",
        "guestCodeBytes", "codeBytes", "guestBytes", "bytes")
TIMES = ("decodeNs", "linkNs", *FIELDS, "compiledEntries", "entries", "exits")


PROCESS = ("process", "processCpuNs", "rss", "instructions")
RECOVERY = ("recoveryProcessNs", "recoveryCpuNs", "recoveryRss", "recoveryInstructions")


def launch_info(log, policy, case, mode, text=None, row=None):
    """Report unfiltered launch conditions. Older matrices have no checkpoint manifest."""
    if not (log.parent / "artifacts.json").is_file():
        return {}
    saved = process_receipts.read(log, log.read_text() if text is None else text)
    command = saved["command"]
    # Each invocation appends policy, case, three counts and the operation.
    tail = -6 if mode == "fixed" and command[-1] != "phases" else -7
    if mode == "resume":
        tail = -8
    if command[tail:tail + 2] != [policy, case] or command[tail + 5] != mode:
        raise ValueError(f"{log}: different process or mode")
    metrics = saved["metrics"]
    keys = RECOVERY if mode == "resume" else PROCESS
    if row is not None and any(row[key] != metrics[metric] for key, metric in zip(keys, PROCESS)):
        raise ValueError(f"{log}: different process measurements")
    return saved


def trials(folder, group, builds=False):
    policies = [p for p in group.policies.split() if not builds or p != "kernels"]
    cases = group.cases.split()
    if builds:
        cases = dict.fromkeys(GUESTS.get(c, c) for c in cases)
    else:
        settings = json.loads((folder / "settings.json").read_text())
        if policies != settings["policies"]:
            raise ValueError(f"{folder}: changed launch order")
    for host in group.hosts.split():
        for case in cases:
            root = folder / host / case if builds else folder / f"{host}-{case}"
            report = json.loads((root / "report.json").read_text())
            series = report["trials"]
            rounds = len(series[policies[0]])
            if not rounds or set(series) != set(policies) or any(len(rows) != rounds for rows in series.values()):
                raise ValueError(f"{root}: different trial counts or policy sets")
            if not builds and rounds != settings["rounds"]:
                raise ValueError(f"{root}: missing trial")
            digest, = {row["digest" if builds else "hash"] for rows in series.values() for row in rows}
            for r in range(rounds):
                for position, policy in enumerate(order(policies, r)):
                    row = series[policy][r]
                    if builds:
                        if row != json.loads((root / f"{r}-{policy}/trial.json").read_text()):
                            raise ValueError(f"{root}/{r}-{policy}: build receipt differs")
                    else:
                        verify(series[policies[0]][r], row, "module")
                        check_entry(policy, row)
                        row.update(recovery_totals(row))
                    values = {k: row.get(k) for k in (COST if builds else TIMES)}
                    if not builds:
                        source = launch_info(root / f"{r}-{policy}.log", policy, case, "fixed", row=row)
                        restart = launch_info(root / f"{r}-{policy}-restore.log", policy, case, "resume", row=row) \
                            if row.get("recoveryProcessNs") else {}
                        values.update(startedNs=source.get("startedNs"), load=source.get("load"),
                                      recoveryStartedNs=restart.get("startedNs"), recoveryLoad=restart.get("load"))
                        for metric in ("instructions", "recoveryInstructions"):
                            if not values[metric]:
                                values[metric] = None
                    yield dict(host=host, **{"guest" if builds else "case": case}, sha256=digest, policy=policy,
                               round=r, position=position, **values)


def lifetimes(folder, group, summaries):
    policies = group.policies.split()
    rounds, = {int(row["rounds"]) for row in summaries}
    expected = {(r["host"], r["case"], r["policy"], int(r["calls"])): r for r in summaries}
    calls = sorted({key[-1] for key in expected})
    for host in group.hosts.split():
        for case in group.cases.split():
            series = {p: [] for p in policies}
            reference = None
            for r in range(rounds):
                for position, policy in enumerate(order(policies, r)):
                    log = folder / f"{host}-{case}/{r}-{policy}.log"
                    text = log.read_text()
                    launch = launch_info(log, policy, case, "lifetime", text)
                    usage = {k: launch.get("metrics", {}).get(k) or None for k in PROCESS}
                    row = parse(text, case, 0)
                    if reference is None:
                        reference = row
                    verify(reference, row, "module")
                    check_entry(policy, row)
                    elapsed = cumulative(text, calls, row["setupNs"])
                    series[policy].append(elapsed)
                    yield dict(host=host, case=case, sha256=row["hash"], policy=policy, round=r, position=position,
                               startedNs=launch.get("startedNs"), load=launch.get("load"), **usage,
                               decodeNs=row["decodeNs"], linkNs=row["linkNs"], coldNs=row["coldNs"],
                               afterFirstNs=elapsed[calls[-1]] - elapsed[1] if len(calls) > 1 else None,
                               **{f"total{n}Ns": elapsed.get(n) for n in CALLS})
            for policy, times in series.items():
                for n in calls:
                    summary = expected.pop((host, case, policy, n))
                    actual = [median(t[n] for t in times), *(round(x, 3) for x in paired(times, series[policies[0]], n))]
                    if actual != [float(summary[k]) for k in ("totalNs", "pct", "low", "high")]:
                        raise ValueError(f"{host}/{case}/{policy}/{n}: changed paired result")
    if expected:
        raise ValueError(f"{folder}: unmatched lifetime observations")


def entries(folder, group, summaries):
    """Check all entry snapshots and paired timings, then add totals on the already-linked host."""
    policies = group.policies.split()
    lookup = {(row["host"], row["case"], row["policy"]): row for row in summaries}
    for case in group.cases.split():
        root = folder / case
        image = (root / "entry.bin").read_bytes()
        digest = hashlib.sha256(image).hexdigest()
        result = None
        for host in group.hosts.split():
            report = json.loads((root / f"{host}.json").read_text())
            rows = {p: lookup.pop((host, case, p)) for p in policies}
            rounds, = {int(row["rounds"]) for row in rows.values()}
            if set(report) != set(policies) or any(len(series) != rounds for series in report.values()):
                raise ValueError(f"{root}/{host}: inconsistent replay counts")
            for policy, row in rows.items():
                capture = (root / f"{host}-{policy}.log").read_text()
                value, size = recovery.image_header(capture, row["sha256"])
                if result is None:
                    result = value
                if (result != value or size != len(image) or int(row["snapshot"]) != size or
                        row["snapshotSha256"] != digest):
                    raise ValueError(f"{root}/{host}/{policy}: different entry snapshot or result")
            for r in range(rounds):
                for position, policy in enumerate(order(policies, r)):
                    log = root / f"{host}-{r}-{policy}.log"
                    sample = recovery.replay(log.read_text(), policy, case, result)
                    item = report[policy][r]
                    if item != sample or item["entries"] != int(rows[policy]["entries"]):
                        raise ValueError(f"{log}: entry replay changed")
                    for phase in ("cold", "reused"):
                        item[phase + "ContinueNs"] = item[phase + "RestoreNs"] + item[phase + "ResumeNs"]
                    yield dict(host=host, case=case, sha256=rows[policy]["sha256"], snapshotSha256=digest,
                               round=r, position=position, policy=policy, **item)
            for policy, samples in report.items():
                row = rows[policy]
                for metric in (*recovery.TIMERS, "coldContinueNs", "reusedContinueNs"):
                    stats = {metric: median(s[metric] for s in samples)}
                    change(stats, metric, paired(samples, report["vm"], metric))
                    for key, value in stats.items():
                        if key in row and float(row[key]) != value:
                            raise ValueError(f"{root}/{host}/{policy}: changed {key}")
                        row[key] = value
    if lookup:
        raise ValueError(f"{folder}: unmatched entry observations")
