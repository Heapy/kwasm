import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "optimizing"))
from compare import METRICS, contrast
from study import order
from verify_trials import verify, verify_registries


class TrialArchiveTest(unittest.TestCase):
    def setUp(self):
        names = ["original", "vm", "fixed-aot"]
        header = "host case sha256 policy reference metric pairs median pct low high".split()
        label = ["native", "coremark", "a" * 64]
        identity = dict(zip(header, label))
        self.raw = []
        trials = {name: [] for name in names}
        for r in range(4):
            for i, name in enumerate(order(names, r)):
                metrics = {k: 30 + r * 2 + i for k in METRICS}
                metrics["firstNs"] = metrics["setupNs"] + metrics["coldNs"]
                metrics["process"] *= 20
                metrics["processCpuNs"] *= 18
                trials[name].append(metrics)
                self.raw.append(dict(identity, **metrics, policy=name, round=r, position=i, startedNs=100 + r * 3 + i))
        table = []
        contrast(table, label, trials, references=["original", "vm"])
        self.summary = [dict(zip(header, row)) for row in table]
        self.proof = [dict(identity, policy=name, source=130, compiled=charge, entries=int(charge > 0),
                           kernels=0, exits=0) for name, charge in (("vm", 0), ("fixed-aot", 123))]

    def test_isolated_packages_match_the_proof_for_both_hosts_and_the_same_inputs(self):
        packages, proofs = [], []
        for host in ("jvm", "native"):
            proof = dict(self.proof[1], host=host, graphSha256="a" * 64, labelsSha256="b" * 64)
            proofs.append(proof)
            packages.append(dict(proof, registry="Fixed", vmBytes=100, generatedBytes=75,
                                 kotlinBytes=600, packageBytes=183, deltaBytes=83, result="42",
                                 hiddenClasses="3" if host == "jvm" else "",
                                 hiddenClassBytes="49" if host == "jvm" else ""))
        verify_registries(packages, proofs + proofs)
        for changes in (dict(graphSha256=""), dict(labelsSha256=""), dict(entries=4), dict(result="43"),
                        dict(generatedBytes=0), dict(hiddenClasses=""), dict(deltaBytes=75), dict(kotlinBytes=490)):
            with self.assertRaises(ValueError):
                verify_registries([dict(packages[0], **changes), packages[1]], proofs)
        with self.assertRaises(ValueError):
            verify_registries(packages[:1], proofs)
        with self.assertRaises(ValueError):
            verify_registries(packages, [*proofs, dict(proofs[1], exits=1)])

    def test_paired_statistics_bind_each_metric_to_its_observations(self):
        verify(self.raw, self.summary, self.proof)
        for key in ("median", "pct", "pairs", "low", "high"):
            modified = dict(self.summary[-1], **{key: 1000})
            with self.assertRaises(ValueError):
                verify(self.raw, [*self.summary[:-1], modified], self.proof)
        for rows in (self.summary[:-1], self.summary * 2, self.summary[:len(METRICS) * 3]):
            with self.assertRaises(ValueError):
                verify(self.raw, rows, self.proof)

    def test_proof_cannot_change_charge_or_fall_back_to_the_vm(self):
        for changes in (dict(compiled=0), dict(entries=0), dict(source=131), dict(sha256="b" * 64)):
            with self.assertRaises(ValueError):
                verify(self.raw, self.summary, [self.proof[0], dict(self.proof[1], **changes)])
        with self.assertRaises(ValueError):
            verify(self.raw, self.summary, self.proof[:1])
        verify(self.raw, self.summary, [], metered=True)

    def test_variant_alias_keeps_the_underlying_execution_requirement(self):
        for row in [*self.raw, *self.summary, *self.proof]:
            if row["policy"] == "fixed-aot":
                row["policy"] = "candidate"
        proofs = [dict(self.proof[0], mode="vm"), dict(self.proof[1], mode="fixed-aot")]
        verify(self.raw, self.summary, proofs)
        for changes in (dict(compiled=0, entries=0), dict(mode="vm"), dict(mode="")):
            with self.assertRaises(ValueError):
                verify(self.raw, self.summary, [proofs[0], dict(proofs[1], **changes)])

    def test_phase_capture_has_no_throughput_samples(self):
        for case, fields in (
            ("scroll", {"firstImportNs": "warmNs"}),
            ("compile", {"reusedLinkNs": "setupNs", "reusedInvokeNs": "coldNs",
                         "reusedFirstNs": "firstNs", "reusedNextNs": "warmNs"}),
        ):
            with self.subTest(case=case):
                raw = [dict(r, case=case, warmNs="", **{k: r[v] for k, v in fields.items()}) for r in self.raw]
                summary = [dict(r, case=case) for r in self.summary if r["metric"] != "warmNs"]
                summary.extend(dict(r, case=case, metric=k) for k, v in fields.items()
                               for r in self.summary if r["metric"] == v)
                verify(raw, summary, [], metered=True)
                with self.assertRaises(ValueError):
                    verify(raw, summary[:-1], [], metered=True)
                raw[-1][next(iter(fields))] = ""
                with self.assertRaises(ValueError):
                    verify(raw, summary, [], metered=True)

    def test_phase_totals_are_checked_even_when_the_median_is_unchanged(self):
        bad = dict(self.raw[-1], firstNs=9999)
        with self.assertRaisesRegex(ValueError, "setup"):
            verify([*self.raw[:-1], bad], self.summary, self.proof)
