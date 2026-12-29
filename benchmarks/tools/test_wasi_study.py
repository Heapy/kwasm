import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import wasi_study

from wasi_study import MODULE, check_driver, summarize


class WasiComparisonTest(unittest.TestCase):
    def test_an_interrupted_pair_preserves_snapshot_and_cold_process(self):
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            driver = folder / "launcher"
            driver.write_text("test driver")
            suite = folder / "suite"
            suite.mkdir()
            (suite / "sum.wasm").write_text("guest")
            commands = {build: {host: [driver, build, host] for host in ("jvm", "native")}
                        for build in ("base", "current")}
            args = SimpleNamespace(suite=suite, base_tree=folder, baseline="before", revision="after",
                                   output=folder, iterations=10, samples=1, forks=4, resume=False)
            executed = []

            def run(command, path, env):
                mode = command[5]
                if mode == "warm" and not args.resume:
                    raise InterruptedError()
                executed.append((command[1], command[2], mode))
                text = {"snapshot": "SNAPSHOT 512", "cold": "OK", "warm": "SAMPLE 25 10"}[mode]
                path.write_text(text)
                return text, dict(rss=2, process=10, processCpuNs=9, instructions=23)

            with patch.object(wasi_study, "GUESTS", {"p2": "sum.wasm"}), \
                 patch.object(wasi_study, "execute", side_effect=run), \
                 patch.object(wasi_study.platform, "platform", return_value="test"), \
                 patch.object(wasi_study.subprocess, "check_output", return_value="java"), patch("builtins.print"):
                with self.assertRaises(InterruptedError):
                    wasi_study.measure(args, commands, "native")
                args.resume = True
                wasi_study.measure(args, commands, "native")
                rows = json.loads((folder / "results.json").read_text())["data"]
                self.assertEqual(len(executed), 4 * (1 + 2 * args.forks))
                self.assertEqual([arm for arm, host, phase in executed if host == "native" and phase == "cold"],
                                 ["base", "current", "current", "base"] * 2)
                self.assertEqual(rows["jvm/p2/current"]["processes"][0]["warmNs"], 2.5)
                for path in (driver, suite / "sum.wasm", folder / "native/p2/current/3-warm.log"):
                    saved = path.read_bytes()
                    path.write_bytes(b"changed")
                    with self.assertRaises(ValueError):
                        wasi_study.measure(args, commands, "native")
                    path.write_bytes(saved)
                (folder / "settings.json").unlink()
                with self.assertRaisesRegex(ValueError, "missing checkpoint identity"):
                    wasi_study.measure(args, commands, "native")

    def test_existing_process_samples_still_give_the_published_intervals(self):
        for target in ("linuxX64", "macosArm64"):
            path = Path(__file__).resolve().parents[2] / MODULE / "77750dc" / (target + ".json")
            data = json.loads(path.read_bytes())
            stats = summarize(data["data"])
            self.assertEqual(data["summary"].keys(), stats.keys())
            for key, row in data["summary"].items():
                actual = stats[key]
                self.assertEqual(actual.keys(), row.keys())
                for field, value in row.items():
                    if field == "pairedChangePct":
                        self.assertEqual(value.keys(), actual[field].keys())
                        for metric, triple in value.items():
                            for expected, observed in zip(triple, actual[field][metric], strict=True):
                                self.assertAlmostEqual(expected, observed)
                    else:
                        self.assertEqual(value, actual[field])

    def test_component_changes_pair_processes_and_do_not_average_unknown_instruction_counts(self):
        def samples(factor):
            return {"snapshotBytes": 789, "processes": [
                {"warmNs": n * factor, "coldInstructions": 70 * factor, "warmInstructions": instructions}
                for n, instructions in [(5, 0), (10, 3), (15, 2), (25, 3)]
            ]}
        data = {"jvm/http/base": samples(2), "jvm/http/current": samples(1)}
        after = summarize(data)["jvm/http/current"]
        for field in ("warmNs", "coldInstructions"):
            self.assertEqual([-50.0] * 3, after["pairedChangePct"][field])
        self.assertNotIn("warmInstructions", after)
        data["jvm/http/current"]["processes"].pop()
        with self.assertRaises(ValueError):
            summarize(data)

    def test_driver_must_match_even_when_runtime_sources_differ(self):
        with tempfile.TemporaryDirectory() as work:
            a, b = [Path(work) / name for name in ("before", "after")]
            for root in (a, b):
                (root / MODULE).mkdir(parents=True)
                (root / MODULE / "build.gradle.kts").write_text("identical")
            check_driver(a, b)
            (b / MODULE / "src").mkdir()
            (b / MODULE / "src/Changed.kt").write_text("class Changed")
            with self.assertRaises(ValueError):
                check_driver(a, b)
