"""Require complete pinned corpus reports from every requested TCK target."""

import argparse
import json
import re
from pathlib import Path

from wasi_coverage import contracts, guest_calls, inventory as component_inventory
from pinned_wasm import CORPORA, REQUIRED, TRUNCATIONS, core_opcodes, inventory, save_evidence, test_output


def verify_conversion(corpus):
    root = Path("wasm-tck/build/generated/tck")
    size = len(inventory(root, "json", corpus))
    lines = (root / "_conversion-summary.txt").read_text().splitlines()
    for expected in (
        f"source scripts: {size}",
        f"converted scripts: {size}",
        f"converted by WABT: {size - 30}",
        "converted by wasm-tools: 30",
        "Zero data count scripts: 2",
        "converter-excluded scripts (not executed): 0",
    ):
        key = expected.partition(":")[0] + ":"
        if [line for line in lines if line.startswith(key)] != [expected]:
            raise SystemExit(f"unexpected pinned corpus conversion. Expected {expected}")


def charged(target, test, source):
    prefix = f"kwasm {source} opcodes: "
    lines = [line[len(prefix):] for line in test_output(target, test).splitlines() if line.startswith(prefix)]
    if len(lines) != 1:
        raise SystemExit(f"{target}: missing or duplicate {source} opcode evidence")
    return {int(code, 16) for code in lines[0].split()}


def verify_components(target, reports):
    fixtures = Path(__file__).resolve().parents[1] / "wasm-tck/components"
    lines = test_output(target, "ConfiguredWasiTestsuite").splitlines()
    for minor, size, upstream in ((2, 11, 0), (3, 50, 44)):
        cases = json.loads((fixtures / f"p{minor}.json").read_text())
        if len({case["name"] for case in cases}) != size or sum("sha256" in c for c in cases) != upstream:
            raise SystemExit(f"unexpected 0.{minor} component inventory")
        prefix = f"kwasm WASI 0.{minor} "
        required = [f'{prefix}PASS {case["name"]} {case["entry"]}' for case in cases]
        summary = f"{prefix}corpus: {size}/{size} passed, {upstream} upstream, 0 skipped"
        actual = [line for line in lines if line.startswith(prefix)]
        if sorted(actual) != sorted(required + [summary]):
            raise SystemExit(f"{target}: missing, duplicate or wrong WASI 0.{minor} execution. Expected {summary}")
        save_evidence(reports, target, f"wasi-0.{minor}", {"summary": summary, "executions": required})
        print(f"- `{target}` — {summary}")
    calls = guest_calls(lines, component_inventory(), contracts("stable"), contracts("guests"))
    save_evidence(reports, target, "wit-calls", calls)
    stable = (fixtures / "stable.wit.txt").read_text().splitlines()
    worlds = [line.split()[1] for line in stable if line.startswith("world ")]
    prefix = "kwasm WIT link "
    links = [f"{prefix}{world} {abi}" for world in worlds for abi in ("sync", "callback")]
    if len(set(worlds)) != 17 or sorted(line for line in lines if line.startswith(prefix)) != sorted(links):
        raise SystemExit(f"{target}: missing or duplicate stable WASI world linkage")
    save_evidence(reports, target, "wit-link", links)
    print(f"- `{target}` — 17 stable WASI 0.2.12 and 0.3.3 worlds linked with sync and callback adapters")
    prefix = "kwasm WASI compatibility "
    required = [f"{prefix}preview3={enabled} reverse={reverse} passed"
                for enabled in ("false", "true") for reverse in ("false", "true")]
    if sorted(line for line in lines if line.startswith(prefix)) != required:
        raise SystemExit(f"{target}: incomplete WASI compatibility matrix")
    save_evidence(reports, target, "compatibility", required)
    print(f"- `{target}` — WASI compatibility 4/4 (both profiles and execution orders)")


