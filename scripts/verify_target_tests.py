"""Check for real test cases in each Android host or Native test task from the CI target matrix."""

from pathlib import Path
import sys
import xml.etree.ElementTree as ET


def verify(tasks, root=Path(".")):
    counts = {}
    for task in tasks:
        if not task.endswith("Test"):
            continue  # Build flags and compile-only tasks do not produce test reports.
        _, module, target = task.split(":")
        directory = root / f"wasm-{module}" / "build" / "test-results" / target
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
