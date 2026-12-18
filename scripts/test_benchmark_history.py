"""Exercise the balanced comparison and the real performance gate with fixture timings."""

import contextlib
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import measure_benchmark_history as history


def profile(score, target="macosArm64"):
    settings = {
        "mode": "avgt", "compilationMode": "Release", "configurationName": "main",
        "warmupIterations": 3, "warmupTime": "1 sec", "params": {},
        "measurementIterations": 5, "measurementTime": "1 sec",
        "advanced": {"nativeFork": "perBenchmark", "nativeGCAfterIteration": "true"},
    }
    if target == "jvm":
        settings = {
            "mode": "avgt", "threads": 1, "forks": 1, "jvmArgs": ["-Xbatch"],
            "warmupIterations": 3, "warmupTime": "1 s", "warmupBatchSize": 1,
            "measurementIterations": 5, "measurementTime": "1 s", "measurementBatchSize": 1,
        }
    return [{
        "benchmark": "test." + suffix, **settings,
        "primaryMetric": {"score": score, "rawData": [[score] * 5], "scoreUnit": "ms/op"},
    } for suffix in history.WORKLOADS]


class HistoryTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.addCleanup(os.chdir, Path.cwd())
        os.chdir(tmp.name)

    def compare(self, target, ratio):
        calls = []
        output = history.OUTPUT / "history" / target
        output.mkdir(parents=True)
        (history.OUTPUT / f"external-comparisons-{target}.json").write_text(json.dumps({
            "schemaVersion": 2, "kind": "kwasm-external-comparisons", "records": [],
        }))

        def run(args, cwd, check):
            self.assertTrue(check)
            init = str(Path(__file__).with_name("benchmark-history.init.gradle").resolve())
            workload = history.WORKLOADS[len(calls) // len(history.ORDER)]
            others = ",".join(name for name in history.WORKLOADS if name != workload)
            self.assertEqual([
                "./gradlew", "--stacktrace", "--no-build-cache", "--daemon", "--init-script", init,
                f"-Pkwasm.history.exclude={others}", f":benchmarks:{target}Benchmark",
            ], args)
            current = cwd == Path(".")
            calls.append("B" if current else "A")
            # Deliberately large linear drift during each workload's sixteen rounds.
            position = (len(calls) - 1) % len(history.ORDER) + 1
            data = profile((1 + 0.1 * position) * (ratio if current else 1), target)
            value = next(row for row in data if row["benchmark"] == "test." + workload)
            report = cwd / history.RAW / f"same-timestamp/{target}.json"
            report.parent.mkdir(parents=True)
            report.write_text(json.dumps([value]))

        with patch.object(history.subprocess, "run", side_effect=run), contextlib.redirect_stdout(io.StringIO()):
            code = history.main(target)
        self.assertEqual("ABBABAABBAABABBA" * 18, "".join(calls))
        for index, key in enumerate(history.ORDER, 1):
            folder = output / f"rounds/{index:02d}-{key}"
            self.assertEqual(18, len(list(folder.rglob(f"{target}.json"))))
        result = json.loads((history.OUTPUT / f"gate-{target}.json").read_text())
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
        for target in ("jvm", "linuxX64", "macosArm64"):
            with self.subTest(target=target):
                self.assertEqual((0, "pass"), self.compare(target, 1))

    def test_eleven_percent_slowdown_still_fails_with_wide_error_bars(self):
        for target in ("jvm", "linuxX64", "macosArm64"):
            with self.subTest(target=target):
                self.assertEqual((1, "fail"), self.compare(target, 1.11))

    def test_sequence_balances_position_through_cubic_drift(self):
        for power in range(4):
            totals = [sum(i ** power for i, key in enumerate(history.ORDER, 1) if key == version)
                      for version in "AB"]
            self.assertEqual(totals[0], totals[1])

    def test_all_rounds_and_matching_workloads_are_required(self):
        runs = [{"a": 1.0}] * 15
        with self.assertRaises(ValueError):
            history.average(runs, "A", "jvm")
        with self.assertRaises(ValueError):
            history.average(runs + [{"a": 1.0, "b": 2.0}], "B", "jvm")

    def test_rejects_jmh_profile_without_matching_settings(self):
        for key, value in (("forks", 5), ("jvmArgs", []), ("measurementTime", "5 ms"), ("warmupBatchSize", 2)):
            with self.subTest(key=key):
                rows = profile(1, "jvm")
                rows[0][key] = value
                path = Path("raw.json")
                path.write_text(json.dumps(rows))
                with self.assertRaises(ValueError):
                    history.scores(path, "jvm")

    def test_rejects_stale_profile_before_running(self):
        (history.OUTPUT / "history/jvm").mkdir(parents=True)
        (Path("build/history-main") / history.RAW).mkdir(parents=True)
        with patch.object(history.subprocess, "run") as run:
            with self.assertRaisesRegex(ValueError, "refusing to reuse"):
                history.main("jvm")
            run.assert_not_called()

    def test_invalid_forks_and_profiles_are_rejected(self):
        for change in (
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
                    history.scores(path, "macosArm64")

    def test_missing_or_unexpected_workloads_are_rejected(self):
        for rows in ([profile(1)[1]], profile(1)):
            with self.subTest(count=len(rows)):
                folder = Path("rounds") / str(len(rows))
                folder.mkdir(parents=True)

                def changed(args, cwd, check):
                    report = cwd / history.RAW / "macosArm64.json"
                    report.parent.mkdir(parents=True)
                    report.write_text(json.dumps(rows))

                with patch.object(history.subprocess, "run", side_effect=changed), contextlib.redirect_stdout(io.StringIO()):
                    with self.assertRaisesRegex(ValueError, "expected only"):
                        history.collect("macosArm64", history.WORKLOADS[0], Path("build/history-main"), folder / "test")

    def test_checkpoint_rounds_share_one_checkout_and_preserve_earlier_reports(self):
        for target, ratio in (("jvm", 1.06), ("macosArm64", 1.04)):
            with self.subTest(target=target):
                previous = history.RAW / "older" / f"{target}.json"
                previous.parent.mkdir(parents=True, exist_ok=True)
                previous.write_text("unrelated")
                calls = []

                def run(args, cwd, check):
                    self.assertTrue(check)
                    self.assertEqual(Path("."), cwd)
                    _, enabled, disabled = history.gate.CHECKPOINT_PAIRS[len(calls) // len(history.ORDER)]
                    exclusion = next(a for a in args if a.startswith("-Pkwasm.history.exclude="))
                    workload, = set(history.WORKLOADS) - set(exclusion.split("=")[1].split(","))
                    self.assertIn(workload, (enabled, disabled))
                    calls.append("B" if workload == enabled else "A")
                    position = (len(calls) - 1) % len(history.ORDER) + 1
                    value = (1 + 0.1 * position) * (ratio if workload == enabled else 1)
                    data = [row for row in profile(value, target) if row["benchmark"] == "test." + workload]
                    report = history.RAW / str(len(calls)) / f"{target}.json"
                    report.parent.mkdir(parents=True, exist_ok=True)
                    report.write_text(json.dumps(data))

                with patch.object(history.subprocess, "run", side_effect=run), contextlib.redirect_stdout(io.StringIO()):
                    code = history.checkpoints(target)
                self.assertEqual("ABBABAABBAABABBA" * 4, "".join(calls))
                self.assertEqual("unrelated", previous.read_text())
                folder, = (history.OUTPUT / "checkpoints" / target).iterdir()
                self.assertEqual(64, len(list((folder / "rounds").rglob(f"{target}.json"))))
                result = json.loads((folder / "gate.json").read_text())
                self.assertEqual(4, len(result["pairs"]))
                self.assertAlmostEqual(ratio, result["geomeanRatio"])
                self.assertGreater(result["geomeanUncertaintyPercentagePoints"], 0)
                self.assertEqual(ratio <= 1.05, result["limitMet"])
                self.assertEqual(int(ratio > 1.05), code)

    def test_checkpoint_round_rejects_stale_measurements(self):
        report = history.RAW / "older" / "jvm.json"
        report.parent.mkdir(parents=True)
        report.write_text(json.dumps(profile(1, "jvm")[:1]))
        with patch.object(history.subprocess, "run"), contextlib.redirect_stdout(io.StringIO()):
            with self.assertRaisesRegex(ValueError, "exactly one fresh"):
                history.checkpoints("jvm")

    def test_two_reports_for_one_round_are_rejected(self):
        target = "linuxX64"
        (history.OUTPUT / "history" / target).mkdir(parents=True)

        def duplicate(args, cwd, check):
            for folder in ("first", "second"):
                path = cwd / history.RAW / folder / f"{target}.json"
                path.parent.mkdir(parents=True)
                path.write_text(json.dumps(profile(1, target)))

        with patch.object(history.subprocess, "run", side_effect=duplicate) as run:
            with self.assertRaisesRegex(ValueError, "exactly one"), contextlib.redirect_stdout(io.StringIO()):
                history.main(target)
            run.assert_called_once()


if __name__ == "__main__":
    unittest.main()
