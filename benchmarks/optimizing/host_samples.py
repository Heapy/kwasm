"""Independently sample the uninstrumented VM in HotSpot or on macOS."""

import argparse
import hashlib
import json
import csv
import re
from collections import Counter
from datetime import datetime
from pathlib import Path
import platform
import subprocess
import time

from profiles import HERE, command, environment, CASES, GUESTS
from process_receipts import artifact_hash


def jvm_artifacts(build):
    return {part: artifact_hash(build / "stage" / part) for part in ("classes", "lib")}


def digest_file(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def checked_profile(recording, policy, case, seconds, artifacts=None):
    """Tie reclassification to the measured code and interval. Legacy captures lack the markers."""
    manifest = recording.with_name("profile.json")
    if not manifest.exists():
        return None
    data = json.loads(manifest.read_text())
    if (data["policy"] != policy or data["case"] != case or data["seconds"] != seconds or
            data["recording"] != digest_file(recording) or
            data["log"] != digest_file(recording.with_name("vm.log")) or
            artifacts is not None and data["artifacts"] != artifacts):
        raise ValueError(f"{recording}: different workload, code or profile")
    return data


def recording_end(profile, seconds):
    # Bound the end by both stdout markers and the duration recorded inside the guest driver.
    # A slow exit or a delayed JFR dump cannot move the interval into VM shutdown.
    start, finish = profile["marks"]["STUDY"], profile["marks"]["SAMPLE"]
    elapsed = profile["elapsedNs"]
    if abs((finish[0] - start[0]) - (finish[1] - start[1])) > 250_000_000:
        raise ValueError("clock changed during profiling")
    end = min(start[0] + elapsed, finish[0]) - 1_000_000_000
    if elapsed < (seconds + 6) * 1_000_000_000 or end - start[0] < (seconds + 1) * 1_000_000_000:
        raise ValueError("sampling interval does not fit between output markers")
    return end / 1e9


def hot_frames(jfr, recording, seconds, on_sample=None, profile=None):
    raw = subprocess.check_output([jfr, "print", "--json", "--events", "jdk.ExecutionSample", recording])
    leaves, parents = Counter(), Counter()
    # Xbatch startup can take longer than the entire sampling window.
    def stamp(data):
        return datetime.fromisoformat(data["startTime"].replace("Z", "+00:00")).timestamp()
    events = [event["values"] for event in json.loads(raw)["recording"]["events"]]
    main = [data for data in events if data["stackTrace"] and data["sampledThread"]["javaName"] == "main"]
    end = (recording_end(profile, seconds) if profile is not None else
           max((stamp(data) for data in main), default=0) - 1)
    for data in main:
        if not end - seconds <= stamp(data) < end:
            continue
        frames = [frame["method"] for frame in data["stackTrace"]["frames"]]
        names = [m["type"]["name"] + "." + m["name"] for m in frames]
        if names:
            if on_sample:
                on_sample(names, [frame["lineNumber"] for frame in data["stackTrace"]["frames"]])
            leaves[names[0]] += 1
            parents.update(set(names))
    if not leaves:
        raise ValueError(f"{recording}: no samples on main thread")
    return {"total": leaves.total(), "self": leaves.most_common(50), "inclusive": parents.most_common(50)}


def native_frames(report):
    """Collapse leaf and deduplicated inclusive weights for the main thread alone."""
    tree = report.split("Call graph:\n", 1)[1].split("\n\n", 1)[0].splitlines()
    total, stack = None, []
    leaves, parents = Counter(), Counter()
    for line in tree:
        if thread := re.match(r"    (\d+) Thread_", line):
            if total is not None:
                break
            if "com.apple.main-thread" in line:
                total = int(thread.group(1))
            continue
        if total is None:
            continue
        prefix, n, symbol = re.fullmatch(r"([ +!:|]+)(\d+) (.+)", line).groups()
        depth = (len(prefix) - 6) // 2
        if depth < 0 or depth > len(stack):
            raise ValueError(f"unrecognised sample indent: {line}")
        name = symbol.split("  (in ")[0]
        del stack[depth:]
        if stack:
            leaves[stack[-1]] -= int(n)
        if name not in stack:
            parents[name] += int(n)
        leaves[name] += int(n)
        stack.append(name)
    if not total or leaves.total() != total or min(leaves.values()) < 0:
        raise ValueError("unbalanced Native main thread profile")
    return {"total": total, "self": leaves.most_common(50), "inclusive": parents.most_common(50)}


def sample(args, case, host):
    out = args.output / host / case
    out.mkdir(parents=True, exist_ok=True)
    if args.report:
        return
    cmd = command(args, host)
    if host == "jvm":
        record = out / "vm.jfr"
        cmd.insert(1, f"-XX:StartFlightRecording=settings=profile,dumponexit=true,filename={record}")
    elif platform.system() != "Darwin":
        raise ValueError("the Native host sample collector requires macOS")
    # Use one long window after the first invocation. Never use these timings for comparisons.
    cmd.extend([args.policy, case, "0", "1", str((args.seconds + 6) * 1000)])
    artifacts = jvm_artifacts(args.build) if host == "jvm" else {"native": artifact_hash(Path(cmd[0]))}
    recording = out / ("vm.jfr" if host == "jvm" else "vm.sample")
    guest = "kotlin" if case == "kotlin-echo" else GUESTS.get(case, case)
    inputs = [guest + ".wasm"] + (["graph.bin", "labels.bin"] if case == "plugin" else [])
    files = {path: digest_file(args.inputs / path) for path in inputs}
    if args.resume and (out / "vm.log").exists():
        info = checked_profile(recording, args.policy, case, args.seconds, artifacts)
        if info is None or info["command"] != cmd or info["inputs"] != files:
            raise ValueError(f"{out}: missing capture manifest or changed inputs")
        return
    if recording.exists() or (out / "profile.json").exists():
        raise ValueError(f"{out}: capture already exists")
    marks = {}
    with (out / "vm.log").open("x") as stream, subprocess.Popen(
        cmd, stdout=subprocess.PIPE if host == "jvm" else stream, stderr=subprocess.STDOUT,
        env=environment(args.inputs), text=True,
    ) as process:
        if host == "jvm":
            for line in process.stdout:
                if line.startswith(("STUDY ", "SAMPLE ")):
                    marks[line.split(maxsplit=1)[0]] = (time.time_ns(), time.monotonic_ns())
                stream.write(line)
        else:
            deadline = time.monotonic() + 120
            while "STUDY name=" not in (out / "vm.log").read_text():
                if process.poll() is not None or time.monotonic() >= deadline:
                    raise ValueError(f"{out}: no warmup marker")
                time.sleep(0.1)
            time.sleep(2)
            subprocess.run(["sample", str(process.pid), str(args.seconds), "1", "-file", out / "vm.sample"], check=True)
        if process.wait():
            raise ValueError(f"{out}: guest failed")
    log = out / "vm.log"
    duration, = re.findall(r"^SAMPLE .+?elapsedNs=(\d+)", log.read_text(), re.MULTILINE)
    info = dict(policy=args.policy, case=case, seconds=args.seconds, command=cmd, artifacts=artifacts, inputs=files,
                recording=digest_file(recording), log=digest_file(log), marks=marks, elapsedNs=int(duration))
    (out / "profile.json").write_text(json.dumps(info, indent=2) + "\n")


def workload(text, case, guest, policy, seconds):
    def record(tag):
        line, = [line for line in text.splitlines() if line.startswith(tag + " ")]
        return dict(x.split("=", 1) for x in line.split()[1:])
    metadata, window = record("STUDY"), record("SAMPLE")
    digest = hashlib.sha256(guest).hexdigest()
    if metadata["name"] != case or int(metadata["bytes"]) != len(guest) or metadata["hash"] != digest:
        raise ValueError(f"{case}: different sampled guest")
    if int(window["count"]) < 1 or int(window["elapsedNs"]) < (seconds + 6) * 1_000_000_000:
        raise ValueError(f"{case}: incomplete sampling window")
    entries = int(metadata["compiledEntries"])
    if entries < 0 or (entries > 0) != policy.startswith("fixed-"):
        raise ValueError(f"{case}/{policy}: unexpected compiled entry count {entries}")
    return digest


def summarize(args, case, host):
    out = args.output / host / case
    guest = "kotlin" if case == "kotlin-echo" else GUESTS.get(case, case)
    digest = workload((out / "vm.log").read_text(), case, (args.inputs / f"{guest}.wasm").read_bytes(),
                      args.policy, args.seconds)
    recording = out / ("vm.jfr" if host == "jvm" else "vm.sample")
    info = checked_profile(recording, args.policy, case, args.seconds)
    summary = hot_frames(args.jfr, recording, args.seconds, profile=info) if host == "jvm" else native_frames(
        recording.read_text())
    (out / "vm.json").write_text(json.dumps(summary, indent=2) + "\n")
    print(host, case, summary["total"], summary["self"][:3], flush=True)
    for mode in ("self", "inclusive"):
        for symbol, count in summary[mode][:15]:
            if count:
                yield [host, case, digest, mode, summary["total"], count,
                       round(100 * count / summary["total"], 3), symbol]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--build", type=Path, default=HERE / "build")
    parser.add_argument("--java", default="java")
    parser.add_argument("--jfr", default="jfr")
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--cases", nargs="+", choices=(*CASES, "plugin"), default=("kotlin", "kotlin-echo", "coremark"))
    parser.add_argument("--policy", choices=("vm", "fixed-class", "fixed-aot", "folded"), default="vm")
    parser.add_argument("--seconds", type=int, default=8)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--report", action="store_true")
    mode.add_argument("--resume", action="store_true", help="reuse verified captures from the same build")
    args = parser.parse_args()
    if args.seconds <= 0:
        parser.error("--seconds must be positive")
    rows = []
    for case in args.cases:
        for host in args.hosts:
            sample(args, case, host)
            rows.extend(summarize(args, case, host))
    with (args.output / "host.csv").open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow("host case sha256 kind total samples pct method".split())
        writer.writerows(rows)


if __name__ == "__main__":
    main()
