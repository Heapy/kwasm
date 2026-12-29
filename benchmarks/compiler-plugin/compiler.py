"""Capture static call graphs from real Kotlin/Native library compilations and check SCC labels."""

import argparse
import csv
import io
from hashlib import sha256
import json
import os
from pathlib import Path
import shutil
import statistics
import struct
import sys
import time
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE.parent / "vector-study"))
from study import execute, order, paired
sys.path.insert(0, str(HERE.parent / "module-study"))
from process_receipts import artifact_hash, bind, launch_load

SERVICE = "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar"
ARMS = ("plain", "collect", "plugin")
TIERS = {"indexed": "Indexed", "access": "IndexedStore"}
METRICS = ("process", "processCpuNs", "rss", "instructions")
SPANS = ("extractNs", "loadNs", "decodeNs", "analyzeNs", "reportNs")


def assemble(work, libraries=None):
    stage = HERE / "build/stage"
    entries = {}
    classes = stage / "classes"
    for file in sorted(classes.rglob("*")):
        if file.is_file():
            entries[file.relative_to(classes).as_posix()] = file.read_bytes()
    if entries.get(SERVICE, b"").strip() != b"io.heapy.kwasm.plugin.CycleRegistrar":
        raise ValueError(f"{classes}: missing registrar")
    plugin = {k: v for k, v in entries.items() if k == SERVICE or
              (k.startswith("io/heapy/kwasm/plugin/") and not k.startswith("io/heapy/kwasm/plugin/host/"))}
    for key in plugin:
        del entries[key]
    for jar in sorted((stage / "lib").glob("*.jar")):
        if libraries:
            jar = libraries / jar.name
        with zipfile.ZipFile(jar) as source:
            for name in source.namelist():
                if name.startswith("META-INF/") or not name.endswith(".class") or name == "module-info.class":
                    continue
                code = source.read(name)
                if entries.setdefault(name, code) != code:
                    raise ValueError(f"duplicate class {name} in {jar}")
    work.mkdir(parents=True, exist_ok=True)
    for archive, members in (("plugin.jar", plugin), ("kwasm-host.jar", entries)):
        with zipfile.ZipFile(work / archive, "w") as dest:
            for name, code in sorted(members.items()):
                dest.writestr(zipfile.ZipInfo(name), code, compress_type=zipfile.ZIP_DEFLATED)
    guest, = (HERE / "build/compileSync/wasmWasi/main/productionExecutable/kotlin").glob("*.wasm")
    shutil.copyfile(guest, work / "plugin.wasm")
    for name in ("plugin.jar", "kwasm-host.jar", "plugin.wasm"):
        data = (work / name).read_bytes()
        print(name, len(data), sha256(data).hexdigest())


def labels(data):
    """Independent Kosaraju oracle. Two iterative passes, including disconnected vertices."""
    if len(data) < 12 or len(data) % 4:
        raise ValueError("incomplete graph")
    words = struct.unpack(f"<{len(data) // 4}i", data)
    n = words[0]
    if n < 1 or n > len(words) - 2 or words[1] != n + 2 or words[n + 1] != len(words):
        raise ValueError("invalid graph size")
    adj, rev = [], [[] for _ in range(n)]
    for i in range(n):
        start, end = words[i + 1:i + 3]
        if not n + 2 <= start <= end <= len(words):
            raise ValueError("nonmonotone list")
        adj.append(words[start:end])
        for j in adj[-1]:
            if j < 0 or j >= n:
                raise ValueError("edge outside graph")
            rev[j].append(i)
    finished, seen = [], set()
    for i in range(n):
        stack = [i]
        while stack:
            u = stack.pop()
            if u < 0:
                finished.append(~u)
            elif u not in seen:
                seen.add(u)
                stack.append(~u)
                stack.extend(adj[u])
    seen.clear()
    result = [-1] * n
    for i in reversed(finished):
        if i in seen:
            continue
        stack, group = [i], []
        while stack:
            u = stack.pop()
            if u not in seen:
                seen.add(u)
                group.append(u)
                stack.extend(rev[u])
        if len(group) > 1 or i in adj[i]:
            smallest = min(group)
            for u in group:
                result[u] = smallest
    return result


