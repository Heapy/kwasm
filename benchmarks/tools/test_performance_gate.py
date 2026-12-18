import copy
import math
import os
import pathlib
import tempfile
import unittest

import performance_gate


def normalized(target="jvm", enabled_ratio=1.01):
    scores = {}
    for _, enabled, compiled_out in performance_gate.CHECKPOINT_PAIRS:
        scores[f"io.heapy.kwasm.benchmarks.{compiled_out}"] = 10.0
        scores[f"io.heapy.kwasm.benchmarks.{enabled}"] = 10.0 * enabled_ratio
    scores.update(
        {
            "io.heapy.kwasm.benchmarks.CallBoundaryBenchmark.guestToHostPlainRoundtrip": 0.1,
            "io.heapy.kwasm.benchmarks.CallBoundaryBenchmark.guestToHostSuspendRoundtrip": 0.2,
            "io.heapy.kwasm.benchmarks.StartupBenchmark.decodeValidateInstantiate5MiB": 100.0,
            "io.heapy.kwasm.benchmarks.Snapshot64MiBBenchmark.encode64MiB": 100.0,
            "io.heapy.kwasm.benchmarks.Snapshot64MiBBenchmark.restore64MiB": 125.0,
        },
    )
    return {
        "schemaVersion": 1,
        "kind": "kwasm-benchmark-baseline",
        "runtime": "kwasm",
        "target": target,
        "source": "test",
        "generatedAtUtc": "2026-07-18T00:00:00+00:00",
        "measurements": [
            {
                "name": name,
                "scoreMsPerOp": score,
                "scoreErrorMsPerOp": 0.0,
                "sourceUnit": "ms/op",
            }
            for name, score in sorted(scores.items())
        ],
    }


def paired_external_normalized(target="jvm", kwasm_score=2.0, chasm_score=1.0):
    report = normalized(target=target)
    for suffix in performance_gate.CANONICAL_EXTERNAL_WORKLOADS.values():
        matching = [
            measurement
            for measurement in report["measurements"]
            if measurement["name"].endswith(suffix)
        ]
        if matching:
            matching[0]["scoreMsPerOp"] = kwasm_score
        else:
            report["measurements"].append(
                {
                    "name": f"io.heapy.kwasm.benchmarks.{suffix}",
                    "scoreMsPerOp": kwasm_score,
                    "scoreErrorMsPerOp": 0.0,
                    "sourceUnit": "ms/op",
                },
            )
    for suffix in performance_gate.CHASM_EXTERNAL_WORKLOADS.values():
        report["measurements"].append(
            {
                "name": f"io.heapy.kwasm.benchmarks.{suffix}",
                "scoreMsPerOp": chasm_score,
                "scoreErrorMsPerOp": 0.0,
                "sourceUnit": "ms/op",
            },
        )
    return report


