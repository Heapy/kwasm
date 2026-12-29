"""Join the one-guest reports by delivered artifact and show their runtime trade-offs."""

from collections import defaultdict
import math

from register_study import mean_interval


def packages(archive):
    def key(row):
        mode = row["policy"]
        return row["target"], row["group"], row["host"], row["guest"], "vm" if mode == "kernels" else mode

    builds = {}
    for build in archive["builds"]:
        ident = key(build)
        if ident in builds:
            raise ValueError(f"{ident}: duplicate artifact")
        builds[ident] = build
    used = set()
    for call in archive["calls"]:
        if not call["group"].startswith("single-"):
            continue
        ident = key(call)
        build = builds.get(ident)
        if build is None or build["sha256"] != call["sha256"] or build["reference"] != call["reference"]:
            raise ValueError(f"{ident}: missing or mismatched artifact")
        used.add(ident)
        yield call, build
    if used != builds.keys():
        raise ValueError(f"unmeasured artifacts: {sorted(builds.keys() - used)}")


def paired_costs(rows):
    by_key = defaultdict(dict)
    for r in rows:
        key = (r["target"], r["group"], r["host"], r.get("case", r.get("guest")), r["sha256"], r["policy"])
        slot = int(r["round"])
        if slot in by_key[key]:
            raise ValueError(f"{key}: duplicate observation {slot}")
        by_key[key][slot] = r

    def difference(row, metric, rounds):
        key = row["target"], row["group"], row["host"], row.get("case", row.get("guest")), row["sha256"]
        control, variant = by_key[key + ("vm",)], by_key[key + (row["policy"],)]
        expected = set(range(rounds))
        if variant.keys() != expected or control.keys() != expected:
            raise ValueError(f"{key}: incomplete {metric} pairs")
        deltas = []
        for i in range(rounds):
            a, b = variant[i][metric], control[i][metric]
            if not (a and b and 0 < a < math.inf and 0 < b < math.inf):
                raise ValueError(f"{key}: invalid {metric}")
            deltas.append(a - b)
        return mean_interval(deltas)

    return difference


def executed(row):
    """Separate an observed package effect from time saved in optimized code."""
    return int(row["compiled"]) > 0 or int(row["kernels"]) > 0


def sessions(build, session):
    """First count where one build and that many equal-length sessions are faster and stay faster."""
    if session >= 0:
        return None
    return max(1, math.floor(build / -session) + 1)


def amortization(archive):
    """Pair within each series. A build trial is independent of the runtime trial of the same index."""
    build = paired_costs(archive["build-pairs"])
    lifetime = paired_costs(archive["lifetime-processes"])
    cli = paired_costs(archive["processes"])
    counts = defaultdict(dict)
    for r in archive["lifetime"]:
        key = (r["target"], r["group"], r["host"], r["case"], r["policy"])
        counts[key][int(r["calls"])] = int(r["rounds"])
    for row, artifact in packages(archive):
        if row["policy"] == "vm":
            continue
        key = row["target"], row["group"], row["host"], row["case"], row["policy"]
        costs = {phase: build(artifact, phase + "Ns", artifact["rounds"]) for phase in ("clean", "edit")}
        command = row["case"] == "cli"
        lengths = {1: row["rounds"]} if command else counts[key]
        if not lengths:
            raise ValueError(f"{key}: no measured lifetime")
        for calls, rounds in sorted(lengths.items()):
            metric = "process" if command else f"total{calls}Ns"
            elapsed = (cli if command else lifetime)(row, metric, rounds)
            effect = {col: row[col] for col in ("target", "group", "host", "case", "sha256", "policy")}
            effect.update(executed=int(executed(row)), calls=calls, buildPairs=artifact["rounds"], sessionPairs=rounds)
            for phase, values in {**costs, "session": elapsed}.items():
                for suffix, value in zip(("DeltaNs", "LowNs", "HighNs"), values):
                    effect[phase + suffix] = round(value, 2)
            for phase, values in costs.items():
                effect[phase + "Sessions"] = sessions(values[0], elapsed[0])
                # Two one-sided 97.5% upper bounds jointly cover both costs
                # at approximately 95% for this particular session length.
                effect[phase + "UpperSessions"] = sessions(values[2], elapsed[2])
            yield effect


def lifetime_key(row):
    # A matrix lifetime uses the same packages as its corresponding steady-state series.
    groups = {"core-life": "core-jit", "pass-life": "passes", "native-life": "native", "jvm-life": "jvm"}
    group = row["group"]
    return row["target"], groups.get(group, group), row["host"], row["case"], row["policy"]


