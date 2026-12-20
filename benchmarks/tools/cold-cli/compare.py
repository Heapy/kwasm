"""Launch a Kotlin/WASI command in a fresh process for every observation."""

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import platform
import statistics
import subprocess
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from register_study import interval


def launch(command, guest, log):
    with log.open("xb") as output:
        start = time.perf_counter_ns()
        with subprocess.Popen([*command, guest, "13", "29"], stdout=output, stderr=subprocess.STDOUT) as process:
            _, status, usage = os.wait4(process.pid, 0)
            elapsed = time.perf_counter_ns() - start
            process.returncode = os.waitstatus_to_exitcode(status)
    if process.returncode or log.read_bytes() != b"sum = 42\n":
        raise RuntimeError(f"unexpected command output, see {log}")
    return dict(elapsedNs=elapsed, rss=usage.ru_maxrss * (1 if platform.system() == "Darwin" else 1024))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("guest", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jars", type=Path, nargs=2, required=True, help="directories containing command.jar")
    parser.add_argument("--stages", type=Path, nargs=2, required=True, help="C variant staging directories")
    parser.add_argument("--native", type=Path, nargs=2, required=True, help="Native kwasm executables")
    args = parser.parse_args()
    args.output.mkdir(parents=True)
    commands = {
        "native": [[path] for path in args.native],
        "jvm": [[args.java, "-cp", os.pathsep.join(map(str, (jar / "command.jar", stage / "jvm/lib/*"))), "ColdCliKt"]
                for jar, stage in zip(args.jars, args.stages)],
    }
    summary = {"guestSha256": hashlib.sha256(args.guest.read_bytes()).hexdigest()}
    for host, pair in commands.items():
        results = [[], []]
        for i, order in enumerate(("01", "10", "10", "01") * 4):
            for arm in map(int, order):
                results[arm].append(launch(pair[arm], args.guest, args.output / f"{host}-{arm}-{i}.log"))
        summary[host] = dict(pairs=results)
        for key in ("elapsedNs", "rss"):
            medians = [statistics.median(sample[key] for sample in series) for series in results]
            effect = interval([math.log(b[key] / a[key]) for a, b in zip(*results)])
            summary[host][key] = dict(medians=medians, percent=effect)
            print(host, key, medians, effect)
    (args.output / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")


if __name__ == "__main__":
    main()
