"""Regression checks for staging and per-target conformance evidence."""

from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from pinned_wasm import SCRIPT_COUNTS, inventory, stage


VERIFY = Path(__file__).with_name("verify-pinned-results.py").resolve()
TRANSFER = VERIFY.with_name("verify-snapshot-transfer.py")
SUMMARY = """source scripts: 192
converted scripts: 192
converted by WABT: 162
converted by wasm-tools: 30
Zero data count scripts: 2
converter-excluded scripts (not executed): 0
"""
RESULT = "TCK: 192 manifest(s), 39132 command(s), 39132 passed, 0 failed, 0 excluded, 0 manifest error(s)"
WASI = "kwasm official WASI Preview 1: 72 fixture(s), 72 passed, 0 failed, 0 excluded"
COMPOSER = "kwasm WAT composer: 1658 module(s), 39132 commands passed"


class PinnedWasmTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.tck = self.root / "wasm-tck/build"
        self.generated = self.tck / "generated/tck"

    def populate(self, root, extension):
        for directory, count in SCRIPT_COUNTS.items():
            (root / directory).mkdir(parents=True, exist_ok=True)
            for i in range(count):
                (root / directory / f"{i}.{extension}").touch()

    def verify(self, *targets, valid):
        process = subprocess.run(
            [sys.executable, str(VERIFY), *targets], cwd=self.root, capture_output=True, text=True,
        )
        self.assertEqual(valid, process.returncode == 0, process.stdout + process.stderr)

    def test_only_deferred_directories_are_omitted(self):
        source, destination = self.root / "core", self.root / "staged"
        self.populate(source, "wast")
        for directory in ("simd", "relaxed-simd"):
            (source / directory).mkdir()
            (source / directory / "0.wast").touch()
        stage(source, destination)
        self.assertEqual(192, len(inventory(destination, "wast")))
        with self.assertRaises(SystemExit):
            stage(source, destination)
        (source / "new").mkdir()
        (source / "new/0.wast").touch()
        with self.assertRaises(SystemExit):
            stage(source, self.root / "extra")

    def test_directory_counts_and_converter_totals_are_independent(self):
        self.populate(self.generated, "json")
        summary = self.generated / "_conversion-summary.txt"
        log = self.root / "artifacts/linux-arm64.log"
        log.parent.mkdir()
        log.write_text(f"kwasm generated Native {RESULT}\n{WASI}\n")
        for malformed in (
            SUMMARY.replace("WABT: 162", "WABT: 163"),
            SUMMARY.replace("wasm-tools: 30", "wasm-tools: 27"),
            SUMMARY.replace("Zero data count scripts: 2", "Zero data count scripts: 1"),
            SUMMARY.replace("executed): 0", "executed): 1"),
            SUMMARY + "converted scripts: 193\n",
        ):
            summary.write_text(malformed)
            self.verify("linuxArm64", valid=False)
        summary.write_text(SUMMARY)
        self.verify("linuxArm64", valid=True)
        log.write_text(f"kwasm generated Native {RESULT}\n")
        self.verify("linuxArm64", valid=False)
        log.write_text(f"kwasm generated Native {RESULT}\n{WASI}\n")
        (self.generated / "gc/0.json").rename(self.generated / "extra.json")
        self.verify("linuxArm64", valid=False)

    def test_snapshot_transfer_requires_identical_actual_bytes_and_restore_evidence(self):
        def report(target, text):
            folder = self.tck / "test-results" / target
            folder.mkdir(parents=True, exist_ok=True)
            (folder / "TEST-GeneratedSpecCorpusTest.xml").write_text(
                f"<testsuite><system-out>{text}</system-out></testsuite>"
            )

        def verify(*args, valid):
            result = subprocess.run(
                [sys.executable, str(TRANSFER), *args], cwd=self.root, capture_output=True, text=True,
            )
            self.assertEqual(valid, result.returncode == 0, result.stdout + result.stderr)

        line = "kwasm portable snapshot hex: 12ab"
        report("a", line)
        verify("--write", "snapshot", "a", "a", valid=False)
        for invalid in ("", line + "\n" + line, line + "00", line + "z"):
            report("b", invalid)
            verify("--write", "snapshot", "a", "b", valid=False)
        report("b", line)
        verify("--write", "snapshot", "a", "b", valid=True)
        self.assertEqual(bytes.fromhex("12ab"), (self.root / "snapshot").read_bytes())
        verify("--received", "snapshot", "b", valid=False)
        report("b", "kwasm portable snapshot: restored external bytes\n" + line)
        verify("--received", "snapshot", "b", valid=True)
        (self.root / "snapshot").write_bytes(b"changed")
        verify("--received", "snapshot", "b", valid=False)

    def test_jvm_needs_both_replays_and_cannot_supply_another_targets_evidence(self):
        self.populate(self.generated, "json")
        (self.generated / "_conversion-summary.txt").write_text(SUMMARY)
        directory = self.tck / "test-results/jvmTest"
        directory.mkdir(parents=True)

        def report(name, text):
            (directory / f"TEST-{name}Test.xml").write_text(
                f"<testsuite><system-out>{text}</system-out></testsuite>"
            )

        report("ConfiguredWasiTestsuite", WASI)
        runtime = f"kwasm generated {RESULT}"
        for incomplete in (runtime, COMPOSER, f"{runtime}\n{runtime}\n{COMPOSER}"):
            report("GeneratedSpecCorpus", incomplete)
            self.verify(":tck:jvmTest", valid=False)
        report("GeneratedSpecCorpus", f"{runtime}\n{COMPOSER}")
        self.verify(":tck:jvmTest", valid=True)
        self.verify(":tck:jvmTest", ":tck:macosArm64Test", valid=False)


if __name__ == "__main__":
    unittest.main()
