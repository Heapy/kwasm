"""Compare portable fuel and explicit-pause images and resume them in fresh host processes."""

import argparse
import hashlib
from pathlib import Path
import subprocess

from measure import check_entry, command, fields, parse, verify

PAUSE = "io.heapy.kwasm.study.PauseKt"


def targets(args, case):
    for host in args.hosts:
        yield host, "vm", "vm"
        if args.vm_only:
            continue
        if host == "jvm":
            for policy in ("kotlin", "class", "jit"):
                yield host, "jvm", policy
        elif case == "state":
            for policy in ("kotlin", "globals"):
                yield host, "state", policy
        else:
            for policy in ("kotlin", "c", "llvm", "clang", "patch"):
                yield host, "native", policy


def transfer(args, case):
    images = {}
    if args.compare:
        for how in ("fuel", "pause"):
            images[how] = (args.compare / f"{case}-{how}.bin").read_bytes()
    if "jvm" in args.hosts and not args.vm_only:
        # The probe itself checks the VM and JVM JIT at the same paid backedge.
        launcher = command(args.run / "jvm", "jvm", args.java)[:-1]
        image = args.output / f"{case}-pause.bin"
        subprocess.run([*launcher, PAUSE, args.inputs / f"{case}.wasm", image], check=True)
        local = image.read_bytes()
        if local != images.setdefault("pause", local):
            raise ValueError(f"{case}: different paused image")

    digest = hashlib.sha256((args.inputs / f"{case}.wasm").read_bytes()).hexdigest()
    reference = None
    consumers = []
    for host, binary, policy in targets(args, case):
        cmd = [*command(args.run / binary, host, args.java), policy, case, "0", "0", "1"]
        row = parse(subprocess.check_output([*cmd, "breakdown"], text=True), case, 0)
        if reference is None:
            reference = row
        verify(reference, row, "module")
        check_entry(policy, row)
        local = bytes.fromhex(row["snapshotHex"])
        if row["hash"] != digest or local != images.setdefault("fuel", local):
            raise ValueError(f"{host}/{case}/{policy}: different guest or fuel image")
        consumers.append((host, policy, cmd))

    for how, data in images.items():
        path = args.output / f"{case}-{how}.bin"
        path.write_bytes(data)
        for host, policy, cmd in consumers:
            text = subprocess.check_output([*cmd, "resume", path, "phases"], text=True)
            result = fields(text, "RESTORE")
            if result["result"] != reference["result"] or result["bytes"] != len(data):
                raise ValueError(f"{host}/{case}/{policy}: different continuation")
            for key in ("entries", "again"):
                if (result[key] > 0) != (policy != "vm"):
                    raise ValueError(f"{host}/{case}/{policy}: unexpected compiled entries during {key}")
        print(case, how, len(data), hashlib.sha256(data).hexdigest(), len(consumers), "hosts", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run", type=Path)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--compare", type=Path, help="directory with images from another host")
    parser.add_argument("--hosts", nargs="+", choices=("jvm", "native"), default=("jvm", "native"))
    parser.add_argument("--vm-only", action="store_true", help="use only the vm stage to check incoming images")
    parser.add_argument("--cases", nargs="+", choices=("suspend", "state"), default=("suspend", "state"))
    args = parser.parse_args()
    if (args.vm_only or "jvm" not in args.hosts) and not args.compare:
        parser.error("supply --compare or include a JVM JIT producer")
    args.output.mkdir(parents=True)
    for case in args.cases:
        transfer(args, case)


if __name__ == "__main__":
    main()