def verify(target, corpus, reports, kotlin_aot=False, managed_register=False):
    size = len(corpus.scripts)
    commands = sum(corpus.scripts.values())
    native = "" if target == "jvmTest" else "Native "
    expected = {
        "GeneratedSpecCorpus": (
            f"kwasm generated {native}TCK: {size} manifest(s), {commands} command(s), "
            f"{commands} passed, 0 failed, 0 excluded, 0 manifest error(s)"
        ),
        "ConfiguredWasiTestsuite": (
            "kwasm official WASI Preview 1: 72 fixture(s), 72 passed, 0 failed, 0 excluded"
        ),
    }
    checks = list(expected.items())
    for mode in ("stepped", "deterministic"):
        checks.append(("GeneratedSpecCorpus", expected["GeneratedSpecCorpus"].replace("generated", mode)))
    backends = [("GeneratedSpecCorpus", "JVM bytecode")] if target == "jvmTest" else []
    if kotlin_aot:
        backends.append(("KotlinAotCorpus", "Kotlin AOT"))
    if managed_register:
        backends.append(("ManagedRegisterCorpus", "Managed register"))
    counts = {}
    for test, name in backends:
        checks.append((test, expected["GeneratedSpecCorpus"].replace("generated", name)))
        prefix = f"kwasm {name} installed "
        installed = [line for line in test_output(target, test).splitlines() if line.startswith(prefix)]
        result = re.fullmatch(prefix + r"([1-9]\d*) functions with ([1-9]\d*) entries",
                              installed[0]) if len(installed) == 1 else None
        if not result:
            raise SystemExit(f"{target}: expected execution of generated {name} functions")
        counts[name] = dict(functions=int(result[1]), entries=int(result[2]))
        checks.append((test, installed[0]))
        if name != "JVM bytecode":
            prefix = f"kwasm {name} managed "
            evidence = [line for line in test_output(target, test).splitlines() if line.startswith(prefix)]
            if len(evidence) != 1 or not re.fullmatch(prefix + r"[1-9][0-9]* entries", evidence[0]):
                raise SystemExit(f"{target}: missing {name} reference entries")
            counts[name]["managed"] = int(evidence[0].split()[-2])
            if counts[name]["managed"] > counts[name]["entries"]:
                raise SystemExit(f"{target}: inconsistent {name} reference count")
            checks.append((test, evidence[0]))
    if target == "jvmTest":
        test = "LoopAdmissionCorpus"
        checks.append((test, expected["GeneratedSpecCorpus"].replace("generated", "JVM JIT")))
        summary = [line for line in test_output(target, test).splitlines() if line.startswith("kwasm JVM JIT armed ")]
        result = re.fullmatch(
            r"kwasm JVM JIT armed ([1-9]\d*) loops, loaded ([1-9]\d*) classes, "
            r"([1-9]\d*) entries, ([1-9]\d*) refusals checked", summary[0],
        ) if len(summary) == 1 else None
        if not result:
            raise SystemExit(f"{target}: missing JVM JIT execution or admission checks")
        counts["JVM JIT"] = dict(armed=int(result[1]), loaded=int(result[2]),
                                 entries=int(result[3]), refusals=int(result[4]))
        checks.append((test, summary[0]))
        checks.append(("GeneratedSpecCorpus", f"kwasm WAT composer: {corpus.composed} module(s), {commands} commands passed"))
        if "simd" not in corpus.omit:
            checks.append(("GeneratedSpecCorpus", "kwasm SIMD malformed text: 509 command(s)"))
            checks.append(("SimdDifferential", "kwasm Wasmtime SIMD: 236 opcodes, 10450 cases passed"))
        if "relaxed-simd" not in corpus.omit:
            checks.append(("GeneratedSpecCorpus", "kwasm alternatives: 32 either command(s)"))
    for test_class, summary in checks:
        lines = test_output(target, test_class).splitlines()
        if lines.count(summary) != 1:
            raise SystemExit(f"{target}: missing or incomplete execution of {test_class}. Expected {summary}")
        print(f"- `{target}` — {summary}")
    core = dict(manifests=size, commands=commands, compiled=counts,
                checks=[summary for test, summary in checks if test != "ConfiguredWasiTestsuite"])
    if not corpus.omit:
        observed = charged(target, "GeneratedSpecCorpus", "stepped")
        extra = charged(target, "RelaxedSimd", "supplemental")
        expected = core_opcodes()
        if observed != expected - TRUNCATIONS or observed | extra != expected:
            difference = (observed ^ (expected - TRUNCATIONS)) | ((observed | extra) ^ expected)
            raise SystemExit(f"{target}: unexpected opcode coverage {sorted(map(hex, difference))}")
        core["opcodes"] = len(expected)
        print(f"- `{target}` — reached {len(observed)} opcodes in wg-3.0 and {len(extra - observed)} more in "
              f"RelaxedSimdTest ({len(expected)} total)")
    save_evidence(reports, target, "core", core)
    save_evidence(reports, target, "wasi-0.1", {"summary": dict(checks)["ConfiguredWasiTestsuite"]})
    verify_components(target, reports)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("targets", nargs="+", help="Gradle TCK tasks or linuxArm64")
    parser.add_argument("--corpus", choices=CORPORA, default=REQUIRED)
    parser.add_argument("--kotlin-aot", action="store_true", help="require the generated Kotlin replay on each target")
    parser.add_argument("--managed-register", action="store_true", help="require the reference register replay")
    parser.add_argument("--reports", type=Path, help="write separate per-target JSON evidence")
    args = parser.parse_args()
    corpus = CORPORA[args.corpus]
    verify_conversion(corpus)
    for task in args.targets:
        verify(task.removeprefix(":tck:"), corpus, args.reports, args.kotlin_aot, args.managed_register)
