import csv
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import regression_pairs as study


class RegressionPairsTest(unittest.TestCase):
    @mock.patch.object(study, "launch_load", return_value=2.5)
    def test_interrupted_series_checks_builds_and_archives_only_the_unfinished_process(self, admission):
        name = "firstInvokeCheckpointEnabled"
        launches = []

        def launch(folder, args, checkout, case):
            launches.append((folder, case))
            (folder / "run.log").write_text("started")
            if len(launches) == 3:
                raise InterruptedError()
            (folder / "desc").mkdir()
            (folder / "desc/main.txt").write_text(
                f"benchmark: guest.{case}\n"
                "configuration: iterations=5, warmups=3, iterationTime=500, iterationTimeUnit=ms, "
                "outputTimeUnit=ms, mode=avgt, advanced:nativeGCAfterIteration=true\n"
            )
            (folder / "results").mkdir()
            (folder / "results/shot.txt").write_text("1,2,3,4,5")

        with tempfile.TemporaryDirectory() as work, mock.patch.object(study, "native", launch), mock.patch("builtins.print"):
            root = Path(work)
            for tag in ("before", "after"):
                binary = root / tag / study.BINARY
                binary.parent.mkdir(parents=True)
                binary.write_text(tag)
            guest = root / "guest"
            guest.write_text("unchanged")
            out = root / "tests"
            base = ["check", str(out), "--hosts", "native", "--cases", name]
            options = [*base, "--coremark", str(guest), "--before", str(root / "before"), "--after", str(root / "after")]
            with mock.patch("sys.argv", options), self.assertRaises(InterruptedError):
                study.main()
            with mock.patch("sys.argv", options + ["--resume"]):
                binary.write_text("relinked")
                with self.assertRaisesRegex(ValueError, "changed settings"):
                    study.main()
                binary.write_text("after")
                study.main()
                study.main()
            self.assertEqual(len(launches), 9)
            self.assertEqual(launches[2], launches[3])
            self.assertEqual(len(list(out.glob("*/*.incomplete-*"))), 1)
            timing = out / "launches.csv"
            first_output = timing.read_bytes()
            with timing.open() as stream:
                measured = list(csv.DictReader(stream))
            self.assertEqual("".join(study.ORDERS), "".join(r["arm"] for r in measured))
            self.assertTrue(all(r["load"] == "2.5" and int(r["elapsedNs"]) > 0 for r in measured))
            self.assertTrue(all([float(r[f"ms{i}"]) for i in range(1, 6)] == [1, 2, 3, 4, 5]
                                for r in measured))
            receipt = launches[0][0].with_suffix(".sha256")
            receipt.rename(receipt.with_suffix(".missing"))
            with mock.patch("sys.argv", options + ["--resume"]), self.assertRaisesRegex(ValueError, "prefix"):
                study.main()
            receipt.with_suffix(".missing").rename(receipt)
            with mock.patch("sys.argv", base + ["--report"]):
                study.main()
                self.assertEqual(first_output, timing.read_bytes())
                self.assertEqual(admission.call_count, 9)
                last = launches[-1][0]
                clock = last / "timing.json"
                previous = clock.read_bytes()
                clock.write_text(json.dumps(dict(startedNs=1, elapsedNs=50, load=2.5)))
                last.with_suffix(".sha256").write_text(study.artifact_hash(last))
                with self.assertRaisesRegex(ValueError, "out-of-order"):
                    study.main()
                clock.write_bytes(previous)
                last.with_suffix(".sha256").write_text(study.artifact_hash(last))
                (launches[0][0] / "results/shot.txt").write_text("2,2,3,4,5")
                with self.assertRaisesRegex(ValueError, "changed process"):
                    study.main()
            self.assertEqual(len(launches), 9)

    def test_classpath_is_bound_even_if_a_resource_directory_was_absent(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            args = mock.Mock(cases=["mix"], hosts=["jvm"], blocks=1, coremark=root / "core.wasm",
                             java=study.sys.executable, before=root / "a", after=root / "b", resume=False)
            args.coremark.write_bytes(b"fixture")
            resources = root / "optional"
            for checkout in (args.before, args.after):
                cp = checkout / study.CLASSPATH
                cp.parent.mkdir(parents=True)
                cp.write_text(str(resources))
            settings = root / "settings.json"
            study.bind_inputs(args, settings)
            args.resume = True
            study.bind_inputs(args, settings)
            resources.mkdir()
            (resources / "data").write_bytes(b"new")
            with self.assertRaisesRegex(ValueError, "changed settings"):
                study.bind_inputs(args, settings)

    def test_jmh_must_match_the_selected_trial(self):
        item = dict(
            benchmark="guest.mix", mode="avgt", jvmArgs=["-Xbatch", "-Xmx1g"],
            warmupIterations=3, warmupTime="500 ms", measurementIterations=5, measurementTime="500 ms",
            primaryMetric=dict(score=3, scoreUnit="ms/op", rawData=[[1, 2, 3, 4, 5]]),
        )
        with tempfile.TemporaryDirectory() as folder:
            out = Path(folder) / "result.json"
            out.write_text(json.dumps([item]))
            self.assertEqual(study.read_jvm(out.parent, "mix"), [1, 2, 3, 4, 5])
            for mismatch in [dict(benchmark="guest.other"), dict(jvmArgs=[]), dict(warmupIterations=0),
                             dict(primaryMetric=dict(item["primaryMetric"], score=2))]:
                out.write_text(json.dumps([dict(item, **mismatch)]))
                with self.assertRaises(ValueError):
                    study.read_jvm(out.parent, "mix")

    def test_report_uses_whole_pairs_and_rejects_missing_or_inconsistent_native_evidence(self):
        name = "firstInvokeCheckpointEnabled"
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            for pair in range(4):
                for arm, cost in (("A", pair + 1), ("B", 2 * (pair + 1))):
                    base = root / arm / f"native-{name}-{pair}"
                    (base / "desc").mkdir(parents=True)
                    (base / "results").mkdir()
                    desc = base / "desc/main.txt"
                    desc.write_text(
                        f"benchmark: guest.{name}\n"
                        "configuration: iterations=5, warmups=3, iterationTime=500, iterationTimeUnit=ms, "
                        "outputTimeUnit=ms, mode=avgt, advanced:nativeGCAfterIteration=true\n"
                    )
                    raw = base / "results/shot.txt"
                    raw.write_text(",".join([str(cost)] * 5))

            args = ["study", folder, "--report", "--hosts", "native", "--cases", name, "--label", "control"]
            with mock.patch("sys.argv", args):
                study.main()
                summary = json.loads((root / "summary.json").read_text())
                with (root / "pairs.csv").open() as stream:
                    pairs = list(csv.DictReader(stream))
                self.assertEqual(study.ORDERS, tuple(p["order"] for p in pairs))
                self.assertTrue(all(float(p["beforeMs"]) * 2 == float(p["afterMs"]) for p in pairs))
                with (root / "summary.csv").open() as stream:
                    row, = csv.DictReader(stream)
                self.assertEqual(("control", "4", "100.0"), (row["run"], row["pairs"], row["pct"]))
                self.assertEqual(summary["native/" + name]["medians"], [2.5, 5])
                for endpoint in summary["native/" + name]["percent"]:
                    self.assertAlmostEqual(endpoint, 100)
                for bad in ["1,1", "1,1,1,1,nan", "1,1,1,0,1"]:
                    raw.write_text(bad)
                    with self.assertRaises(ValueError):
                        study.main()
                raw.write_text("8,8,8,8,8")
                desc.write_text(desc.read_text().replace("true", "false"))
                with self.assertRaises(ValueError):
                    study.main()
                desc.unlink()
                with self.assertRaises(ValueError):
                    study.main()
