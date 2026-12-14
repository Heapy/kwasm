"""Smoke-test same-runner benchmark preparation without timing a JVM."""

import os
from pathlib import Path
import subprocess
import tempfile
import unittest


MEASURE = Path(__file__).with_name("measure-benchmark-baseline.sh").resolve()
INPUTS = ("benchmarks/src/fixture.kt", "benchmarks/build.gradle.kts", "benchmarks/upstreams.lock.json")


class BenchmarkBaselineTest(unittest.TestCase):
    def setUp(self):
        checkout = tempfile.TemporaryDirectory()
        self.addCleanup(checkout.cleanup)
        self.root = Path(checkout.name)
        self.base = self.root / "build/history-main"
        self.env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        self.env.update(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1")
        for project in (self.root, self.base):
            (project / "benchmarks/src").mkdir(parents=True)
            for path in INPUTS:
                (project / path).write_text("identical\n")
            self.git(project, "init", "-q")
            self.git(project, "add", "benchmarks")
            self.git(project, "-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                     "commit", "-qm", project.name)
        self.sha = self.git(self.base, "rev-parse", "HEAD")
        # Produce the files Gradle would write and check the selected profile.
        gradle = self.base / "gradlew"
        gradle.write_text("""#!/bin/sh
set -eu
test "$1" = "--stacktrace"
test "$2" = "--no-build-cache"
test "$3" = ":benchmarks:normalize${PROFILE}Benchmark"
dir=benchmarks/build/reports/benchmarks/main/run
mkdir -p "$dir" benchmarks/build/performance
echo raw > "$dir/$TARGET.json"
echo normalized > "benchmarks/build/performance/current-$TARGET.json"
""")
        gradle.chmod(0o755)

    def git(self, path, *args):
        return subprocess.check_output(["git", *args], cwd=path, text=True, env=self.env).strip()

    def measure(self, target="jvm", revision=None):
        return subprocess.run(
            ["bash", MEASURE, target, revision or self.sha],
            env=dict(self.env, PROFILE=target[0].upper() + target[1:], TARGET=target),
            cwd=self.root, capture_output=True, text=True, check=False,
        )

    def test_each_target_saves_matching_commits_raw_and_normalized_reports(self):
        for target in ("jvm", "linuxX64", "macosArm64"):
            with self.subTest(target=target), tempfile.TemporaryDirectory() as saved:
                result = self.measure(target)
                self.assertEqual(0, result.returncode, result.stderr)
                output = self.root / "benchmarks/build/performance/history" / target
                self.assertEqual(self.sha, (output / "baseline-commit.txt").read_text().strip())
                self.assertEqual(self.git(self.root, "rev-parse", "HEAD"),
                                 (output / "candidate-commit.txt").read_text().strip())
                self.assertEqual("raw\n", (output / f"raw/run/{target}.json").read_text())
                self.assertEqual("normalized\n", (output / "baseline.json").read_text())
                self.assertNotEqual(0, self.measure(target).returncode)
                (self.base / "benchmarks/build").rename(Path(saved) / "build")
                self.assertNotEqual(0, self.measure(target).returncode)

    def test_refuses_a_moved_revision_or_changed_benchmark_before_running_gradle(self):
        self.assertNotEqual(0, self.measure(revision="f" * 40).returncode)
        self.assertNotEqual(0, self.measure("other").returncode)
        for path in INPUTS:
            with self.subTest(path=path):
                (self.root / path).write_text("changed\n")
                self.assertIn("different benchmark inputs", self.measure().stderr)
                (self.root / path).write_text("identical\n")
        self.assertFalse((self.base / "benchmarks/build").exists())
        self.assertFalse((self.root / "benchmarks/build").exists())


if __name__ == "__main__":
    unittest.main()