class PerformanceGateTest(unittest.TestCase):
    def test_latest_report_uses_write_time_after_reusing_a_configuration(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            reused = root / "2026-01-01T10.00" / "jvm.json"
            old = root / "2026-01-01T11.00" / "jvm.json"
            other = root / "2026-01-01T12.00" / "linuxX64.json"
            for file, modified in ((old, 100), (reused, 200), (other, 300)):
                file.parent.mkdir()
                file.write_text("[]", encoding="utf-8")
                os.utime(file, (modified, modified))
            self.assertEqual(reused, performance_gate._latest_target_report(root, "jvm"))
            self.assertEqual(other, performance_gate._latest_target_report(root, "linuxX64"))

    def test_latest_target_report_uses_timestamp_directory_order(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = pathlib.Path(temporary)
            older = root / "2026-07-18T01.00.00" / "jvm.json"
            newer = root / "2026-07-18T02.00.00" / "jvm.json"
            older.parent.mkdir()
            newer.parent.mkdir()
            older.write_text("[]", encoding="utf-8")
            newer.write_text("[]", encoding="utf-8")

            self.assertEqual(
                newer,
                performance_gate._latest_target_report(root, "jvm"),
            )

    def test_normalize_converts_average_time_units(self):
        report = performance_gate.normalize_report(
            [
                {
                    "benchmark": "sample.Benchmark.run",
                    "primaryMetric": {
                        "score": 2_000_000,
                        "scoreError": 100_000,
                        "scoreUnit": "ns/op",
                    },
                },
            ],
            "jvm",
            "test",
        )

        self.assertEqual(2.0, report["measurements"][0]["scoreMsPerOp"])
        self.assertAlmostEqual(0.1, report["measurements"][0]["scoreErrorMsPerOp"])

    def test_checkpoint_error_is_relative_to_each_ratio_and_the_geomean(self):
        for ratio, error, failed in ((1.03, 0.0394, False), (1.10, 0.096, True)):
            with self.subTest(ratio=ratio):
                current = normalized(enabled_ratio=ratio)
                for row in current["measurements"]:
                    if row["name"].endswith("CheckpointEnabled"):
                        row["scoreErrorMsPerOp"] = row["scoreMsPerOp"] * error
                result, rejected = performance_gate.verify_report(
                    current, None, None, 10.0, False,
                )
                gate = result["gates"][0]
                self.assertEqual(failed, rejected)
                # Four independent pairs with equal errors halve the relative error.
                self.assertAlmostEqual(error * 50.0, gate["geomeanRelativeUncertaintyPercent"])
                self.assertAlmostEqual(ratio * error * 50.0, gate["geomeanUncertaintyPercentagePoints"])
                self.assertFalse(gate["resolvable"])
                self.assertIn("confidence", gate["resolutionNote"])

        current = normalized(enabled_ratio=1.10)
        for row in current["measurements"]:
            if row["name"].endswith("CheckpointEnabled"):
                row["scoreErrorMsPerOp"] = row["scoreMsPerOp"] * 0.048
        report, failed = performance_gate.verify_report(current, None, None, 10.0, False)
        self.assertTrue(failed)
        gate = report["gates"][0]
        self.assertTrue(gate["resolvable"])
        for pair in gate["pairs"]:
            self.assertFalse(pair["resolvable"])
            self.assertAlmostEqual(5.28, pair["uncertaintyPercentagePoints"])

    def test_history_uncertainty_scales_with_the_measured_time_ratio(self):
        for ratio, error, resolvable in ((1.2, 0.085, False), (0.8, 0.32, True)):
            with self.subTest(ratio=ratio):
                current = normalized()
                baseline = copy.deepcopy(current)
                row = current["measurements"][0]
                row["scoreMsPerOp"] *= ratio
                row["scoreErrorMsPerOp"] = row["scoreMsPerOp"] * error
                report, failed = performance_gate.verify_report(current, baseline, None, 10.0, False)
                history = report["gates"][3]
                comparison = history["comparisons"][0]
                self.assertEqual(ratio > 1.1, failed)
                self.assertEqual(resolvable, comparison["resolvable"])
                self.assertAlmostEqual(error * 100.0, comparison["uncertaintyPercent"])
                self.assertAlmostEqual(ratio * error * 100.0, comparison["uncertaintyPercentagePoints"])
                expected = [row["name"]] if failed and not resolvable else []
                self.assertEqual(expected, history["unresolvableRegressions"])

    def test_missing_error_does_not_imply_a_precise_measurement(self):
        for error in (None, "NaN", -1.0, "Infinity"):
            with self.subTest(error=error):
                rows = normalized()["measurements"]
                metric = {"score": 10.0, "scoreUnit": "ms/op", "scoreError": error}
                raw = [{"benchmark": rows[0]["name"], "primaryMetric": metric}]
                measurement = performance_gate.normalize_report(raw, "jvm", "test")["measurements"][0]
                self.assertNotIn("scoreErrorMsPerOp", measurement)

        current = normalized()
        baseline = copy.deepcopy(current)
        row = next(item for item in current["measurements"] if item["name"].endswith("CheckpointEnabled"))
        del row["scoreErrorMsPerOp"]
        result, failed = performance_gate.verify_report(current, baseline, None, 10.0, False)
        self.assertFalse(failed)
        checkpoint = result["gates"][0]
        self.assertFalse(checkpoint["resolvable"])
        self.assertIsNone(checkpoint["geomeanRelativeUncertaintyPercent"])
        self.assertIsNone(checkpoint["geomeanUncertaintyPercentagePoints"])
        self.assertIn("unavailable", checkpoint["resolutionNote"])
        self.assertEqual(3, sum(pair["resolvable"] for pair in checkpoint["pairs"]))
        history = result["gates"][3]["comparisons"]
        self.assertEqual([row["name"]], [item["benchmark"] for item in history if not item["resolvable"]])

    def test_checkpoint_geomean_is_strictly_enforced(self):
        result, failed = performance_gate.verify_report(
            normalized(enabled_ratio=1.051),
            baseline=None,
            external_comparisons=None,
            max_regression_percent=10.0,
            enforce_snapshot_target=False,
        )

        self.assertTrue(failed)
        checkpoint = result["gates"][0]
        self.assertEqual("fail", checkpoint["status"])
        self.assertAlmostEqual(1.051, checkpoint["geomeanRatio"])

    def test_checkpoint_overhead_can_run_as_advisory(self):
        result, failed = performance_gate.verify_report(
            normalized(enabled_ratio=1.051),
            baseline=None,
            external_comparisons=None,
            max_regression_percent=10.0,
            enforce_snapshot_target=False,
            enforce_checkpoint_overhead=False,
        )

        checkpoint = result["gates"][0]
        self.assertFalse(failed)
        self.assertEqual("pass", checkpoint["status"])
        self.assertFalse(checkpoint["enforced"])
        self.assertFalse(checkpoint["limitMet"])
        self.assertAlmostEqual(1.051, checkpoint["geomeanRatio"])

    def test_snapshot_target_is_advisory_unless_requested(self):
        advisory, advisory_failed = performance_gate.verify_report(
            normalized(),
            baseline=None,
            external_comparisons=None,
            max_regression_percent=10.0,
            enforce_snapshot_target=False,
        )
        strict, strict_failed = performance_gate.verify_report(
            normalized(),
            baseline=None,
            external_comparisons=None,
            max_regression_percent=10.0,
            enforce_snapshot_target=True,
        )

        self.assertFalse(advisory_failed)
        self.assertEqual("pass", advisory["gates"][2]["status"])
        self.assertFalse(advisory["gates"][2]["encodeTargetMet"])
        self.assertTrue(strict_failed)
        self.assertEqual("fail", strict["gates"][2]["status"])

    def test_explicit_baseline_requires_a_comparable_complete_run(self):
        for error, change in (
            ("runtime", lambda b: b.update(runtime="chasm")),
            ("target", lambda b: b.update(target="linuxX64")),
            ("missing", lambda b: b["measurements"].pop()),
            ("missing", lambda b: b["measurements"][0].update(name="unrelated")),
        ):
            with self.subTest(error=error):
                baseline = normalized()
                change(baseline)
                with self.assertRaisesRegex(performance_gate.GateInputError, error):
                    performance_gate.verify_report(
                        normalized(),
                        baseline=baseline,
                        external_comparisons=None,
                        max_regression_percent=10.0,
                        enforce_snapshot_target=False,
                    )

    def test_exact_history_limit_survives_time_unit_conversion(self):
        def sample(score, unit):
            return performance_gate.normalize_report(
                [{"benchmark": "test", "primaryMetric": {"score": score, "scoreUnit": unit}}],
                "jvm", "test",
            )["measurements"][0]["scoreMsPerOp"]

        for unit, start, end in (("ns/op", 10, 11), ("us/op", 130, 143), ("µs/op", 130, 143)):
            with self.subTest(unit=unit):
                baseline = normalized()
                current = normalized()
                baseline["measurements"][0]["scoreMsPerOp"] = sample(start, unit)
                current["measurements"][0]["scoreMsPerOp"] = sample(end, unit)
                history = performance_gate._history_gate(current, baseline, 10.0)
                self.assertEqual("pass", history["status"])
                self.assertEqual(10.0, history["comparisons"][0]["regressionPercent"])

    def test_self_history_accepts_the_exact_limit_but_rejects_the_next_value(self):
        for start, end in ((100.0, 110.0), (1.0, 1.1), (0.1, 0.11)):
            for value, expected_failure in ((end, False), (math.nextafter(end, math.inf), True)):
                with self.subTest(start=start, value=value):
                    baseline = normalized()
                    current = normalized()
                    baseline["measurements"][0]["scoreMsPerOp"] = start
                    current["measurements"][0]["scoreMsPerOp"] = value
                    report, failed = performance_gate.verify_report(
                        current, baseline, None, 10.0, False,
                    )
                    comparison = report["gates"][3]["comparisons"][0]
                    self.assertEqual(expected_failure, failed)
                    if expected_failure:
                        self.assertGreater(comparison["regressionPercent"], 10.0)
                    else:
                        self.assertEqual(10.0, comparison["regressionPercent"])

    def test_self_history_compares_every_row_and_flags_a_removed_workload(self):
        current = normalized()
        result, failed = performance_gate.verify_report(
            current, baseline=copy.deepcopy(current), external_comparisons=None,
            max_regression_percent=10.0, enforce_snapshot_target=False,
        )
        history = result["gates"][3]
        self.assertFalse(failed)
        self.assertTrue(history["enforced"])
        self.assertEqual(len(current["measurements"]), len(history["comparisons"]))
        baseline = copy.deepcopy(current)
        baseline["measurements"].append(dict(current["measurements"][0], name="old-workload"))
        with self.assertRaisesRegex(performance_gate.GateInputError, "old-workload"):
            performance_gate.verify_report(
                current, baseline=baseline, external_comparisons=None,
                max_regression_percent=10.0, enforce_snapshot_target=False,
            )

    def test_self_history_rejects_regressions(self):
        current = normalized()
        baseline = copy.deepcopy(current)
        baseline["measurements"][0]["scoreMsPerOp"] /= 1.2

        result, failed = performance_gate.verify_report(
            current,
            baseline=baseline,
            external_comparisons=None,
            max_regression_percent=10.0,
            enforce_snapshot_target=False,
        )

        self.assertTrue(failed)
        self.assertEqual("fail", result["gates"][3]["status"])

    def test_pinned_chasm_ratio_is_enforced_when_present(self):
        current = normalized()
        current["measurements"].append(
            {
                "name": (
                    "io.heapy.kwasm.benchmarks."
                    "ExternalCoreMarkBenchmark.coreMarkWasm"
                ),
                "scoreMsPerOp": 10.0,
                "scoreErrorMsPerOp": 0.0,
                "sourceUnit": "ms/op",
            },
        )
        comparisons = {
            "schemaVersion": performance_gate.EXTERNAL_COMPARISON_SCHEMA_VERSION,
            "kind": "kwasm-external-comparisons",
            "records": [
                {
                    "runtime": "chasm",
                    "target": "jvm",
                    "workload": workload,
                    "scoreMsPerOp": 3.0,
                    "upstreamCommit": performance_gate.PINNED_EXTERNAL_COMMITS["chasm"],
                    "measurementCommand": "./gradlew benchmark",
                    "machine": "test machine",
                    "measuredAtUtc": "2026-07-18T00:00:00Z",
                    "coreMarkSha256": performance_gate.COREMARK_FIXTURE_SHA256,
                    "coreMarkIterations": performance_gate.COREMARK_FIXED_ITERATIONS,
                }
                for workload in ("fib35", "sha256", "json", "coremark")
            ],
        }

        result, failed = performance_gate.verify_report(
            current,
            baseline=None,
            external_comparisons=comparisons,
            max_regression_percent=10.0,
            enforce_snapshot_target=False,
        )

        self.assertTrue(failed)
        self.assertEqual("fail", result["gates"][4]["status"])

    def test_paired_report_rejects_an_unpinned_chasm_version(self):
        with self.assertRaisesRegex(performance_gate.GateInputError, "Chasm dependency"):
            performance_gate.extract_external_comparisons(
                paired_external_normalized(),
                measurement_command="./gradlew benchmark",
                machine="test machine",
                measured_at_utc="2026-12-12T00:00:00Z",
                coremark_sha256=performance_gate.COREMARK_FIXTURE_SHA256,
                coremark_iterations=performance_gate.COREMARK_FIXED_ITERATIONS,
                upstream_lock="../upstreams.lock.json",
                chasm_version="1.6.1",
            )

    def test_paired_external_report_is_extracted_with_both_scores(self):
        comparisons = performance_gate.extract_external_comparisons(
            paired_external_normalized(),
            measurement_command="./gradlew :benchmarks:jvmExternalComparisonBenchmark",
            machine="test machine",
            measured_at_utc="2026-07-18T00:00:00Z",
            coremark_sha256=performance_gate.COREMARK_FIXTURE_SHA256,
            coremark_iterations=performance_gate.COREMARK_FIXED_ITERATIONS,
            upstream_lock="../upstreams.lock.json",
            chasm_version=performance_gate.CHASM_VERSION,
        )

        self.assertEqual("measured", comparisons["measurementStatus"])
        self.assertEqual(4, len(comparisons["records"]))
        self.assertEqual(
            {"coremark", "fib35", "json", "sha256"},
            {record["workload"] for record in comparisons["records"]},
        )
        self.assertTrue(
            all(record["kwasmScoreMsPerOp"] > 0 for record in comparisons["records"]),
        )
        self.assertEqual(
            {performance_gate.CHASM_VERSION},
            {record["upstreamVersion"] for record in comparisons["records"]},
        )
        coremark = next(
            record
            for record in comparisons["records"]
            if record["workload"] == "coremark"
        )
        self.assertEqual(
            performance_gate.COREMARK_FIXED_ITERATIONS,
            coremark["coreMarkIterations"],
        )

    def test_paired_external_scores_cover_coremark_absent_from_main_profile(self):
        comparisons = performance_gate.extract_external_comparisons(
            paired_external_normalized(kwasm_score=2.0, chasm_score=1.0),
            measurement_command="./gradlew benchmark",
            machine="test machine",
            measured_at_utc="2026-07-18T00:00:00Z",
            coremark_sha256=performance_gate.COREMARK_FIXTURE_SHA256,
            coremark_iterations=performance_gate.COREMARK_FIXED_ITERATIONS,
            upstream_lock="../upstreams.lock.json",
            chasm_version=performance_gate.CHASM_VERSION,
        )

        result, failed = performance_gate.verify_report(
            normalized(),
            baseline=None,
            external_comparisons=comparisons,
            max_regression_percent=10.0,
            enforce_snapshot_target=False,
        )

        self.assertFalse(failed)
        gate = result["gates"][4]
        self.assertEqual("pass", gate["status"])
        self.assertEqual(
            {"coremark", "fib35", "json", "sha256"},
            set(gate["measuredChasmWorkloads"]),
        )

    def test_measured_comparisons_cannot_silently_disable_the_gate(self):
        for field, value, message in (
            ("target", "linuxX64", "missing Chasm workloads"),
            ("upstreamVersion", "1.6.1", "release version"),
            ("upstreamCommit", "0" * 40, "pinned upstream commit"),
        ):
            with self.subTest(field=field):
                comparisons = performance_gate.extract_external_comparisons(
                    paired_external_normalized(),
                    measurement_command="./gradlew benchmark",
                    machine="test machine",
                    measured_at_utc="2026-07-18T00:00:00Z",
                    coremark_sha256=performance_gate.COREMARK_FIXTURE_SHA256,
                    coremark_iterations=performance_gate.COREMARK_FIXED_ITERATIONS,
                    upstream_lock="../upstreams.lock.json",
                    chasm_version=performance_gate.CHASM_VERSION,
                )
                comparisons["records"][0][field] = value
                with self.assertRaisesRegex(performance_gate.GateInputError, message):
                    performance_gate.verify_report(
                        normalized(),
                        baseline=None,
                        external_comparisons=comparisons,
                        max_regression_percent=10.0,
                        enforce_snapshot_target=False,
                    )

    def test_external_extraction_rejects_unpinned_coremark(self):
        with self.assertRaisesRegex(
            performance_gate.GateInputError,
            "checksum",
        ):
            performance_gate.extract_external_comparisons(
                paired_external_normalized(),
                measurement_command="./gradlew benchmark",
                machine="test machine",
                measured_at_utc="2026-07-18T00:00:00Z",
                coremark_sha256="0" * 64,
                coremark_iterations=performance_gate.COREMARK_FIXED_ITERATIONS,
                upstream_lock="../upstreams.lock.json",
                chasm_version=performance_gate.CHASM_VERSION,
            )

    def test_external_extraction_rejects_adaptive_coremark_work(self):
        with self.assertRaisesRegex(
            performance_gate.GateInputError,
            "fixed iteration count",
        ):
            performance_gate.extract_external_comparisons(
                paired_external_normalized(),
                measurement_command="./gradlew benchmark",
                machine="test machine",
                measured_at_utc="2026-07-18T00:00:00Z",
                coremark_sha256=performance_gate.COREMARK_FIXTURE_SHA256,
                coremark_iterations=0,
                upstream_lock="../upstreams.lock.json",
                chasm_version=performance_gate.CHASM_VERSION,
            )

    def test_paired_external_gate_rejects_tampered_coremark_provenance(self):
        comparisons = performance_gate.extract_external_comparisons(
            paired_external_normalized(),
            measurement_command="./gradlew benchmark",
            machine="test machine",
            measured_at_utc="2026-07-18T00:00:00Z",
            coremark_sha256=performance_gate.COREMARK_FIXTURE_SHA256,
            coremark_iterations=performance_gate.COREMARK_FIXED_ITERATIONS,
            upstream_lock="../upstreams.lock.json",
            chasm_version=performance_gate.CHASM_VERSION,
        )
        coremark = next(
            record
            for record in comparisons["records"]
            if record["workload"] == "coremark"
        )
        coremark["coreMarkSha256"] = "0" * 64

        with self.assertRaisesRegex(
            performance_gate.GateInputError,
            "pinned CoreMark fixture",
        ):
            performance_gate.verify_report(
                normalized(),
                baseline=None,
                external_comparisons=comparisons,
                max_regression_percent=10.0,
                enforce_snapshot_target=False,
            )

    def test_paired_external_gate_rejects_tampered_coremark_iterations(self):
        comparisons = performance_gate.extract_external_comparisons(
            paired_external_normalized(),
            measurement_command="./gradlew benchmark",
            machine="test machine",
            measured_at_utc="2026-07-18T00:00:00Z",
            coremark_sha256=performance_gate.COREMARK_FIXTURE_SHA256,
            coremark_iterations=performance_gate.COREMARK_FIXED_ITERATIONS,
            upstream_lock="../upstreams.lock.json",
            chasm_version=performance_gate.CHASM_VERSION,
        )
        coremark = next(
            record
            for record in comparisons["records"]
            if record["workload"] == "coremark"
        )
        coremark["coreMarkIterations"] = 0

        with self.assertRaisesRegex(
            performance_gate.GateInputError,
            "fixed iteration count",
        ):
            performance_gate.verify_report(
                normalized(),
                baseline=None,
                external_comparisons=comparisons,
                max_regression_percent=10.0,
                enforce_snapshot_target=False,
            )

    def test_partial_chasm_rows_are_not_reported_as_proof(self):
        comparisons = {
            "schemaVersion": performance_gate.EXTERNAL_COMPARISON_SCHEMA_VERSION,
            "kind": "kwasm-external-comparisons",
            "records": [
                {
                    "runtime": "chasm",
                    "target": "jvm",
                    "workload": "fib35",
                    "scoreMsPerOp": 10.0,
                    "upstreamCommit": performance_gate.PINNED_EXTERNAL_COMMITS["chasm"],
                    "measurementCommand": "./gradlew benchmark",
                    "machine": "test machine",
                    "measuredAtUtc": "2026-07-18T00:00:00Z",
                },
            ],
        }

        result, failed = performance_gate.verify_report(
            normalized(),
            baseline=None,
            external_comparisons=comparisons,
            max_regression_percent=10.0,
            enforce_snapshot_target=False,
        )

        self.assertFalse(failed)
        self.assertEqual("partial", result["gates"][4]["status"])
        self.assertFalse(result["gates"][4]["enforced"])


if __name__ == "__main__":
    unittest.main()
