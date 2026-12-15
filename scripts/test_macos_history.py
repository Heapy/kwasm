"""Exercise the balanced comparison and the real performance gate with fixture timings."""

import contextlib
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import measure_macos_history as history


def profile(score):
    return [{
        "benchmark": "test." + suffix,
        "mode": "avgt", "compilationMode": "Release", "configurationName": "main",
        "warmupIterations": 3, "warmupTime": "1 sec", "params": {},
        "measurementIterations": 5, "measurementTime": "1 sec",
        "advanced": {"nativeFork": "perBenchmark", "nativeGCAfterIteration": "true"},
        "primaryMetric": {"score": score, "rawData": [[score] * 5], "scoreUnit": "ms/op"},
    } for suffix in history.WORKLOADS]


class MacHistoryTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.addCleanup(os.chdir, Path.cwd())
        os.chdir(tmp.name)
        history.HISTORY.mkdir(parents=True)
        (history.OUTPUT / "external-comparisons-macosArm64.json").write_text(json.dumps({
            "schemaVersion": 2, "kind": "kwasm-external-comparisons", "records": [],
        }))

    def compare(self, ratio):
        calls = []

        def run(args, cwd, check):
            self.assertTrue(check)
            self.assertEqual(":benchmarks:macosArm64Benchmark", args[-1])
            current = cwd == Path(".")
            calls.append("B" if current else "A")
            # Deliberately large linear drift across the sixteen rounds.
            data = profile((1 + 0.1 * len(calls)) * (ratio if current else 1))
            report = cwd / history.RAW / "same-timestamp/macosArm64.json"
            report.parent.mkdir(parents=True)
            report.write_text(json.dumps(data))

        with patch("measure_macos_history.subprocess.run", side_effect=run), contextlib.redirect_stdout(io.StringIO()):
            code = history.main()
        self.assertEqual("ABBABAABBAABABBA", "".join(calls))
        for index, key in enumerate(calls, 1):
            report = history.HISTORY / f"rounds/{index:02d}-{key}/same-timestamp/macosArm64.json"
            self.assertEqual(18, len(json.loads(report.read_text())))
        result = json.loads((history.OUTPUT / "gate-macosArm64.json").read_text())
        gate = next(g for g in result["gates"] if g["requirement"] == "TCK-9-self-history")
        self.assertTrue(gate["enforced"])
        self.assertEqual(10, gate["maxRegressionPercent"])
        self.assertEqual(18, len(gate["comparisons"]))
        for row in gate["comparisons"]:
            self.assertAlmostEqual(1.85, row["baselineMsPerOp"])
            self.assertAlmostEqual(1.85 * ratio, row["currentMsPerOp"])
            self.assertGreater(row["uncertaintyPercent"], 0)
        return code, gate["status"]

    def test_linear_drift_does_not_change_the_ratio(self):
        self.assertEqual((0, "pass"), self.compare(1))

    def test_eleven_percent_slowdown_still_fails_with_wide_error_bars(self):
        self.assertEqual((1, "fail"), self.compare(1.11))

    def test_sequence_balances_position_through_cubic_drift(self):
        for power in range(4):
            totals = [sum(i ** power for i, key in enumerate(history.ORDER, 1) if key == version)
                      for version in "AB"]
            self.assertEqual(totals[0], totals[1])

    def test_all_rounds_and_matching_workloads_are_required(self):
        runs = [{"a": 1.0}] * 15
        with self.assertRaises(ValueError):
            history.average(runs, "A")
        with self.assertRaises(ValueError):
            history.average(runs + [{"a": 1.0, "b": 2.0}], "B")

    def test_invalid_forks_and_profiles_are_rejected(self):
        for change in (
            lambda rows: rows.pop(),
            lambda rows: rows.append(rows[0]),
            lambda rows: rows[0].update(compilationMode="Debug"),
            lambda rows: rows[0]["advanced"].update(nativeFork="perIteration"),
            lambda rows: rows[0]["primaryMetric"].update(scoreUnit="ns/op"),
            lambda rows: rows[0]["primaryMetric"].update(rawData=[[1] * 4]),
            lambda rows: rows[0]["primaryMetric"].update(rawData=[[1, 1, 1, 1, -1]]),
            lambda rows: rows[0]["primaryMetric"].update(rawData=[[1, 1, 1, 1, float("nan")]]),
            lambda rows: rows[0]["primaryMetric"].update(score=1.1),
        ):
            with self.subTest(change=change):
                rows = profile(1)
                change(rows)
                path = Path("raw.json")
                path.write_text(json.dumps(rows))
                with self.assertRaises(ValueError):
                    history.scores(path)

    def test_stale_results_are_rejected_before_measurement(self):
        (Path("build/history-main") / history.RAW).mkdir(parents=True)
        with patch("measure_macos_history.subprocess.run") as run:
            with self.assertRaisesRegex(ValueError, "reuse"):
                history.main()
            run.assert_not_called()


if __name__ == "__main__":
    unittest.main()
