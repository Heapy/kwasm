"""Join full, restored per-host conformance reports from the two pinned verifiers."""

import argparse
import csv
import json
from pathlib import Path
import re

from pinned_wasm import COMMANDS, COMPONENT_IMAGES, CORE_IMAGES, SERVICE_IMAGES, core_opcodes


HOSTS = ("jvmTest", "macosArm64Test", "iosSimulatorArm64Test", "linuxArm64", "linuxX64")
SHARED = ("wasi-0.1", "wasi-0.2", "wasi-0.3", "wit-link", "wit-calls", "compatibility", "snapshots", "http-transfer")
IMAGES = {"portable.bin", *(f"{name}.bin" for name in CORE_IMAGES + COMPONENT_IMAGES),
          *(f"http-p{v}.bin" for v in SERVICE_IMAGES)}


def counts(target, core):
    if (core["manifests"], core["commands"], core["opcodes"]) != (
            len(COMMANDS), sum(COMMANDS.values()), len(core_opcodes())):
        raise ValueError(f"{target}: incomplete Core corpus")
    row = {k: core[k] for k in ("manifests", "commands", "opcodes")}
    compiled = core["compiled"]
    for backend, key in (("Kotlin AOT", "kotlin"), ("Managed register", "register"),
                         ("JVM bytecode", "bytecode"), ("JVM JIT", "jit")):
        fields = ["functions", "entries"]
        if key == "jit":
            fields = ["armed", "loaded", "entries", "refusals"]
        elif key in ("kotlin", "register"):
            fields.append("managed")
        expected = target == "jvmTest" or not backend.startswith("JVM")
        data = compiled.get(backend, {})
        if set(data) != (set(fields) if expected else set()) or any(
                type(n) is not int or n <= 0 for n in data.values()) or data.get("managed", 0) > data.get("entries", 0):
            raise ValueError(f"{target}: incomplete {backend} execution")
        for field in fields:
            row[key + field.capitalize()] = data.get(field)
    return row


def matrix(reports, targets=HOSTS):
    if len(set(targets)) < 2 or len(set(targets)) != len(targets):
        raise ValueError("specify at least two distinct hosts")
    revision = None
    common = {}
    rows = []
    for target in targets:
        for family in ("core", *SHARED):
            path = reports / target / f"{family}.json"
            doc = json.loads(path.read_bytes())
            if revision is None:
                revision = doc["revision"]
            if not revision or (doc["revision"], doc["target"], doc["family"]) != (revision, target, family):
                raise ValueError(f"{path}: different revision, target or report family")
            data = doc["results"]
            if family == "core":
                rows.append(dict(target=target, revision=revision, **counts(target, data)))
            elif not data or data != common.setdefault(family, data):
                raise ValueError(f"{path}: different or missing cross-host observations")

    snaps = common["snapshots"]
    if snaps["mode"] != "restored" or set(snaps["files"]) != IMAGES:
        raise ValueError("require the complete set of externally restored images on every host")
    images = []
    for name, info in sorted(snaps["files"].items()):
        if info["size"] < 1 or not re.fullmatch(r"[a-f0-9]{64}", info["sha256"]):
            raise ValueError(f"{name}: invalid image record")
        images.append(dict(image=name, **info))

    services = common["http-transfer"]
    if set(services) != set(SERVICE_IMAGES.values()):
        raise ValueError("missing HTTP continuation")
    requests = []
    for version, guest in SERVICE_IMAGES.items():
        record = services[guest]
        if (not 100_000_000 > record["before"] > record["after"] >= 0 or record["calls"] < 1
                or not all(re.fullmatch(r"[a-f0-9]{64}", record[k]) for k in ("sha256", "imports", "final"))):
            raise ValueError(f"{guest}: invalid post-restore request")
        requests.append(dict(guest=guest, image=f"http-p{version}.bin", **record))

    fixtures = int(re.search(r"(\d+) fixture\(s\)", common["wasi-0.1"]["summary"])[1])
    for row in rows:
        row.update(wasi1=fixtures, wasi2=len(common["wasi-0.2"]["executions"]),
                   wasi3=len(common["wasi-0.3"]["executions"]), links=len(common["wit-link"]),
                   compatibility=len(common["compatibility"]), restored=len(images), services=len(requests))
    return {"hosts": rows, "snapshots": images, "after-restore": requests}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reports", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--targets", nargs="+", default=HOSTS)
    args = parser.parse_args()
    tables = matrix(args.reports, args.targets)
    args.output.mkdir(parents=True, exist_ok=True)
    for name, rows in tables.items():
        with (args.output / f"{name}.csv").open("w", newline="") as stream:
            out = csv.DictWriter(stream, fieldnames=rows[0], lineterminator="\n")
            out.writeheader()
            out.writerows(rows)
        print(name, len(rows))


if __name__ == "__main__":
    main()
