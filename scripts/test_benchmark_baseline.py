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
test "$3" = "--no-daemon"
case "$4" in
    :benchmarks:jvmBenchmarkCompile|:benchmarks:link*BenchmarkReleaseExecutable*) exit 0 ;;
esac
test "$4" = ":benchmarks:normalize${PROFILE}Benchmark"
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

    def run_gate(self, target, paired="true", fail_at=""):
        # Log every Gradle invocation and simulate a failure in a specific task.
        log = self.root / "invocations"
        for project, name in ((self.root, "candidate"), (self.base, "base")):
            gradle = project / "gradlew"
            gradle.write_text("""#!/bin/sh
set -eu
echo "NAME $*" >> "$LOG"
case "$* " in
    *"$FAIL_AT "*) exit 7 ;;
esac
""".replace("NAME", name))
            gradle.chmod(0o755)
        result = subprocess.run(
            ["bash", MEASURE.with_name("run-benchmark-gate.sh")],
            env=dict(self.env, KWASM_TARGET=target, COMPARE_WITH_MAIN=paired, BASELINE_REVISION=self.sha,
                     FAIL_AT=fail_at or "no-such-task", LOG=str(log)),
            cwd=self.root, capture_output=True, text=True, check=False,
        )
        return result, log.read_text().splitlines() if log.exists() else []

    def test_paired_runs_finish_both_builds_and_stop_at_the_first_failed_measurement(self):
        for target, task in (
            ("jvm", "jvmBenchmarkCompile"),
            ("linuxX64", "linkLinuxX64BenchmarkReleaseExecutableLinuxX64"),
            ("macosArm64", "linkMacosArm64BenchmarkReleaseExecutableMacosArm64"),
        ):
            with self.subTest(target=target):
                result, calls = self.run_gate(target, fail_at=f":benchmarks:{target}Benchmark")
                self.assertNotEqual(0, result.returncode)
                flags = "--stacktrace --no-build-cache --no-daemon"
                external = f"candidate {flags} :benchmarks:{target}ExternalComparisonReport"
                if target == "jvm":
                    external += " :benchmarks:performanceGateToolTest"
                timing = "--stacktrace --no-build-cache --daemon --init-script "
                timing += str(MEASURE.with_name("benchmark-history.init.gradle"))
                self.assertEqual([
                    f"candidate {flags} :benchmarks:{target}Test",
                    external,
                    f"candidate {flags} :benchmarks:{task}",
                    f"base {flags} :benchmarks:{task}",
                ], calls[:-1])
                self.assertTrue(calls[-1].startswith(f"base {timing} -Pkwasm.history.exclude="))
                self.assertTrue(calls[-1].endswith(f" :benchmarks:{target}Benchmark"))
                (self.root / "invocations").unlink()

    def test_without_history_keeps_the_external_comparison_and_uses_no_baseline(self):
        result, calls = self.run_gate("jvm", paired="false")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(3, len(calls))
        checks, external, gate = calls
        self.assertEqual("candidate --stacktrace :benchmarks:jvmTest", checks)
        self.assertIn(":benchmarks:jvmExternalComparisonReport", external)
        self.assertIn(":benchmarks:performanceGateToolTest", external)
        self.assertIn(":benchmarks:jvmPerformanceGate", gate)
        self.assertNotIn("--init-script", " ".join(calls))
        self.assertIn("-Pkwasm.benchmark.baseline=", gate.split())
        self.assertFalse((self.root / "benchmarks/build/performance/history").exists())

    def test_failed_differential_checks_prevent_any_timing(self):
        for target in ("jvm", "linuxX64", "macosArm64"):
            with self.subTest(target=target):
                result, calls = self.run_gate(target, fail_at=f":benchmarks:{target}Test")
                self.assertEqual(7, result.returncode, result.stderr)
                self.assertEqual(1, len(calls))
                self.assertTrue(calls[0].endswith(f" :benchmarks:{target}Test"))
                (self.root / "invocations").unlink()

    def test_failed_preparation_does_not_run_the_candidate_gate(self):
        for step in ("ExternalComparisonReport", "linkLinuxX64BenchmarkReleaseExecutableLinuxX64"):
            with self.subTest(step=step):
                result, calls = self.run_gate("linuxX64", fail_at=step)
                self.assertEqual(7, result.returncode, result.stderr)
                self.assertIn(step, calls[-1])
                self.assertFalse(any("PerformanceGate " in call for call in calls))
                (self.root / "invocations").unlink()
                history = self.root / "benchmarks/build/performance/history/linuxX64"
                if history.is_dir():
                    history.rename(self.root / step)

    def test_mismatched_inputs_prevent_even_the_external_profile_from_running(self):
        (self.root / INPUTS[0]).write_text("different workload\n")
        result, calls = self.run_gate("jvm")
        self.assertIn("different benchmark inputs", result.stderr)
        self.assertNotEqual(0, result.returncode)
        self.assertFalse(calls)

    def test_rejects_an_invalid_comparison_request_before_any_measurement(self):
        for target, mode in (("bad", "true"), ("jvm", "yes")):
            result, calls = self.run_gate(target, paired=mode)
            self.assertNotEqual(0, result.returncode)
            self.assertFalse(calls)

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
