"""Require complete pinned corpus reports from every requested TCK target."""

import argparse
from pathlib import Path

from pinned_wasm import CORPORA, REQUIRED, TRUNCATIONS, core_opcodes, inventory, test_output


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


def verify(target, corpus):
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
    if target == "jvmTest":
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
    if not corpus.omit:
        observed = charged(target, "GeneratedSpecCorpus", "stepped")
        extra = charged(target, "RelaxedSimd", "supplemental")
        expected = core_opcodes()
        if observed != expected - TRUNCATIONS or observed | extra != expected:
            difference = (observed ^ (expected - TRUNCATIONS)) | ((observed | extra) ^ expected)
            raise SystemExit(f"{target}: unexpected opcode coverage {sorted(map(hex, difference))}")
        print(f"- `{target}` — reached {len(observed)} opcodes in wg-3.0 and {len(extra - observed)} more in "
              f"RelaxedSimdTest ({len(expected)} total)")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("targets", nargs="+", help="Gradle TCK tasks or linuxArm64")
    parser.add_argument("--corpus", choices=CORPORA, default=REQUIRED)
    args = parser.parse_args()
    corpus = CORPORA[args.corpus]
    verify_conversion(corpus)
    for task in args.targets:
        verify(task.removeprefix(":tck:"), corpus)
