"""Compare aligned i32 access to kwasm memory and an OS mapping. Run from the repository root."""

import argparse
import math
import os
from pathlib import Path
import platform
import statistics
import subprocess

from register_study import interval, write


def measure(command, backend, pattern, path):
    with path.open("x") as log:
        with subprocess.Popen([*command, backend, pattern], stdout=log) as process:
            _, status, usage = os.wait4(process.pid, 0)
            process.returncode = os.waitstatus_to_exitcode(status)
            if process.returncode:
                raise RuntimeError(f"probe failed, see {path}")
    rows = path.read_text().splitlines()
    setup, *samples = [dict(pair.split("=") for pair in line.split()[1:]) for line in rows]
    if len(samples) != 7 or any(int(s["ops"]) != 1048576 for s in samples):
        raise ValueError(f"unexpected sample counts in {path}")
    return dict(setup=int(setup["ns"]), touch=int(setup["touch"]),
                rss=usage.ru_maxrss * (1 if platform.system() == "Darwin" else 1024),
                ns=statistics.mean(int(s["ns"]) / int(s["ops"]) for s in samples))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--target", default="macosArm64", choices=("macosArm64", "linuxArm64", "linuxX64"))
    args = parser.parse_args()
    args.output.mkdir(parents=True)
    jvm = Path("benchmarks/build/register-study/jvm")
    commands = {
        "jvm": [args.java, "-Xbatch", "-Xmx512m", "-cp", os.pathsep.join(map(str, (jvm / "classes", jvm / "lib/*"))),
                "io.heapy.kwasm.benchmarks.memory.MemoryStudyKt"],
        "native": [f"benchmarks/build/bin/{args.target}/memoryStudyReleaseExecutable/memory-study.kexe"],
    }
    summary = {}
    for host, command in commands.items():
        for pattern in ("small", "hot", "scattered"):
            pair = {"portable": [], "mapped": []}
            for i, reverse in enumerate((False, True, True, False) * 2):
                for backend in reversed(pair) if reverse else pair:
                    path = args.output / f"{host}-{pattern}-{i}-{backend}.log"
                    pair[backend].append(measure(command, backend, pattern, path))
            medians = {arm: {k: statistics.median(row[k] for row in rows) for k in rows[0]}
                       for arm, rows in pair.items()}
            effect = interval([math.log(b["ns"] / a["ns"]) for a, b in zip(*pair.values())])
            summary[f"{host}/{pattern}"] = dict(medians=medians, mappedPercent=effect, pairs=pair)
            print(host, pattern, medians, effect, flush=True)
    write(args.output / "summary.json", summary)


if __name__ == "__main__":
    main()
