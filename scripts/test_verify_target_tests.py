import tempfile
import unittest
from pathlib import Path

from verify_target_tests import native_test_output, verify


class DirectNativeTests(unittest.TestCase):
    def test_only_complete_successful_invocations_contribute_output(self):
        log = [
            "[==========] Running 2 tests from 1 test case.",
            "[ RUN      ] pkg.Suite.a", "first",
            "[       OK ] pkg.Suite.a (0 ms)",
            "[ RUN      ] pkg.Suite.b", "second",
            "[       OK ] pkg.Suite.b (9 ms)",
            "[  PASSED  ] 2 tests.",
        ]
        self.assertEqual(native_test_output(log), {"pkg.Suite.a": ["first"], "pkg.Suite.b": ["second"]})
        for broken in (log[1:], log[:-1], log[:3] + log[4:], log[:6] + log[7:],
                       [line.replace(".b", ".a") for line in log],
                       [line.replace("OK", "SKIPPED") for line in log],
                       [line.replace("PASSED", "FAILED") for line in log],
                       log[:-1] + ["[  PASSED  ] 3 tests."]):
            with self.subTest(log=broken), self.assertRaises(ValueError):
                native_test_output(broken)


class TargetTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.task = ":bindgen-runtime:macosArm64Test"
        self.directory = self.root / "wasm-bindgen-runtime/build/test-results/macosArm64Test"
        self.directory.mkdir(parents=True)

    def report(self, cases, name="first"):
        (self.directory / f"TEST-{name}.xml").write_text(f"<testsuite>{cases}</testsuite>")

    def test_require_executed_cases_for_every_target(self):
        for cases in (None, "", "<testcase><skipped/></testcase>"):
            with self.subTest(cases=cases):
                if cases is not None:
                    self.report(cases)
                with self.assertRaisesRegex(SystemExit, "no executed tests"):
                    verify([self.task], self.root)
        self.report("<testcase/>")
        with self.assertRaisesRegex(SystemExit, "iosSimulatorArm64Test"):
            verify([self.task, ":bindgen-runtime:iosSimulatorArm64Test"], self.root)

    def test_count_passing_cases_and_reject_failures(self):
        self.report("<testcase/><testcase><skipped/></testcase>")
        self.report("<testcase/>", "second")
        self.assertEqual(verify(["--continue", self.task], self.root), {self.task: 2})
        for result in ("error", "failure"):
            self.report(f"<testcase><{result}/></testcase>", "third")
            with self.assertRaisesRegex(SystemExit, "failed test"):
                verify([self.task], self.root)

    def test_android_compile_does_not_replace_host_tests(self):
        host = ":core:testAndroidHostTest"
        tasks = [":core:compileAndroidMain", host]
        self.report("<testcase/>")
        with self.assertRaisesRegex(SystemExit, "testAndroidHostTest"):
            verify(tasks, self.root)
        self.directory = self.root / "wasm-core/build/test-results/testAndroidHostTest"
        self.directory.mkdir(parents=True)
        self.report("<testcase/>")
        self.assertEqual(verify(tasks, self.root), {host: 1})

    def test_compile_only_matrix_entries_need_no_reports(self):
        self.assertEqual(verify([":core:compileAndroidMain", ":tck:compileTestKotlinLinuxArm64"], self.root), {})

    def test_jvm_reports_include_plain_test_tasks_and_the_wat_project(self):
        tasks = {
            ":bindgen-ksp:test": "wasm-bindgen-ksp/build/test-results/test",
            ":test-support-wat:jvmTest": "wasm-wat/build/test-results/jvmTest",
            ":module-study:jvmTest": "benchmarks/module-study/build/test-results/jvmTest",
            ":compiler:jvmTest": "wasm-compiler/build/test-results/jvmTest",
        }
        for task, path in tasks.items():
            with self.assertRaisesRegex(SystemExit, task):
                verify(tasks, self.root)
            self.directory = self.root / path
            self.directory.mkdir(parents=True)
            self.report("<testcase/>")
        self.assertEqual(verify(tasks, self.root), dict.fromkeys(tasks, 1))

    def test_native_benchmark_fixtures_use_the_benchmarks_project(self):
        task = ":benchmarks:linuxX64Test"
        self.directory = self.root / "benchmarks/build/test-results/linuxX64Test"
        self.directory.mkdir(parents=True)
        self.report("<testcase/>")
        self.assertEqual(verify([task], self.root), {task: 1})

    def test_native_command_transfer_uses_the_sample_project(self):
        task = ":samples-wasi-cli:macosArm64Test"
        self.directory = self.root / "samples/wasi-cli/build/test-results/macosArm64Test"
        self.directory.mkdir(parents=True)
        self.report("<testcase/>")
        self.assertEqual(verify([task], self.root), {task: 1})
