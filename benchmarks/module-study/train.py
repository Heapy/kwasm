"""Train only on the alternative compiler seed, viewport, scroll position and interpolation step."""

import argparse
from collections import Counter
import hashlib
from pathlib import Path
import subprocess

from measure import command, environment


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("vm", type=Path)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    digest = hashlib.sha256((args.inputs / "guest.wasm").read_bytes()).hexdigest()
    header = f"kwasm-profile-1 {digest}"
    profiles = []
    for host in ("jvm", "native"):
        entries, edges = Counter(), Counter()
        for case in ("compile", "layout", "scroll"):
            process = subprocess.run([*command(args.vm, host, args.java), "vm", case, "0", "0", "1", "train"],
                                     capture_output=True, text=True, env=environment(args.inputs), check=True)
            data = process.stdout.split("PROFILE-BEGIN\n")[1].splitlines()
            if data[0] != header:
                raise ValueError(f"{case}: different guest during training")
            for line in data[1:]:
                index, calls, loops = map(int, line.split())
                entries[index] += calls
                edges[index] += loops
        profiles.append(header + "\n" + "".join(f"{i} {entries[i]} {edges[i]}\n" for i in sorted(entries)))
    if profiles[0] != profiles[1]:
        raise ValueError("JVM and Native training counts differ")
    (args.inputs / "guest.profile").write_text(profiles[0])


if __name__ == "__main__":
    main()
