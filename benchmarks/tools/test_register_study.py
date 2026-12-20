import collections
import contextlib
import io
import itertools
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import register_study as study


class RegisterStudyTest(unittest.TestCase):
    def test_orders_balance_position_and_first_order_carryover(self):
        for column in zip(*study.ORDERS):
            self.assertCountEqual(study.VARIANTS, column)
        neighbors = [p for row in study.ORDERS for p in zip(row, row[1:])]
        self.assertCountEqual(itertools.permutations(study.VARIANTS, 2), neighbors)

    def test_each_iteration_contributes_one_mean(self):
        text = ("STUDY name=mixed hash=00123 result=7 decodeNs=3 linkNs=4 coldNs=11 snapshotHex=\n"
                "SAMPLE count=10 elapsedNs=200\nSAMPLE count=1 elapsedNs=40\n")
        self.assertEqual(study.parse(text, "mixed", 2)["warmNs"], 30)
        self.assertEqual(study.parse(text, "mixed", 2)["hash"], "00123")
        self.assertEqual(study.parse(text, "mixed", 2)["setupNs"], 18)
        for invalid in [text.replace("count=1 ", "count=0 "), text.replace("name=mixed", "name=wrong"),
                        text.split("SAMPLE", 1)[0], text + text]:
            with self.assertRaises(ValueError):
                study.parse(invalid, "mixed", 2)

    def test_result_heap_snapshot_and_selected_variant_must_match(self):
        ref = dict(name="mixed", bytes=11, hash="abc", result=1, live=8, allocated=16, snapshot=0, snapshotHex="")
        timed = dict(ref, acc=1, fused=2)
        study.verify(ref, timed, "D")
        for field in ref:
            with self.assertRaises(ValueError):
                study.verify(ref, {**timed, field: -1}, "D")
        for mode in "ABC":
            with self.assertRaises(ValueError):
                study.verify(ref, timed, mode)
        study.verify(ref, dict(timed, acc=0), "D")
        for case in ("coremark", "fuel"):
            with self.assertRaises(ValueError):
                study.verify(dict(ref, name=case), dict(timed, name=case, acc=0), "D")
        for case in ("suspend", "state"):
            suspended = dict(timed, name=case, snapshot=2, snapshotHex="0012")
            study.verify(suspended, suspended, "D")
            if case == "state":
                study.verify(suspended, dict(suspended, acc=0), "D")
            for mode in "BCD":
                with self.assertRaisesRegex(ValueError, "did not use"):
                    study.verify(suspended, dict(suspended, fused=0, acc=0), mode)
            for change in (dict(snapshotHex="0013"), dict(snapshotHex="001200"), dict(snapshot=0, snapshotHex="")):
                with self.assertRaises(ValueError):
                    study.verify(suspended, {**suspended, **change}, "D")

    def test_fixed_work_rejects_a_different_invocation_count_in_any_interval(self):
        text = ("STUDY name=mixed decodeNs=3 linkNs=4 coldNs=11\n"
                "SAMPLE count=40 elapsedNs=400\nSAMPLE count=40 elapsedNs=800\n")
        self.assertEqual(study.parse(text, "mixed", 2, operations=40)["warmNs"], 15)
        with self.assertRaisesRegex(ValueError, "exactly 40"):
            study.parse(text.replace("count=40", "count=39", 1), "mixed", 2, operations=40)

    def test_calibration_freezes_host_and_guest_specific_counts_from_C(self):
        medians = {"jvm/layout": 1_000, "native/layout": 3_000, "jvm/fuel": 2e9, "native/fuel": 1e9}
        summary = {k: {"medians": {"C": {"warmNs": t}, "A": {"warmNs": 1}}} for k, t in medians.items()}
        counts = study.calibrated_operations(summary, ["layout", "fuel"])
        self.assertEqual(counts, {"jvm/layout": 1_000_000, "native/layout": 333_334, "jvm/fuel": 1, "native/fuel": 1})
        settings = {"profile": [3, 5, counts]}
        self.assertEqual(study.profile_for(settings, "native", "layout"), (3, 5, 333_334))
        with self.assertRaisesRegex(ValueError, "missing calibration"):
            study.calibrated_operations(summary, ["mixed"])
        for invalid in [0, -1, float("inf"), float("nan"), 0.1]:
            summary["jvm/layout"]["medians"]["C"]["warmNs"] = invalid
            with self.assertRaisesRegex(ValueError, "jvm/layout"):
                study.calibrated_operations(summary, ["layout"])

    def test_paired_contrasts_cancel_common_drift_and_measure_the_interaction(self):
        rows = []
        for i, order in enumerate(study.ORDERS):
            for mode in order:
                # Independent 2x and 3x effects, and one additional 4x effect only in D.
                value = (10 + i) * dict(A=1, B=2, C=3, D=24)[mode]
                row = collections.defaultdict(int, host="jvm", name="compile", mode=mode,
                                              round=i, **dict.fromkeys(study.METRICS, value))
                rows.append(row)
        summary = study.summarize(rows)["jvm/compile"]
        report = io.StringIO()
        with contextlib.redirect_stdout(report):
            study.report({"jvm/compile": summary}, "warmNs")
        self.assertIn("A (ms)", report.getvalue())
        self.assertIn("+200.0 [+200.0, +200.0]", report.getvalue())
        for contrast, ratio in {"B/A": 2, "C/A": 3, "D/A": 24, "D/C": 8, "D/B": 12, "accumulator": 4,
                                "fused": 6, "interaction": 4}.items():
            for value in summary["percent"]["warmNs"][contrast]:
                self.assertAlmostEqual(value, (ratio - 1) * 100)
        for broken in (rows[:-1], rows + rows[:1], rows[4:], rows[:-4]):
            with self.assertRaises(ValueError):
                study.summarize(broken)
        for field in ("code", "sites", "fused", "plans", "ir"):
            rows[2][field] = 1
            with self.assertRaises(ValueError):
                study.summarize(rows)
            rows[2][field] = 0

    def test_reporting_rejects_a_balanced_prefix_wrong_order_or_changed_guest(self):
        settings = {"cases": ["compile"], "orders": study.ORDERS * 2}
        runs = [
            collections.defaultdict(int, host=host, name="compile", mode=mode, round=i,
                                    **dict.fromkeys(study.METRICS, 1))
            for i, order in enumerate(settings["orders"])
            for host in study.HOSTS[::1 if i % 2 == 0 else -1] for mode in order
        ]
        self.assertEqual(study.summarize(runs, settings)["jvm/compile"]["rounds"], 8)
        with self.assertRaisesRegex(ValueError, "balanced"):
            wrong = dict(settings, orders=["ABCD"] * 8)
            reordered = [r for i in range(0, len(runs), 4) for r in sorted(runs[i:i+4], key=lambda row: row["mode"])]
            study.summarize(reordered, wrong)
        for broken in (runs[:len(runs) // 2], [r for r in runs if r["host"] == "jvm"],
                       [runs[1], runs[0], *runs[2:]]):
            with self.assertRaisesRegex(ValueError, "scheduled"):
                study.summarize(broken, settings)
        for field in ("hash", "result", "snapshot", "snapshotHex"):
            runs[0][field] = 1
            with self.assertRaisesRegex(ValueError, "differs between runs"):
                study.summarize(runs, settings)
            runs[0][field] = 0

    def test_selection_is_checked_across_hosts_and_printed_once(self):
        runs = [
            collections.defaultdict(int, host=host, name="compile", mode=mode, round=i,
                                    fused=int(mode in "CD"), acc=int(mode in "BD"),
                                    **dict.fromkeys(study.METRICS, 1))
            for host in study.HOSTS for i, order in enumerate(study.ORDERS) for mode in order
        ]
        summary = study.summarize(runs)
        table = io.StringIO()
        with contextlib.redirect_stdout(table):
            study.report(summary, "warmNs", view="selection")
            study.report(summary, "warmNs", view="effects")
        self.assertEqual(1, table.getvalue().count("| compile |"))
        self.assertEqual(2, table.getvalue().count("/compile |"))
        self.assertIn("0/0/0/0 | 1/1 | 1 |", table.getvalue())
        for row in runs:
            if row["host"] == "native":
                row["scratch"] += 4
        with self.assertRaisesRegex(ValueError, "between hosts"):
            study.summarize(runs)

    def test_shared_dispatch_selects_per_process_and_preserves_parent_environment(self):
        with tempfile.TemporaryDirectory() as work, mock.patch.dict(os.environ, KWASM_REGISTER_SELECTION="invalid"):
            root = Path(work)
            shared = root / "shared"
            shared.mkdir()
            executable = shared / "native"
            executable.write_text(
                '#!/bin/sh\n'
                'echo "STUDY name=compile hash=$KWASM_REGISTER_SELECTION decodeNs=3 linkNs=4 coldNs=11"\n'
            )
            executable.chmod(0o700)
            for mode in study.VARIANTS:
                with mock.patch.object(os, "getloadavg", return_value=(2.5, 3.0, 3.5)):
                    row = study.run(root, "", "native", "compile", mode, (0, 0, 1), root / f"{mode}.log")
                self.assertEqual(row["hash"], mode)
                self.assertEqual(row["load1"], 2.5)
                self.assertGreaterEqual(row["processCpuNs"], 0)
            with mock.patch.object(os, "getloadavg", side_effect=OSError):
                row = study.run(root, "", "native", "compile", "A", (0, 0, 1), root / "no-load.log")
            self.assertIsNone(row["load1"])
            self.assertEqual(os.environ["KWASM_REGISTER_SELECTION"], "invalid")

    def test_selection_match_allows_timing_and_round_count_changes_only(self):
        row = dict(host="jvm", name="compile", mode="C", hash="0123", result=1, snapshot=0, snapshotHex="",
                   live=0, allocated=0, bytes=42, **dict.fromkeys(study.COUNTERS, 0))
        other = [dict(row, round=i, warmNs=1 + i) for i in range(8)]
        study.check_selection([row], other)
        for key in ("hash", "result", "snapshotHex", "acc", "fused", "ir", "sites", "scratch", "allocated"):
            with self.assertRaisesRegex(ValueError, key):
                study.check_selection([row], [{**row, key: "changed" if isinstance(row[key], str) else 5}])

    def test_only_the_single_invocation_supplies_process_cost_and_cold_memory(self):
        ref = dict(name="compile", bytes=11, hash="abc", result=7, live=8, allocated=16, snapshot=0, snapshotHex="")
        cold = dict(ref, **dict.fromkeys(study.COUNTERS, 0), processNs=123, coldNs=11, rssBytes=1024,
                    processCpuNs=150, load1=4.5)
        warm = dict(cold, processNs=9_000, processCpuNs=8_000, load1=8.5, coldNs=17, rssBytes=2048, warmNs=5)
        combined = study.combine(ref, "A", cold, warm)
        self.assertEqual(combined, dict(cold, warmNs=5, coldRssBytes=1024, rssBytes=2048,
                                       warmProcessNs=9_000, warmProcessCpuNs=8_000, warmLoad1=8.5))
        for invalid in [cold, dict(warm, plans=1), dict(warm, result=8)]:
            with self.assertRaises(ValueError):
                study.combine(ref, "A", cold, invalid)

    def test_verify_logs_replays_reference_and_both_processes_with_fixed_work(self):
        def log(**changes):
            fields = dict(name="compile", bytes=11, hash="abc", result=1, live=8, allocated=16,
                          snapshot=0, snapshotHex="", decodeNs=3, linkNs=4, coldNs=11, **dict.fromkeys(study.COUNTERS, 0))
            fields.update(changes)
            return "STUDY " + " ".join(f"{k}={v}" for k, v in fields.items()) + "\n"

        settings = {"cases": ["compile"], "profile": [1, 1, 2], "profileUnit": "operations"}
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            reference = folder / "reference-native-compile.log"
            (folder / "reference-jvm-compile.log").write_text(log())
            reference.write_text(log())
            cold = folder / "00-jvm-compile-C-cold.log"
            warm = folder / "00-jvm-compile-C-warm.log"
            cold.write_text(log(plans=1, fused=2))
            warm.write_text(log(plans=1, fused=2) + "SAMPLE count=2 elapsedNs=20\n")
            row = dict(study.parse(cold.read_text(), "compile", 0), mode="C", host="jvm", round=0, warmNs=10)
            study.verify_logs(folder, [row], settings)
            calibrated = dict(settings, profile=[1, 1, {"jvm/compile": 2, "native/compile": 4}])
            study.verify_logs(folder, [row], calibrated)
            calibrated["profile"][2]["jvm/compile"] = 4
            with self.assertRaisesRegex(ValueError, "exactly 4"):
                study.verify_logs(folder, [row], calibrated)
            for key in ("warmNs", "coldNs", "code", "result"):
                with self.assertRaisesRegex(ValueError, "recorded metrics"):
                    study.verify_logs(folder, [dict(row, **{key: 100})], settings)
            for path, old, new in ((warm, "count=2", "count=3"), (cold, "fused=2", "fused=1"),
                                   (reference, "plans=0", "plans=1"), (reference, "result=1", "result=2")):
                original = path.read_text()
                path.write_text(original.replace(old, new))
                with self.assertRaises(ValueError):
                    study.verify_logs(folder, [row], settings)
                path.write_text(original)

    def test_variation_normalizes_per_variant_over_all_blocks_and_separates_processes(self):
        runs = [
            collections.defaultdict(int, host="jvm", name="compile", mode=mode, round=i,
                                    **dict.fromkeys(study.METRICS, 10 * (1 + study.VARIANTS.index(mode))))
            for i, order in enumerate(study.ORDERS * 2) for mode in order
        ]
        for row in runs:
            if row["round"] >= 4:
                row.update(warmLoad1=7.5, warmProcessCpuNs=150, warmProcessNs=100,
                           load1=3.0, processCpuNs=18, processNs=20)
        runs[-1]["warmNs"] *= 2
        summary = study.summarize(runs)
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            study.report_variation(runs, summary, "warmNs")
            study.report_variation(runs, summary, "coldRssBytes")
        self.assertIn("| 1 | jvm | 16 | 0 | 100.0 | 100.0 | — | — |", output.getvalue())
        self.assertIn("| 2 | jvm | 16 | 1 | 100.0 | 200.0 | 7.50 | 1.50 |", output.getvalue())
        self.assertIn("| 2 | jvm | 16 | 0 | 100.0 | 100.0 | 3.00 | 0.90 |", output.getvalue())