def repeatability(calls, totals=()):
    """Compare within-run effects across two independent packaging experiments."""
    lifetime = defaultdict(dict)
    for point in totals:
        name, count = lifetime_key(point), int(point["calls"])
        if point["reference"] != "vm" or count in lifetime[name] or count <= 0:
            raise ValueError(f"{name}: invalid lifetime comparison at {count}")
        lifetime[name][count] = point

    def key(row):
        return row["target"], row["host"], row["case"], row["policy"]

    single = {}
    for row in calls:
        if row["group"].startswith("single-"):
            if key(row) in single:
                raise ValueError(f"{key(row)}: duplicate single-guest comparison")
            single[key(row)] = row
    for row in calls:
        if row["group"].startswith("single-") or row["policy"] == "vm" or row["reference"] != "vm":
            continue
        packaged = single.get(key(row))
        if not packaged:
            continue
        for field in ("sha256", "reference", "source", "operations", "warmups", "samples"):
            if row[field] != packaged[field]:
                raise ValueError(f"{key(row)}: noncomparable {field}")
        same_path = all(row[k] == packaged[k] for k in ("compiled", "kernels", "entries", "exits"))
        metrics = ["process"] if row["case"] == "cli" else ["setupNs", "warmNs"]
        for phase in ("coldRecoveryNs", "reusedRecoveryNs"):
            if all(series.get(phase + "Pct") is not None for series in (row, packaged)):
                metrics.append(phase)
        matrix_times = lifetime[lifetime_key(row)]
        single_times = lifetime[lifetime_key(packaged)]
        common = sorted(matrix_times.keys() & single_times.keys())
        tests = [(metric, row, packaged) for metric in metrics]
        tests.extend((f"total{n}Ns", matrix_times[n], single_times[n]) for n in common)
        for metric, left, right in tests:
            item = dict(target=row["target"], host=row["host"], case=row["case"], policy=row["policy"],
                        metric=metric, samePath=int(same_path), executed=int(executed(row) and executed(packaged)))
            for prefix, series in (("matrix", left), ("single", right)):
                item[prefix + "Group"] = series["group"]
                item[prefix + "Rounds"] = int(series["rounds"])
                for suffix in ("Pct", "Low", "High"):
                    field = suffix.lower() if "calls" in series else metric + suffix
                    item[prefix + suffix] = float(series[field])
            if not same_path:
                status = "different-path"
            elif max(item["matrixHigh"], item["singleHigh"]) < 0:
                status = "faster"
            elif min(item["matrixLow"], item["singleLow"]) > 0:
                status = "slower"
            elif item["matrixHigh"] < 0 < item["singleLow"] or item["singleHigh"] < 0 < item["matrixLow"]:
                status = "opposite"
            else:
                status = "inconclusive"
            yield dict(item, conclusion=status)


def ms(row, metric):
    return f"{float(row[metric]) / 1e6:,.3f}"


def effect(row, metric):
    if row["policy"] == "vm":
        return "—"
    change, low, high = (float(row[metric + suffix]) for suffix in ("Pct", "Low", "High"))
    return f"{change:+.1f} [{low:+.1f}, {high:+.1f}]"


def reuse(row):
    last, first = row["throughCalls"], row["fasterFrom"]
    if not last or row["policy"] == "vm":
        return "—"
    if not executed(row):
        return f"VM only / {last}"
    return f"{first or '–'} / {last}"


def final_costs(archive, by_host):
    """Report one fixed endpoint per case, including losses and inconclusive upper bounds."""
    yield """## Including the host build

Each row uses the longest measured session for its export, including decode
and link. CLI uses one full command. Rows require verified work in the
selected tier. The [full table](amortization.csv) also includes zero-work
controls and all shorter sessions. Session Δ is the mean paired time
difference in ms against VM with a pointwise 95% interval. A positive
number means that the candidate took longer.

The last two columns give the number of sessions needed to repay one build
of that type. Each shows the estimate followed by a conservative calculation
using upper bounds for both build and runtime. A dash means no sustained
saving under the corresponding estimate. These calculations compare time
on the same machine and exclude downloading and distributing the package.
See the [method](../README.md#combined-reports).
"""
    costs = {(lifetime_key(r), r["calls"]): r for r in archive["amortization"]}
    for (target, host), series in by_host.items():
        yield f"### {target} · {'JVM' if host == 'jvm' else 'Kotlin/Native'} · sessions\n"
        yield "| Export | Mode | Calls | Session Δ ms | Sessions per clean build | Sessions per edit |"
        yield "|---|---|---:|---:|---:|---:|"
        for row, _ in series:
            if row["policy"] == "vm" or not executed(row):
                continue
            count = 1 if row["case"] == "cli" else row["throughCalls"]
            cost = costs[lifetime_key(row), count]
            effect, low, high = (cost["session" + k + "Ns"] / 1e6 for k in ("Delta", "Low", "High"))
            clean, edit = (" / ".join(str(cost[p + k] or "—") for k in ("Sessions", "UpperSessions"))
                           for p in ("clean", "edit"))
            yield (f"| {row['case']} | {row['policy']} | {count:,} | {effect:+,.2f} [{low:+,.2f}, {high:+,.2f}] "
                   f"| {clean} | {edit} |")
        yield ""


