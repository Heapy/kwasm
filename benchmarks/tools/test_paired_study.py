import json
from pathlib import Path
import tempfile
import unittest

import paired_study as paired
from register_study import parse


class PairedStudyTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.settings = dict(cases=["mixed"], blocks=1, profiles={f"{h}/mixed": [3, 1, 2] for h in paired.HOSTS})
        self.rows = []
        header = ("STUDY name=mixed bytes=42 hash=abc result=17 live=0 allocated=0 snapshot=0 snapshotHex= "
                  "plans=1 code=16 sites=8 scratch=4 ir=32 fusion=0 fused=1 acc=0 decodeNs=3 linkNs=4 coldNs=5\n")
        for host in paired.HOSTS:
            ref = header.replace("plans=1", "plans=0").replace("fused=1", "fused=0")
            (self.root / f"reference-{host}-mixed.log").write_text(ref)
        for i, order in enumerate(paired.ORDER):
            for host in paired.HOSTS[::1 if i % 2 == 0 else -1]:
                for arm in order:
                    prefix = f"{i:02d}-{host}-mixed-{arm}"
                    factor = 1 if arm == "A" else 2
                    ns = factor * (10 + i)
                    (self.root / f"{prefix}-cold.log").write_text(header)
                    (self.root / f"{prefix}-warm.log").write_text(header + f"SAMPLE count=2 elapsedNs={2 * ns}\n")
                    self.rows.append(dict(parse(header, "mixed", 0), host=host, arm=arm, round=i, warmNs=ns,
                                          processNs=60, processCpuNs=3 * ns, rssBytes=100, coldRssBytes=50))

    def report(self):
        (self.root / "settings.json").write_text(json.dumps(self.settings))
        (self.root / "runs.jsonl").write_text("".join(json.dumps(row) + "\n" for row in self.rows))
        return paired.checked_summary(self.root)

    def test_both_arms_use_c_and_percentages_pair_the_same_rounds(self):
        for result in self.report().values():
            self.assertEqual(result["medians"][0]["setupNs"], 12)
            self.assertEqual(result["medians"][1]["warmNs"], 23)
            for field in ("processCpuNs", "warmNs"):
                for value in result["percent"][field]:
                    self.assertAlmostEqual(value, 100)
            for field in ("decodeNs", "linkNs", "setupNs"):
                self.assertEqual(result["percent"][field], [0, 0, 0])

    def test_refuses_a_balanced_prefix_and_wrong_process_order(self):
        self.settings["blocks"] = 2
        with self.assertRaisesRegex(ValueError, "out-of-order"):
            self.report()
        self.settings["blocks"] = 1
        self.rows[0], self.rows[1] = self.rows[1], self.rows[0]
        with self.assertRaisesRegex(ValueError, "out-of-order"):
            self.report()

    def test_rechecks_cold_and_warm_values_and_fixed_call_counts(self):
        for field in ("decodeNs", "warmNs"):
            self.rows[0][field] += 1
            with self.assertRaisesRegex(ValueError, "differ from process logs"):
                self.report()
            self.rows[0][field] -= 1
        self.settings["profiles"]["native/mixed"][-1] = 4
        with self.assertRaisesRegex(ValueError, "exactly 4"):
            self.report()

    def test_rejects_nonpositive_or_nonfinite_costs_and_changed_references(self):
        for value in (0, -1, float("inf"), float("nan")):
            self.rows[0]["processCpuNs"] = value
            with self.assertRaisesRegex(ValueError, "invalid processCpuNs"):
                self.report()
        self.rows[0]["processCpuNs"] = 30
        ref = self.root / "reference-native-mixed.log"
        ref.write_text(ref.read_text().replace("plans=0", "plans=1"))
        with self.assertRaisesRegex(ValueError, "reference unexpectedly ran register code"):
            self.report()
