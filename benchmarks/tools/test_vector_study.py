import sys
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "vector-study"))
import study
import workloads


class VectorStudyTest(unittest.TestCase):
    def test_round_pairs_reverse_and_rotate_all_modes(self):
        names = ["vm", "profile", "scalar", "vector", "loop-kotlin", "loop-vector", "generated"]
        rows = [study.order(names, r) for r in range(2 * len(names))]
        for forward, reverse in zip(rows[::2], rows[1::2]):
            self.assertEqual(forward, reverse[::-1])
        for column in zip(*rows[::2]):
            self.assertCountEqual(column, names)

    def test_paired_ratios_cancel_common_drift_and_require_every_counter(self):
        base = [dict(instructions=n) for n in (100, 200, 400, 800)]
        fast = [dict(instructions=n) for n in (75, 150, 300, 600)]
        for value in study.paired(fast, base, "instructions"):
            self.assertAlmostEqual(-25, value)
        with self.assertRaises(ValueError):
            study.paired(fast[1:], base, "instructions")
        fast[2]["instructions"] = 0
        self.assertIsNone(study.paired(fast, base, "instructions"))

    def test_timing_requires_fixed_work_same_guest_and_second_store_cache_hit(self):
        row = dict(mode="loop-vector", operation="add", hash="abc", count=32, times=[1, 2],
                   bindings=96, exits=0, reuse=7, hits=1, entries=97, decode=1, install=2, link=3, cold=4)

        def trial(**changes):
            with patch.object(study, "launch", return_value={**row, **changes}):
                return study.trial([], "loop-vector", "add", "abc", 32, 1, 2, None)

        self.assertEqual(10, trial()["setup"])
        for key in ("operation", "hash", "count", "bindings", "reuse", "hits", "entries", "exits", "times"):
            with self.subTest(key=key), self.assertRaises(ValueError):
                trial(**{key: [0, 1] if key == "times" else -1})

    def test_coverage_requires_stepped_counts_and_all_complete_loops(self):
        expected = dict(functions=1, backedges=2047)
        counts = dict(expected, totalLoops=9, totalIterations=9 * 2048, totalBackedges=9 * 2047,
                      kernelNs=5, totalNs=7, warmKernelNs=3, warmNs=5)

        def check(**changes):
            fields = " ".join(f"{key}={value}" for key, value in {**counts, **changes}.items())
            return workloads.check_coverage("COVERAGE " + fields, "audio-simd", expected, 3, 2)

        self.assertEqual(counts, check())
        for key in ("functions", "backedges", "totalLoops", "totalIterations", "totalBackedges",
                    "warmKernelNs", "warmNs", "totalNs"):
            with self.subTest(key=key), self.assertRaises(ValueError):
                check(**{key: 0})


if __name__ == "__main__":
    unittest.main()
