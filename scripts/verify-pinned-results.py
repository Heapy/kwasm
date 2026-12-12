"""Require complete pinned corpus reports from every requested TCK target."""

import argparse
from pathlib import Path
import xml.etree.ElementTree as ET


def test_output(target, test_class):
    if target == "linuxArm64":
        # This cross-compiled binary runs directly, without a Gradle test task.
        return Path("artifacts/linux-arm64.log").read_text()

    directory = Path("wasm-tck/build/test-results") / target
    reports = list(directory.glob(f"TEST-*{test_class}*Test.xml"))
    if len(reports) != 1:
        raise SystemExit(f"{target}: expected one {test_class} report, found {len(reports)}")
    return ET.parse(reports[0]).findtext("system-out") or ""


def verify_conversion():
    lines = Path("wasm-tck/build/generated/tck/_conversion-summary.txt").read_text().splitlines()
    for expected in (
        "source scripts: 97",
        "converted scripts: 97",
        "converted by WABT: 89",
        "converted by wasm-tools: 8",
        "converter-excluded scripts (not executed): 0",
    ):
        if lines.count(expected) != 1:
            raise SystemExit(f"unexpected pinned corpus conversion. Expected {expected}")


def verify(target):
    native = "" if target == "jvmTest" else "Native "
    expected = {
        "GeneratedSpecCorpus": (
            f"kwasm generated {native}TCK: 97 manifest(s), 21228 command(s), "
            "21228 passed, 0 failed, 0 excluded, 0 manifest error(s)"
        ),
        "ConfiguredWasiTestsuite": (
            "kwasm official WASI Preview 1: 72 fixture(s), 72 passed, 0 failed, 0 excluded"
        ),
    }
    checks = list(expected.items())
    if target == "jvmTest":
        checks.append(("GeneratedSpecCorpus", "kwasm WAT composer: 1036 module(s), 21228 commands passed"))
    for test_class, summary in checks:
        lines = test_output(target, test_class).splitlines()
        if lines.count(summary) != 1:
            raise SystemExit(f"{target}: missing or incomplete execution of {test_class}. Expected {summary}")
        print(f"- `{target}` — {summary}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("targets", nargs="+", help="Gradle TCK tasks or linuxArm64")
    args = parser.parse_args()
    verify_conversion()
    for task in args.targets:
        verify(task.removeprefix(":tck:"))
