"""Trace pinned WASI command and HTTP imports separately from WIT and direct binding tests."""

import argparse
import csv
import json
from pathlib import Path
import re
import xml.etree.ElementTree as ET

from pinned_wasm import test_output
from verify_target_tests import native_test_output


FIXTURES = Path(__file__).resolve().parents[1] / "wasm-tck/components"
VERSIONS = {2: "0.2.12", 3: "0.3.3"}
# Require the operation under test, even when a command can return the expected exit code without it.
REQUIRED_IMPORTS = {
    "file-pread-pwrite-p2.wasm": {"wasi:filesystem/types@0.2.12#[method]descriptor." + name
                                 for name in ("write", "read")},
    "fd-readdir-p2.wasm": {"wasi:filesystem/types@0.2.12#[method]directory-entry-stream.read-directory-entry"},
    "path-link-p2.wasm": {"wasi:filesystem/types@0.2.12#[method]descriptor.link-at"},
    "system-p2.wasm": {"wasi:cli/exit@0.2.12#exit-with-code",
                       "wasi:clocks/monotonic-clock@0.2.12#subscribe-instant", "wasi:io/poll@0.2.12#poll"},
    "files-p2.wasm": {"wasi:cli/exit@0.2.12#exit", "wasi:filesystem/types@0.2.12#[method]descriptor.rename-at",
                      "wasi:io/streams@0.2.12#[method]output-stream.blocking-splice"},
    "errors-p2.wasm": {"wasi:io/error@0.2.12#[method]error.to-debug-string",
                       "wasi:filesystem/types@0.2.12#filesystem-error-code", "wasi:http/types@0.2.12#http-error-code"},
    "client-p2.wasm": {"wasi:http/outgoing-handler@0.2.12#handle",
                       "wasi:http/types@0.2.12#[method]future-incoming-response.get",
                       "wasi:http/types@0.2.12#[method]future-trailers.get"},
    "kotlin-proxy.wasm": {"wasi:http/types@0.2.12#[static]response-outparam.set"},
    "consume-p3.wasm": {"wasi:cli/exit@0.3.3#exit-with-code",
                        "wasi:filesystem/types@0.3.3#[method]descriptor.symlink-at",
                        "wasi:filesystem/types@0.3.3#[method]descriptor.readlink-at",
                        "wasi:filesystem/types@0.3.3#[method]descriptor.unlink-file-at",
                        "wasi:http/types@0.3.3#[static]response.new",
                        "wasi:http/types@0.3.3#[static]response.consume-body"},
    "middleware.wasm": {"wasi:http/handler@0.3.3#handle", "wasi:http/client@0.3.3#send"},
}


def canonical(value):
    return re.sub(r"@0\.([23])\.\d+", lambda m: "@" + VERSIONS[int(m[1])], value)


def contracts(name):
    lines = (FIXTURES / f"{name}.wit.txt").read_text().splitlines()
    return {canonical(line.split()[1]) for line in lines if line.startswith("func ")}


def inventory():
    return {case["name"]: case for m in VERSIONS for case in json.loads((FIXTURES / f"p{m}.json").read_text())}