def report(archive):
    by_host = defaultdict(list)
    for row, build in packages(archive):
        by_host[row["target"], row["host"]].append((row, build))
    lines = ["""# Single-guest delivery measurements

Each package contains one module. The kernel switch reuses the VM executable.
Compilation, layout and scrolling share a module. See the [method](../README.md#interpretation)
and [decisions](../MODULES.md). Clean and edit times are seconds. Package size
includes the guest and driver. RSS covers the full process. Both sizes use MiB.
First call includes decoding and linking. Rate is warm calls/s, except for CLI
which shows the single process duration in ms. Δ gives the paired time change
against VM and its pointwise 95% interval, in percent. Outside gives the
percentage of fuel charged by kernels or compiled regions in a separate run.

Reuse shows the first measured call count with an upper time bound below
zero for that and all later samples, followed by the last measured count.
A dash before the slash means no crossing. VM only means zero fuel was charged
in the requested tier. The raw timing series retains any apparent crossing
in those controls. A crossing only at the final count has no later confirmation.
The series includes setup and excludes the host
build. [Sessions per build](amortization.csv) includes one clean or edited
build. The underlying [builds](builds.csv), [calls](calls.csv) and
[lifetime samples](lifetime.csv) give more digits and paired intervals.
"""]
    for (target, host), series in by_host.items():
        lines.append(f"## {target} · {'JVM' if host == 'jvm' else 'Kotlin/Native'}\n")
        lines.extend(["| Export | Mode | Clean / edit | Package / RSS | First ms | Rate or CLI ms | Time Δ % | Outside % | Reuse |",
                      "|---|---|---:|---:|---:|---:|---:|---:|---:|"])
        for row, build in series:
            cli = row["case"] == "cli"
            rate = ms(row, "process") + " ms" if cli else f"{float(row['opsPerSecond']):,.2f}"
            lines.append(
                f"| {row['case']} | {row['policy']} | {float(build['cleanNs']) / 1e9:.2f} / "
                f"{float(build['editNs']) / 1e9:.2f} | {float(build['bytes']) / 2**20:.3f} / "
                f"{float(row['rss']) / 2**20:.1f} | {ms(row, 'setupNs')} | {rate} | "
                f"{effect(row, 'process' if cli else 'warmNs')} | {float(row['outsideVmPercent']):.2f} | {reuse(row)} |"
            )
        lines.append("")
    lines.append("""## Recovery

Times in ms separate restore from continuing the guest. The first pair
uses a new process. The second uses a fresh store in the same process.
State and suspend restore inside the loop in the single-guest artifacts.
Other exports use the independent [entry-image study](entry.csv) with
canonical NaNs. Its portable policy uses Kotlin AOT and its VM and
kernel policies serve as controls. The image is identical across modes.
The totals are medians of sums within each process. For state and suspend
they include the timed setup of the module and store, restoration and
continuation. For the [entry processes](entry-processes.csv) they start
after linking. All exclude file I/O and host startup.
""")
    for (target, host), series in by_host.items():
        lines.append(f"### {target} · {'JVM' if host == 'jvm' else 'Kotlin/Native'}\n")
        lines.extend(["| Export | Mode | Image bytes | Cold restore / continue | Reused restore / continue | Cold / reused total |",
                      "|---|---|---:|---:|---:|---:|"])
        server = [r for r, _ in series if r["case"] in ("state", "suspend")]
        entry = [r for r in archive["entry"] if (r["target"], r["host"]) == (target, host)]
        for row in server + entry:
            suffix = "RecoveryNs" if row["case"] in ("state", "suspend") else "ContinueNs"
            lines.append(
                f"| {row['case']} | {row['policy']} | {int(float(row['snapshot'])):,} | "
                f"{ms(row, 'coldRestoreNs')} / {ms(row, 'coldResumeNs')} | "
                f"{ms(row, 'reusedRestoreNs')} / {ms(row, 'reusedResumeNs')} | "
                f"{ms(row, 'cold' + suffix)} / {ms(row, 'reused' + suffix)} |"
            )
        lines.append("")
    if by_host:
        lines.extend(final_costs(archive, by_host))
    return "\n".join(lines)
