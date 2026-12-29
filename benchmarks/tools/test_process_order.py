import math
import unittest

from process_order import crossover, delays, faster_from, sensitivity, warmup


def launches(rounds=4):
    # Both processes have the same guest. Candidate is 20% faster at
    # identical load. Each later slot within one round costs another 50%.
    for r in range(rounds):
        names = ["vm", "code", "test"]
        i = r // 2 % len(names)
        names = names[i:] + names[:i]
        for position, name in enumerate(names[::-1] if r % 2 else names):
            elapsed = (100 if name == "vm" else 80) * 1.5 ** position
            yield dict(host="native", case="scroll", sha256="input", round=r, position=position,
                       policy=name, warmNs=elapsed, process=elapsed * 5)


class ProcessOrderTest(unittest.TestCase):
    def test_observed_times_must_agree_with_every_declared_position_across_rounds(self):
        rows = [dict(row, startedNs=str(100 + i)) for i, row in enumerate(launches())]
        self.assertTrue(list(sensitivity(reversed(rows))))
        for value in ("", None, "NaN", 102, 104, 0, -1):
            with self.assertRaisesRegex(ValueError, "launch time"):
                list(sensitivity([*rows[:3], dict(rows[3], startedNs=value), *rows[4:]]))

    def test_input_hashes_prevent_mixing_compiler_graphs_or_expected_replies(self):
        rows = [dict(row, case="plugin", graphSha256="a" * 64, labelsSha256="c" * 64) for row in launches()]
        for key in ("graphSha256", "labelsSha256"):
            self.assertEqual(next(sensitivity(rows))[key], rows[0][key])
            different = dict(rows[0], **{key: "b" * 64})
            for bad in (different, dict(rows[0], **{key: ""})):
                with self.assertRaisesRegex(ValueError, key):
                    list(sensitivity([bad, *rows[1:]]))
            other = [dict(row, host="jvm", **{key: "d" * 64}) for row in rows]
            with self.assertRaisesRegex(ValueError, "across hosts"):
                list(sensitivity(rows + other))

    def test_flag_an_entire_comparison_only_after_both_wall_cpu_limits(self):
        rows = [dict(row, process=2_000_000_000, processCpuNs=2_100_000_000) for row in launches()]
        rows[0].update(process=600_000_000, processCpuNs=100_000_000)
        rows[1].update(process=3_000_000_000, processCpuNs=2_000_000_000)
        self.assertEqual(next(delays(rows))["flagged"], 0)
        rows[1]["process"] += 1
        report, = delays(reversed(rows))
        self.assertEqual((report["processes"], report["flagged"]), (12, 1))
        self.assertEqual((report["maxWallMinusCpuNs"], report["maxWallOverCpu"]), (1_000_000_001, 6))
        with self.assertRaises(ValueError):
            list(delays(rows[1:]))
        for bad in (0, math.nan, math.inf, -1):
            with self.assertRaises(ValueError):
                list(delays([dict(rows[0], processCpuNs=bad), *rows[1:]]))

    def test_batched_warmup_preserves_process_pairs_and_separates_first_call(self):
        rows = []
        for r in launches():
            factor = r["round"] + 1
            first = (200 if r["policy"] == "code" else 100) * factor
            second = (5 if r["policy"] == "code" else 10) * factor
            rows.append(dict(r, total1Ns=str(first), total2Ns=first + second, total4Ns=first + second + 4,
                             total8Ns=""))
        first, next_call, pair = [r for r in warmup(reversed(rows)) if r["policy"] == "code"]
        self.assertEqual((first["first"], first["last"], first["pct"], first["deltaNs"]), (1, 1, 100, 250))
        self.assertEqual((next_call["first"], next_call["last"], next_call["nsPerCall"]), (2, 2, 12.5))
        self.assertEqual((next_call["low"], next_call["high"], next_call["deltaNs"]), (-50, -50, -12.5))
        self.assertEqual((pair["first"], pair["last"], pair["nsPerCall"]), (3, 4, 2))
        for bad in (dict(total4Ns=""), dict(total2Ns=1), dict(total1Ns=0), dict(total4Ns=0)):
            with self.assertRaises(ValueError):
                list(warmup([*rows[:-1], dict(rows[-1], **bad)]))
        for absent in ("total1Ns", "total2Ns"):
            with self.assertRaises(ValueError):
                list(warmup(dict(r, **{absent: None}) for r in rows))

    def test_reuse_can_beat_the_option_off_before_recovering_the_cost_of_shipping_it(self):
        times = {"vm": (100, 200, 400, 800), "test": (60, 120, 240, 480), "code": (150, 170, 260, 390)}
        rows = [dict(r, **{f"total{2**i}Ns": v for i, v in enumerate(times[r["policy"]])}) for r in launches()]
        result, = crossover(rows, original="test")
        self.assertEqual((2, 8, 8), (result["offFrom"], result["originalFrom"], result["blockCheckedFrom"]))
        self.assertEqual((90, 1, -90), (result["originalMaxLossNs"], result["originalMaxLossAt"],
                                       result["originalLastDeltaNs"]))
        self.assertEqual((50, -410), (result["offFirstDeltaNs"], result["offLastDeltaNs"]))
        compared = {r["policy"]: r for r in crossover(reversed(rows))}
        self.assertEqual(0, compared["test"]["offMaxLossNs"])
        self.assertIsNone(compared["test"]["offMaxLossAt"])
        self.assertEqual(2, compared["code"]["blockCheckedFrom"])
        with self.assertRaises(ValueError):
            list(crossover(rows, original="absent"))

    def test_reuse_does_not_ignore_duplicate_counts_or_inconclusive_reversals(self):
        for bad in ([(1, -3), (1, -2)], [(4, -1), (2, -2)], [(1, math.nan)]):
            with self.assertRaises(ValueError):
                faster_from(bad)
        self.assertEqual(4, faster_from([(1, -4), (2, 0), (4, -3)]))
        rows = [dict(r, total1Ns=(100 if r["policy"] != "code" else (88 if r["round"] < 2 else 67)))
                for r in launches()]
        row, = crossover(rows, original="test")
        self.assertEqual(1, row["offFrom"])
        self.assertIsNone(row["blockCheckedFrom"])

    def test_reverse_pairs_cancel_log_time_drift(self):
        for count in (4, 8, 12, 16):
            rows = list(sensitivity(reversed(list(launches(count)))))
            self.assertEqual(len(rows), 2)
            for item in rows:
                self.assertEqual(item["reference"], "vm")
                self.assertEqual((item["pct"], item["blockLow"], item["blockHigh"]), (-20, -20, -20))
                self.assertLess(item["beforePct"], -20)
                self.assertGreater(item["afterPct"], 0)
                self.assertGreater(item["high"], 0)

    def test_shared_baseline_cancels_only_in_total(self):
        rows = list(launches())
        for row in rows:
            # One possible mistake is adding the two intervals, which would
            # obscure a consistent gain over the original in every pair.
            row["warmNs"] = {"test": 100, "vm": 90 if row["round"] % 2 else 140, "code": 95}[row["policy"]]
        result, = sensitivity(reversed(rows), reference="vm", original="test")
        self.assertEqual((result["original"], result["reference"], result["policy"]), ("test", "vm", "code"))
        self.assertEqual((result["offDelta"], result["optionDelta"]), (15, -20))
        self.assertLess(result["offLow"], 0)
        self.assertGreater(result["optionHigh"], 0)
        self.assertEqual((result["totalDelta"], result["totalLow"], result["totalHigh"]), (-5, -5, -5))

    def test_three_arm_costs_require_distinct_complete_measurements(self):
        for original in ("absent", "vm"):
            with self.assertRaises(ValueError):
                list(sensitivity(launches(), reference="vm", original=original))
        rows = list(launches())
        next(r for r in rows if r["policy"] == "test")["warmNs"] = float("nan")
        with self.assertRaises(ValueError):
            list(sensitivity(rows, reference="vm", original="test"))

    def test_reports_use_guest_identity_and_separate_hosts(self):
        rows = [dict(r, case="cli", warmNs=None, host=h) for h in ("jvm", "native") for r in launches()]
        effects = list(sensitivity(rows, reference="test"))
        self.assertEqual({row["metric"] for row in effects}, {"process"})
        self.assertEqual([(r["host"], r["pct"]) for r in effects if r["policy"] == "vm"],
                         [("jvm", 25), ("native", 25)])
        rows[1]["sha256"] = "other"
        with self.assertRaises(ValueError):
            list(sensitivity(rows))

    def test_no_discarded_processes_or_invalid_times(self):
        rows = list(launches())
        for series in (rows[:-1], rows[:-3], rows + rows[:1]):
            with self.assertRaises(ValueError):
                list(sensitivity(series))
        for change in (dict(position=0), dict(warmNs=math.nan), dict(warmNs=-2), dict(warmNs=math.inf)):
            with self.assertRaises(ValueError):
                list(sensitivity([rows[0], dict(rows[1], **change), *rows[2:]]))
