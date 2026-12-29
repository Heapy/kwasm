"""Check for real test cases in each test task from the CI target matrix."""

from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

PROJECT_DIRS = {
    "benchmarks": "benchmarks",
    "vector-study": "benchmarks/vector-study",
    "module-study": "benchmarks/module-study",
    "samples-wasi-cli": "samples/wasi-cli",
    "test-support-wat": "wasm-wat",
}


def native_test_output(lines):
    """Group stdout by passed test in a directly executed Kotlin/Native test binary."""
    tests = {}
    expected = active = passed = None
    for line in lines:
        if start := re.fullmatch(r"\[=+\] Running (\d+) tests? from .+", line):
            if expected is not None:
                raise ValueError("multiple Native test runs")
            expected = int(start[1])
        elif case := re.fullmatch(r"\[\s*RUN\s*\] (.+)", line):
            if active is not None or case[1] in tests or passed is not None:
                raise ValueError(f"duplicate or overlapping Native test {case[1]}")
            active = case[1]
            tests[active] = []
        elif done := re.fullmatch(r"\[\s*OK\s*\] (.+) \(\d+ ms\)", line):
            if done[1] != active:
                raise ValueError(f"unexpected Native test completion {done[1]}")
            active = None
        elif total := re.fullmatch(r"\[\s*PASSED\s*\] (\d+) tests?\.", line):
            if passed is not None or active is not None:
                raise ValueError("unexpected Native test summary")
            passed = int(total[1])
        elif re.match(r"\[\s*(FAILED|SKIPPED)\s*\]", line):
            raise ValueError(f"unsuccessful Native test: {line}")
        elif active is not None:
            tests[active].append(line)
    if active is not None or not tests or len(tests) != expected or len(tests) != passed:
        raise ValueError(f"incomplete Native test run: {len(tests)} observed, {passed} passed, {expected} expected")
    return tests


def verify(tasks, root=Path(".")):
    counts = {}
    for task in tasks:
        if not task.endswith((":test", "Test")):
            continue  # Build flags and compile-only tasks do not produce test reports.
        _, module, target = task.split(":")
        project = PROJECT_DIRS.get(module, f"wasm-{module}")
        directory = root / project / "build" / "test-results" / target
        passed = 0
        for report in directory.glob("TEST-*.xml"):
            for case in ET.parse(report).iter("testcase"):
                if case.find("error") is not None or case.find("failure") is not None:
                    raise SystemExit(f"{task} contains a failed test in {report}")
                if case.find("skipped") is None:
                    passed += 1
        if not passed:
            raise SystemExit(f"{task} produced no executed tests in {directory}")
        counts[task] = passed
    return counts


if __name__ == "__main__":
    for task, count in verify(sys.argv[1:]).items():
        print(f"Verified {task} with {count} passing tests")
