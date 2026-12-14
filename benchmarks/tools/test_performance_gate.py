import copy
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
