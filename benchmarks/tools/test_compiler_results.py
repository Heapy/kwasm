import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "compiler-plugin"))
from compiler import ARMS, METRICS, SPANS, contrasts, order
from verify_compiler import verify_case


class CompilerResultsTest(unittest.TestCase):
    def setUp(self):
        self.pins = dict(module="a" * 64, sources="b" * 64, graph="c" * 64, labels="d" * 64)
        self.audit = [dict(self.pins, arm=arm, host="e" * 64, source="30", **work)
                      for arm, work in (("source", dict(Source="30")), ("plugin", dict(remainder="30")),
                                        ("indexed", dict(IndexedEntries="1", Indexed="10", remainder="20")))]
        self.rows, self.totals = [], []
        values = {}
        for r in range(4):
            for rank, arm in enumerate(order([*ARMS, "indexed"], r)):
                enabled = arm != "plain"
                active = arm not in ("plain", "collect")
                values[arm] = {key: 100 for key in METRICS}
                values[arm].update({k: 1 if active or (enabled and k in ("extractNs", "reportNs")) else None
                                    for k in SPANS})
                values[arm]["extensionNs"] = 5 if active else 2 if enabled else None
                self.rows.append(dict(position=rank, round=r, arm=arm, startedNs=100 + r * 4 + rank,
                                      library="f" * 64, module=self.pins["module"] if active else "",
                                      host="e" * 64 if active else "", sources=self.pins["sources"],
                                      plugin="1" * 64 if enabled else "", pluginBytes=8 if enabled else 0,
                                      runtimeBytes=42 if active else 0, guestBytes=66 if active else 0,
                                      **{k: str(v or "") for k, v in values[arm].items()}))
        for base, arms in contrasts(["indexed"]):
            for arm in arms:
                total = dict(arm=arm, reference=base, graph=self.pins["graph"], labels=self.pins["labels"],
                             library="f" * 64, rounds="4", hostBytes="50" if arm in ("plugin", "indexed") else "")
                for k, v in values[arm].items():
                    total[k] = str(v or "")
                    ref = values[base][k]
                    for suffix in ("Pct", "Low", "High"):
                        total[k + suffix] = str(100 * (v / ref - 1)) if v and ref else ""
                self.totals.append(total)

    def test_published_processes_require_the_same_product_inputs_and_actual_work(self):
        verify_case(self.pins, self.totals, self.rows, self.audit)
        for field in ("library", "module", "sources", "host", "plugin", "runtimeBytes", "startedNs", "analyzeNs"):
            rows = list(self.rows)
            rows[3] = dict(rows[3], **{field: "3"})
            with self.assertRaises(ValueError, msg=field):
                verify_case(self.pins, self.totals, rows, self.audit)
        bad = [*self.audit[:2], dict(self.audit[2], IndexedEntries="0")]
        with self.assertRaisesRegex(ValueError, "no Indexed"):
            verify_case(self.pins, self.totals, self.rows, bad)

    def test_every_metric_and_interval_belongs_to_the_published_pair(self):
        for field in ("graph", "labels", "hostBytes", "process", "analyzeNs", "processPct", "extensionNsHigh"):
            bad = [*self.totals[:-1], dict(self.totals[-1], **{field: "7"})]
            with self.assertRaises(ValueError, msg=field):
                verify_case(self.pins, bad, self.rows, self.audit)