def verify(capture):
    graph = (capture / "graph.bin").read_bytes()
    result = labels(graph)
    output = struct.pack(f"<{len(result)}i", *result)
    if output != (capture / "labels.bin").read_bytes():
        raise ValueError(f"{capture}: guest and Kosaraju disagree")
    calls = len(graph) // 4 - len(result) - 2
    found = [i for i in result if i >= 0]
    if capture.name == "core" and not 0 < len(found) < len(result):
        raise ValueError("held-out core must exercise both recursive and nonrecursive functions")
    print(capture.name, len(result), "functions,", calls, "edges,", len(found), "recursive in",
          len(set(found)), "groups", sha256(graph).hexdigest(), sha256(output).hexdigest())
    return dict(graph=sha256(graph).hexdigest(), labels=sha256(output).hexdigest(),
                nodes=len(result), edges=calls, recursive=len(found), groups=len(set(found)))


def freeze(work, destination):
    destination.mkdir(parents=True, exist_ok=False)
    guest = sha256((work / "plugin.wasm").read_bytes()).hexdigest()
    manifest = {"wasm": guest, "cases": {}}
    for name in ("core", "wat"):
        root = work / name
        capture = json.loads((root / "capture-plugin.json").read_text())
        if capture["identity"]["plugin.wasm"] != guest:
            raise ValueError(f"{name}: wrong capture module")
        manifest["cases"][name] = dict(verify(root), sources=capture["identity"]["sources"])
        shutil.copyfile(root / "graph.bin", destination / f"{name}.bin")
    (destination / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")


def replay(work, source):
    """Keep compiler process measurements and the original graph fixtures independent."""
    manifest = json.loads((source / "manifest.json").read_text())
    wasm = work / "plugin.wasm"
    if sha256(wasm.read_bytes()).hexdigest() != manifest["wasm"]:
        raise ValueError("the measured Kotlin/Wasm guest changed")
    for name in ("core", "wat"):
        graph = (source / f"{name}.bin").read_bytes()
        expected = manifest["cases"][name]
        if sha256(graph).hexdigest() != expected["graph"]:
            raise ValueError(f"{name}: graph changed")
        result = labels(graph)
        raw = struct.pack(f"<{len(result)}i", *result)
        if sha256(raw).hexdigest() != expected["labels"]:
            raise ValueError(f"{name}: labels changed")
        directory = work / "replay" / name
        directory.mkdir(parents=True, exist_ok=True)
        (directory / "graph.bin").write_bytes(graph)
        (directory / "labels.bin").write_bytes(raw)
        shutil.copyfile(wasm, directory / "plugin.wasm")
        if dict(verify(directory), sources=expected["sources"]) != expected:
            raise ValueError(f"{name}: unexpected graph statistics")


def host(work, arm):
    return work / "original" if arm == "original" else work


def invocation(args, name, arm, capture=False, audit=False):
    # These are the JVM defaults of the pinned 2.5.0 konanc launcher on JDK 17.
    home = args.konan.resolve()
    cmd = [args.java, "-ea", "-Xmx3G", "-XX:TieredStopAtLevel=1", "-Dfile.encoding=UTF-8",
           f"-Dkonan.home={home}", "-cp", str(home / "konan/lib/kotlin-native-compiler-embeddable.jar"),
           "org.jetbrains.kotlin.cli.utilities.MainKt", "konanc", "-produce", "library", "-module-name", name,
           "-o", str(args.work / name / "out"), "-opt-in=io.heapy.kwasm.ExperimentalKwasmApi",
           "-opt-in=io.heapy.kwasm.InternalKwasmApi"]
    src = args.source
    if name == "core":
        sources = sorted(p for directory in ("wasm-annotations/src/commonMain", "wasm-core/src/io/heapy/kwasm")
                         for p in (src / directory).rglob("*.kt"))
        cmd.extend(["-Xmulti-platform", "-Xcommon-sources=" + ",".join(map(str, sources))])
    else:
        cmd.extend(["-library", str(args.work / "core/out.klib")])
        sources = sorted((src / "wasm-wat/src").rglob("*.kt"))
    if not sources:
        raise ValueError("no compiler inputs")
    env = {k: v for k, v in os.environ.items() if not k.startswith("KWASM_PLUGIN_")}
    env["LIBCLANG_DISABLE_CRASH_RECOVERY"] = "1"
    if arm != "plain":
        cmd.append(f"-Xplugin={host(args.work, arm) / 'plugin.jar'}")
    if arm not in ("plain", "collect"):
        env["KWASM_PLUGIN_MODULE"] = str(args.work / "plugin.wasm")
    if arm in TIERS:
        env["KWASM_PLUGIN_POLICY"] = arm
    if audit:
        if arm != "original":
            env["KWASM_PLUGIN_PROFILE"] = "source" if arm == "source" else "tiers"
        env["KWASM_PLUGIN_CAPTURE"] = str(args.work / name / f"audit-{arm}")
    elif capture:
        env["KWASM_PLUGIN_CAPTURE"] = str(args.work / name)
    return cmd + list(map(str, sources)), env


def run(args, name, arm, slot, capture=False, audit=False):
    root = args.work / name
    root.mkdir(exist_ok=True, parents=True)
    record = root / f"{slot}-{arm}.json"
    cmd, env = invocation(args, name, arm, capture, audit)
    build = host(args.work, arm)
    identity = {p.name: sha256(p.read_bytes()).hexdigest()
                for p in (build / "plugin.jar", build / "kwasm-host.jar", args.work / "plugin.wasm")}
    identity["environment"] = {k: v for k, v in env.items() if k.startswith("KWASM_PLUGIN_")}
    sources = sha256()
    for arg in cmd:
        if arg.endswith(".kt") and not arg.startswith("-"):
            sources.update(sha256(Path(arg).read_bytes()).digest())
    identity["sources"] = sources.hexdigest()
    if not capture:
        pinned = json.loads((root / "capture-plugin.json").read_text())["identity"]
        if any(identity[k] != pinned[k] for k in ("sources", "plugin.wasm", "plugin.jar")):
            raise ValueError(f"{name}: changed compiler input, guest or extension")
    log = record.with_suffix(".log")
    if record.is_file():
        saved = json.loads(record.read_text())
        if saved["command"] != cmd or saved["identity"] != identity:
            raise ValueError(f"{name} changed command")
        if ("log" in saved or isinstance(slot, int)) and saved.get("log") != sha256(log.read_bytes()).hexdigest():
            raise ValueError(f"{log}: missing or changed compiler log")
        actual = {k: saved["metrics"][k] for k in METRICS}
        actual.update(diagnostics(log, log.read_text(), arm, audit))
        if actual != saved["metrics"]:
            raise ValueError(f"{log}: compiler output differs from saved metrics")
        if isinstance(slot, int):
            return dict(actual, startedNs=saved["startedNs"], load=saved["load"], library=saved["library"])
        return actual
    if args.action == "report":
        raise ValueError(f"{record}: missing compilation")
    if log.exists():
        log.rename(log.with_name(f"{log.name}.incomplete-{time.time_ns()}"))
    product = root / "out.klib"
    before = product.stat() if product.exists() else None
    launch = dict(load=launch_load(), startedNs=time.time_ns()) if isinstance(slot, int) else {}
    text, metrics = execute(cmd, log, env)
    metrics.update(diagnostics(log, text, arm, audit))
    digest = library_digest(product)
    after = product.stat()
    if before and (before.st_ino, before.st_mtime_ns) == (after.st_ino, after.st_mtime_ns):
        raise ValueError(f"{root}: compiler did not update its output")
    if isinstance(slot, int):
        launch["library"] = digest
    pending = record.with_suffix(".tmp")
    pending.write_text(json.dumps(dict(command=cmd, metrics=metrics, identity=identity, **launch,
                                       log=sha256(log.read_bytes()).hexdigest()), indent=2) + "\n")
    pending.replace(record)
    print(name, slot, arm, metrics["process"], metrics.get("analyzeNs"), flush=True)
    return dict(metrics, **launch)


def diagnostics(log, text, arm, audit):
    metrics = {}
    rows = [line.split()[1:] for line in text.splitlines() if line.startswith("CYCLES ")]
    if arm == "plain":
        if rows:
            raise ValueError("unexpected plugin invocation")
    else:
        row, = rows
        metrics.update({k: int(v) for k, v in (pair.split("=") for pair in row)})
        if arm != "collect" and "kwasm found" not in text:
            raise ValueError(f"{log}: missing compiler diagnostic")
    profiles = [line.split()[1:] for line in text.splitlines() if line.startswith("KWASM_PROFILE ")]
    if audit and arm != "original":
        profile, = profiles
        metrics["work"] = {k: int(v) for k, v in (pair.split("=") for pair in profile)}
    elif profiles:
        raise ValueError(f"{log}: unexpected diagnostic counters")
    return metrics


def check_work(arm, work, source):
    if any(v < 0 for v in work.values()):
        raise ValueError(f"{arm}: negative counters")
    paid = sum(v for k, v in work.items() if k != "source" and not k.endswith("Entries"))
    if paid != work["source"] or paid <= 0 or (source is not None and paid != source):
        raise ValueError(f"{arm}: different fuel charge")
    if arm == "source" and work.get("Source") != paid:
        raise ValueError(f"{arm}: overlapping or incomplete work")
    for tier in TIERS.values():
        hits = work.get(tier + "Entries", 0)
        charge = work.get(tier, 0)
        if TIERS.get(arm) == tier and (hits < 1 or charge < 1):
            raise ValueError(f"{arm}: no {tier} execution")
        if (arm in ("source", "plugin") or (arm == "indexed" and tier != "Indexed")) and (hits or charge):
            raise ValueError(f"{arm}: unexpected {tier} execution")
    return paid


def check_invocation(name, arm, metrics, capture):
    if arm == "plain":
        return
    for key in ("hash", "nodes", "edges", "result"):
        if key == "result" and arm == "collect":
            continue
        if metrics[key] != capture[key]:
            raise ValueError(f"{name}/{arm}: drift in {key}")


def audit(args, name, allow_launch):
    root = args.work / name
    expected = verify(root)
    capture = json.loads((root / "capture-plugin.json").read_text())
    evidence = []
    source = None
    for arm in ("source", "plugin", *args.variants):
        if not allow_launch and not (root / f"audit-{arm}.json").exists():
            raise ValueError(f"{arm}: audit this host before measuring")
        metrics = run(args, name, arm, "audit", audit=True)
        check_invocation(name, arm, metrics, capture["metrics"])
        if verify(root / f"audit-{arm}") != expected:
            raise ValueError(f"{name}/{arm}: different IR graph or guest reply")
        if arm != "original":
            source = check_work(arm, metrics["work"], source)
            print(name, arm, metrics["work"])
        identity = json.loads((root / f"audit-{arm}.json").read_text())["identity"]
        evidence.append(dict(case=name, arm=arm, module=identity["plugin.wasm"], sources=identity["sources"],
                             host=identity["kwasm-host.jar"], **expected, **metrics.get("work", {})))
    return evidence


def spans(metrics, arm):
    row = {field: metrics[field] for field in METRICS}
    for key in SPANS:
        if arm == "plain" or (arm == "collect" and key in ("loadNs", "decodeNs", "analyzeNs")):
            row[key] = None
        else:
            if metrics[key] is None or metrics[key] < 0:
                raise ValueError(f"{arm}: missing or negative {key}")
            row[key] = metrics[key]
    row["extensionNs"] = sum(row[field] or 0 for field in SPANS) if arm != "plain" else None
    if row["extensionNs"] is not None and not 0 < row["extensionNs"] <= row["process"]:
        raise ValueError(f"{arm}: inconsistent plugin spans")
    return row


def write_csv(path, rows, report=False):
    stream = io.StringIO(newline="")
    columns = dict.fromkeys(key for row in rows for key in row)
    writer = csv.DictWriter(stream, fieldnames=columns, lineterminator="\n")
    writer.writeheader()
    writer.writerows(rows)
    data = stream.getvalue().encode()
    if report and path.exists():
        if path.read_bytes() != data:
            raise ValueError(f"{path}: recorded table differs from compiler measurements")
        return
    pending = path.with_suffix(".tmp")
    pending.write_bytes(data)
    pending.replace(path)


def library_digest(file):
    if not file.is_file() or file.stat().st_size == 0:
        raise ValueError(f"{file}: missing compiled library")
    return sha256(file.read_bytes()).hexdigest()


def check_prefix(root, orders, expected, report):
    schedule = [root / f"{i}-{arm}.json" for i, arms in enumerate(orders) for arm in arms]
    existing = set(root.glob("[0-9]*-*.json"))
    if existing != set(schedule[:len(existing)]) or (report and len(existing) != len(schedule)):
        raise ValueError(f"{root}: missing or out-of-order compilation")
    last = 0
    for path in schedule[:len(existing)]:
        record = json.loads(path.read_bytes())
        stamp = record.get("startedNs")
        if type(stamp) is not int or stamp <= last:
            raise ValueError(f"{path}: inconsistent compiler launch order")
        if record.get("library") != expected:
            raise ValueError(f"{path}: changed library")
        last = stamp


def bind_series(args, name, arms):
    root = args.work / name
    settings = root / "timing.json"
    if not settings.exists() and (args.action == "report" or any(root.glob("[0-9]*-*.json"))):
        raise ValueError(f"{root}: missing launch schedule")
    compiler = args.konan / "konan/lib/kotlin-native-compiler-embeddable.jar"
    inputs = [compiler, Path(shutil.which(args.java)).resolve()]
    if name == "wat":
        inputs.append(args.work / "core/out.klib")
    # The last audit and the timed invocations share an output path. Keep a
    # stable reference even if the next compiler invocation is interrupted.
    audited = root / "audited.klib"
    if not audited.exists():
        if settings.exists():
            raise ValueError(f"{root}: missing audited library")
        temp = audited.with_suffix(".tmp")
        shutil.copyfile(root / "out.klib", temp)
        temp.replace(audited)
    library = library_digest(audited)
    orders = [order(arms, r) for r in range(args.rounds)]
    bind(settings, dict(arms=arms, orders=orders, library=library,
                        files={str(f): artifact_hash(f) for f in inputs}), True)
    check_prefix(root, orders, library, args.action == "report")
    return library


def contrasts(variants):
    yield "plain", (*ARMS, *variants)
    yield "collect", ("plugin",)
    yield "plugin", variants
    if "original" in variants:
        yield "original", ("plugin", *(arm for arm in variants if arm != "original"))
    if "indexed" in variants:
        yield "indexed", tuple(arm for arm in variants if arm in TIERS and arm != "indexed")


def measure(args):
    rows, processes = [], []
    arms = (*ARMS, *args.variants)
    for name in args.cases:
        root = args.work / name
        manifest = verify(root)
        captured = json.loads((root / "capture-plugin.json").read_text())["metrics"]
        if args.variants:
            audit(args, name, False)
        expected = bind_series(args, name, arms)
        previous = 0
        trials = {arm: [] for arm in arms}
        for r in range(args.rounds):
            for position, arm in enumerate(order(arms, r)):
                row = run(args, name, arm, r)
                if row["startedNs"] <= previous or row["library"] != expected:
                    raise ValueError(f"{name}/{arm}/{r}: launch order or compiler output changed")
                previous = row["startedNs"]
                check_invocation(name, arm, row, captured)
                sample = spans(row, arm)
                files = json.loads((root / f"{r}-{arm}.json").read_bytes())["identity"]
                payload = host(args.work, arm)
                hosted = arm not in ("plain", "collect")
                processes.append(dict(case=name, arm=arm, round=r, position=position, startedNs=row["startedNs"],
                                      load=row["load"], library=expected, sources=files["sources"],
                                      module=files["plugin.wasm"] if hosted else None,
                                      host=files["kwasm-host.jar"] if hosted else None,
                                      plugin=files["plugin.jar"] if arm != "plain" else None,
                                      pluginBytes=(payload / "plugin.jar").stat().st_size if arm != "plain" else 0,
                                      runtimeBytes=(payload / "kwasm-host.jar").stat().st_size if hosted else 0,
                                      guestBytes=(args.work / "plugin.wasm").stat().st_size if hosted else 0, **sample))
                trials[arm].append(sample)
        if library_digest(root / "out.klib") != expected:
            raise ValueError(f"{name}: final output differs from audit")
        for ref, variants in contrasts(args.variants):
            for arm in variants:
                size = sum((host(args.work, arm) / path).stat().st_size for path in ("plugin.jar", "kwasm-host.jar"))
                entry = dict(case=name, arm=arm, reference=ref, rounds=args.rounds, **manifest, library=expected,
                             hostBytes=size if arm not in ("collect", "plain") else None)
                for field in (*SPANS, "extensionNs", *METRICS):
                    data = [r[field] for r in trials[arm]]
                    entry[field] = statistics.median(data) if None not in data else None
                    valid = all((r[field] or 0) > 0 for r in trials[arm] + trials[ref])
                    change = paired(trials[arm], trials[ref], field) if valid else [None] * 3
                    for suffix, value in zip(("Pct", "Low", "High"), change):
                        entry[field + suffix] = value
                rows.append(entry)
    write_csv(args.output, rows, args.action == "report")
    write_csv(args.output.with_name(args.output.stem + "-processes.csv"), processes, args.action == "report")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("action", choices=("pack", "capture", "verify", "measure", "report", "freeze", "replay", "audit"))
    parser.add_argument("--baseline-libs", type=Path, help="pack another host using the same jars from this classpath")
    parser.add_argument("--variants", nargs="+", choices=("original", *TIERS), default=())
    parser.add_argument("--source", type=Path, default=ROOT)
    parser.add_argument("--konan", type=Path, default=Path.home() / ".konan/kotlin-native-prebuilt-macos-aarch64-2.5.0")
    parser.add_argument("--java", default="java")
    parser.add_argument("--cases", choices=("core", "wat"), nargs="+", default=("core", "wat"))
    parser.add_argument("--rounds", type=int, choices=(4, 8, 12, 16), default=4)
    parser.add_argument("--output", type=Path, default=Path("compiler.csv"))
    args = parser.parse_args()
    args.work = args.work.resolve()
    if len(args.cases) != len(set(args.cases)):
        parser.error("cases must be distinct")
    if len(args.variants) != len(set(args.variants)):
        parser.error("variants must be distinct")
    if args.action == "pack":
        assemble(args.work)
        if args.baseline_libs:
            assemble(args.work / "original", args.baseline_libs)
    elif args.action == "audit":
        evidence = [row for name in args.cases for row in audit(args, name, True)]
        write_csv(args.work / "audit.csv", evidence)
    elif args.action == "freeze":
        freeze(args.work, args.work / "inputs")
    elif args.action == "replay":
        replay(args.work, HERE / "inputs")
    elif args.action in ("measure", "report"):
        measure(args)
    else:
        for name in args.cases:
            if args.action == "capture":
                run(args, name, "plugin", "capture", capture=True)
                shutil.copyfile(args.work / "plugin.wasm", args.work / name / "plugin.wasm")
            verify(args.work / name)


if __name__ == "__main__":
    main()
