import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import regression_pairs as study


class RegressionPairsTest(unittest.TestCase):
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

            args = ["study", folder, "--report", "--hosts", "native", "--cases", name]
            with mock.patch("sys.argv", args):
                study.main()
                summary = json.loads((root / "summary.json").read_text())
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