def guest_calls(lines, guests, stable, linked):
    """Count members reached, irrespective of how often the scheduler called them."""
    prefix = "kwasm WIT calls "
    calls = {}
    for line in lines:
        if not line.startswith(prefix):
            continue
        name, *invoked = line[len(prefix):].split()
        if name in calls or name not in guests or len(invoked) != len(set(invoked)):
            raise ValueError(f"duplicate or unknown guest/member in {line}")
        guest = guests[name]
        imports = {canonical(k) for k in guest["imports"]}
        for member in invoked:
            if member not in stable or member not in linked or member.split("#")[0] not in imports:
                raise ValueError(f"guest {name} has no such binding {member}")
        required = REQUIRED_IMPORTS.get(name, set())
        if name == "sockets-p2.wasm":
            required = {m for m in stable if m.startswith("wasi:sockets/") and "@" + VERSIONS[2] + "#" in m}
            required.add("wasi:io/poll@0.2.12#[method]pollable.block")
            required.update("wasi:io/streams@0.2.12#[method]" + op
                            for op in ("input-stream.blocking-read", "output-stream.blocking-write-and-flush"))
        if name == "sockets-p3.wasm":
            required = {"wasi:sockets/ip-name-lookup@0.3.3#resolve-addresses"}
            required.update("wasi:sockets/types@0.3.3#[method]" + op for op in (
                "udp-socket.send", "udp-socket.receive", "udp-socket.get-address-family",
                "tcp-socket.get-is-listening", "tcp-socket.get-remote-address",
            ))
        if not required.issubset(invoked):
            raise ValueError(f"missing guest calls for {name}: {sorted(required - set(invoked))}")
        entry = canonical(guest["entry"]) + ("#run" if guest["entry"].startswith("wasi:cli/") else "#handle")
        if entry not in (stable & linked):
            raise ValueError(f"unknown entry point {entry}")
        calls[name] = dict(entry=entry, imports=sorted(invoked))
    if guests.keys() != calls.keys():
        raise ValueError(f"missing invocation evidence: {sorted(guests.keys() - calls.keys())}")
    # Some 0.3 commands use 0.2 streams. Keep those observations in the
    # inventory, but require coverage when each preview is enabled alone.
    reached = {call["entry"] for call in calls.values()}
    for call in calls.values():
        version = call["entry"].split("@")[1].split("#")[0]
        reached.update(member for member in call["imports"] if f"@{version}#" in member)
    if stable - reached:
        raise ValueError(f"missing WASI guest calls {sorted(stable - reached)}")
    return calls


def binding_output(target):
    if target in ("linuxArm64", "linuxX64"):
        arch = "arm64" if target == "linuxArm64" else "x64"
        log = Path(f"artifacts/linux-{arch}-wasi-components.log")
        for test, lines in native_test_output(log.read_text().splitlines()).items():
            yield test.rsplit(".", 2)[-2], lines
        return
    reports = Path("wasm-wasi-components/build/test-results") / target
    for report in sorted(reports.glob("TEST-*.xml")):
        suite = ET.parse(report).getroot()
        if any(int(suite.get(k, 0)) for k in ("failures", "errors", "skipped")):
            raise ValueError(f"not all tests passed in {report}")
        yield suite.get("name").split(".")[-1].split("[")[0], (suite.findtext("system-out") or "").splitlines()


def binding_tests(target, stable):
    prefix = "kwasm WIT host "
    result = {}
    for suite, lines in binding_output(target):
        for line in lines:
            if line.startswith(prefix):
                member = line[len(prefix):].strip()
                if member not in stable:
                    raise ValueError(f"unregistered host call {member}")
                result.setdefault(member, set()).add(suite)
    if not result:
        raise ValueError(f"missing direct host evidence on {target}")
    return result


def report(target, output):
    stable = contracts("stable")
    linked = contracts("guests")
    if len(stable) != 304 or not linked <= stable:
        raise ValueError("unexpected WIT inventory")
    lines = test_output(target, "ConfiguredWasiTestsuite").splitlines()
    manifests = inventory()
    for name, row in manifests.items():
        minor = row["entry"].split("@")[1].rsplit(".", 1)[0]
        if lines.count(f"kwasm WASI {minor} PASS {name} {row['entry']}") != 1:
            raise ValueError(f"execution missing for {name}")
    guest = guest_calls(lines, manifests, stable, linked)
    direct = binding_tests(target, stable)
    importers = {}
    entries = {}
    for case, calls in guest.items():
        entries.setdefault(calls["entry"], set()).add(case)
        for member in calls["imports"]:
            importers.setdefault(member, set()).add(case)
    reached = importers.keys() | entries.keys()
    with output.open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow(["member", "guestSignature", "guestImportsCalled", "guestExportsCalled", "directTests"])
        for member in sorted(stable):
            writer.writerow([member, int(member in linked),
                             *[" ".join(sorted(source.get(member, ()))) for source in (importers, entries, direct)]])
    for version in VERSIONS.values():
        members = {member for member in stable if "@" + version + "#" in member}
        print(target, version, "stable", len(members), "guest signatures", len(members & linked),
              "guest calls", len(members & reached), "direct calls", len(members & direct.keys()),
              "union", len(members & (reached | direct.keys())))
    return reached


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", help="Gradle test report name, or linuxArm64 / linuxX64 for standalone binaries")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    report(args.target, args.output)
