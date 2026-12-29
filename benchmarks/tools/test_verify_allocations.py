from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "optimizing"))
from verify_allocations import verify


class AllocationArchiveTest(unittest.TestCase):
    def setUp(self):
        key = dict(host="native", case="scroll", iterations="0", calls="1", unit="objects", liveGuestBytes="12")
        identity = dict(key, sha256="a" * 64, graphSha256="", labelsSha256="", result="34")
        self.raw, self.totals = [], []
        for i, policy in enumerate(("vm", "layout-shared")):
            self.raw += [dict(identity, policy=policy, round="0", position=str(i), median="10", kept="2", lost="1"),
                         dict(identity, policy=policy, round="1", position=str(1-i), median="", kept="0", lost="3")]
            self.totals.append(dict(key, policy=policy, median="10", minimum="10", maximum="10",
                                    processes="1", probes="6", lost="4"))

    def test_retained_medians_exclude_lost_processes(self):
        verify(self.raw, self.totals)
        for changes in (dict(median="5"), dict(processes="2"), dict(lost="0"), dict(probes="5")):
            with self.assertRaises(ValueError):
                verify(self.raw, [dict(self.totals[0], **changes), self.totals[1]])
        for changes in (dict(median="0"), dict(lost="2"), dict(liveGuestBytes="14"), dict(result="35")):
            with self.assertRaises(ValueError):
                verify([self.raw[0], dict(self.raw[1], **changes), *self.raw[2:]], self.totals)

    def test_command_only_observations_require_explicit_unbound_mode(self):
        unbound = [dict(row, sha256="") for row in self.raw]
        verify(unbound, self.totals, unbound=True)
        with self.assertRaises(ValueError):
            verify(unbound, self.totals)
        with self.assertRaises(ValueError):
            verify([self.raw[0], *unbound[1:]], self.totals, unbound=True)

    def test_launch_order_and_coverage_are_complete(self):
        for changed in (self.raw[:-1], [dict(self.raw[0], position="1"), *self.raw[1:]]):
            with self.assertRaises(ValueError):
                verify(changed, self.totals)
        for totals in (self.totals[:-1], self.totals * 2):
            with self.assertRaises(ValueError):
                verify(self.raw, totals)
