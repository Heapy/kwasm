from pathlib import Path
import sys
import tempfile
import unittest
import zipfile

sys.path.insert(0, str(Path(__file__).parent / "cold-cli"))
from distribution import driver_id, effects, order, package, SAMPLE


class CommandDistributionTests(unittest.TestCase):
    def test_comparisons_pair_the_same_host_and_runtime(self):
        names = ["initial", "initial-p1", "current", "current-p1"]
        rows = [dict(round=i, position=j, policy=p, process=cost, processCpuNs=cost, rss=100, instructions=0)
                for i in range(8) for j, p in enumerate(order(names, i))
                for cost in [(i+1) * (names.index(p) + 1)]]
        results = list(effects(rows))
        self.assertNotIn("instructions", {r["metric"] for r in results})
        changes = {r["reference"]: r["pct"] for r in results if r["policy"] == "current-p1" and r["metric"] == "process"}
        self.assertEqual(changes, {"initial": 300, "initial-p1": 100, "current": 33.333})
        with self.assertRaises(ValueError):
            list(effects(rows[:-1]))

    def test_three_versions_retain_the_intermediate_reference_per_profile(self):
        for suffixes in (("",), ("", "-p1")):
            names = [name + ending for name in ("before", "opt", "after") for ending in suffixes]
            rows = [dict(round=i, position=j, policy=p, process=10 + i, processCpuNs=3, rss=1, instructions=2)
                    for i in range(4) for j, p in enumerate(order(names, i))]
            pairs = {(r["policy"], r["reference"]) for r in effects(rows)}
            for suffix in suffixes:
                self.assertIn(("after" + suffix, "before" + suffix), pairs)
                self.assertIn(("after" + suffix, "opt" + suffix), pairs)
            self.assertNotIn(("after", "opt-p1"), pairs)

    def test_missing_component_or_compiler_dependency_is_detected(self):
        with tempfile.TemporaryDirectory() as tmp:
            image = Path(tmp)
            lib = image / "jvm/lib"
            lib.mkdir(parents=True)
            with zipfile.ZipFile(lib / "core.jar", "w") as archive:
                for name in ("Store", "wasi/WasiPreview1"):
                    archive.writestr(f"io/heapy/kwasm/{name}.class", b"")
            self.assertGreater(package(image, "jvm", False), 0)
            with self.assertRaises(ValueError):
                package(image, "jvm", True)
            with zipfile.ZipFile(lib / "more.jar", "w") as archive:
                for name in ("component/Component", "wasi/components/WasiComponents", "snapshot/KwasmSnapshot"):
                    archive.writestr(f"io/heapy/kwasm/{name}.class", b"")
            self.assertGreater(package(image, "jvm", True), 0)
            with self.assertRaises(ValueError):
                package(image, "jvm", False)
            with zipfile.ZipFile(lib / "more.jar", "a") as archive:
                archive.writestr("io/heapy/kwasm/compiler/Compilation.class", b"")
            with self.assertRaisesRegex(ValueError, "compiler"):
                package(image, "jvm", True)

    def test_driver_digest_normalizes_only_the_equal_64_mib_limit(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / SAMPLE / "src/hostMain/kotlin/Command.kt"
            source.parent.mkdir(parents=True)
            (root / SAMPLE / "build.gradle.kts").write_text("kotlin {}")
            source.write_text("maxMemoryBytes = 64L * 1024 * 1024,")
            expected = driver_id(root)
            source.write_text("maxMemoryPages = 1024,")
            self.assertEqual(driver_id(root), expected)
            source.write_text("maxMemoryPages = 1025,")
            self.assertNotEqual(driver_id(root), expected)
