"""Regression checks for staging and per-target conformance evidence."""

from pathlib import Path
import json
import subprocess
import sys
import tempfile
import unittest

from pinned_wasm import COMMANDS, CORPORA, REQUIRED, TRUNCATIONS, core_opcodes, inventory, stage


VERIFY = Path(__file__).with_name("verify-pinned-results.py").resolve()
TRANSFER = VERIFY.with_name("verify-snapshot-transfer.py")
SUMMARY = """source scripts: 258
converted scripts: 258
converted by WABT: 228
converted by wasm-tools: 30
Zero data count scripts: 2
converter-excluded scripts (not executed): 0
"""
RESULT = "TCK: 258 manifest(s), 65199 command(s), 65199 passed, 0 failed, 0 excluded, 0 manifest error(s)"
WASI = "kwasm official WASI Preview 1: 72 fixture(s), 72 passed, 0 failed, 0 excluded"
for minor, upstream in ((2, 0), (3, 44)):
    cases = json.loads((VERIFY.parents[1] / f"wasm-tck/components/p{minor}.json").read_text())
    for case in cases:
        WASI += f'\nkwasm WASI 0.{minor} PASS {case["name"]} {case["entry"]}'
    WASI += f"\nkwasm WASI 0.{minor} corpus: {len(cases)}/{len(cases)} passed, {upstream} upstream, 0 skipped"
for line in (VERIFY.parents[1] / "wasm-tck/components/stable.wit.txt").read_text().splitlines():
    if line.startswith("world ") and "@0.3.3 " in line:
        for abi in ("sync", "callback"):
            WASI += f"\nkwasm WIT link {line.split()[1]} {abi}"
for enabled in ("false", "true"):
    for reverse in ("false", "true"):
        WASI += f"\nkwasm WASI compatibility preview3={enabled} reverse={reverse} passed"
STEPPED = "kwasm stepped opcodes: " + " ".join(f"{n:x}" for n in sorted(core_opcodes() - TRUNCATIONS))
EXTRA = "kwasm supplemental opcodes: " + " ".join(f"{n:x}" for n in sorted(TRUNCATIONS))
COMPOSER = "kwasm WAT composer: 2134 module(s), 65199 commands passed"


class PinnedWasmTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.tck = self.root / "wasm-tck/build"
        self.generated = self.tck / "generated/tck"

    def populate(self, root, extension, corpus=CORPORA[REQUIRED]):
        for script, count in corpus.scripts.items():
            file = root / script.with_suffix("." + extension)
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(json.dumps({"source_filename": str(script), "commands": [None] * count}) if extension == "json" else "")

    def verify(self, *targets, valid):
        process = subprocess.run(
            [sys.executable, str(VERIFY), *targets], cwd=self.root, capture_output=True, text=True,
        )
        self.assertEqual(valid, process.returncode == 0, process.stdout + process.stderr)

    def test_profiles_preserve_exact_paths_and_command_counts(self):
        source = self.root / "core"
        self.populate(source, "wast", CORPORA["core"])
        self.assertEqual(258, len(COMMANDS))
        for name, n, commands in (("scalar", 192, 39132), ("simd", 251, 65122), ("core", 258, 65199)):
            corpus = CORPORA[name]
            target = self.root / (name + "-stage")
            stage(source, target, corpus)
            self.assertEqual(n, len(inventory(target, "wast", corpus)))
            self.assertEqual(commands, sum(corpus.scripts.values()))
            with self.assertRaises(SystemExit):
                stage(source, target, corpus)
        script = source / "simd/simd_const.wast"
        script.rename(script.with_name("renamed.wast"))
        with self.assertRaises(SystemExit):
            stage(source, self.root / "extra")

    def test_manifest_substitution_and_per_script_losses_are_detected(self):
        self.populate(self.generated, "json")
        old = self.generated / "address.json"
        new = self.generated / "replacement.json"
        old.rename(new)
        with self.assertRaises(SystemExit):
            inventory(self.generated, "json")
        new.rename(old)
        manifest = json.loads(old.read_bytes())
        manifest["source_filename"] = "rename.wast"
        old.write_text(json.dumps(manifest))
        with self.assertRaises(SystemExit):
            inventory(self.generated, "json")
        manifest["source_filename"] = "address.wast"
        old.write_text(json.dumps(manifest))
        other = self.generated / "align.json"
        old_data, other_data = old.read_bytes(), other.read_bytes()
        old.write_bytes(other_data)
        other.write_bytes(old_data)
        with self.assertRaises(SystemExit):
            inventory(self.generated, "json")

    def test_directory_counts_and_converter_totals_are_independent(self):
        self.populate(self.generated, "json")
        summary = self.generated / "_conversion-summary.txt"
        log = self.root / "artifacts/linux-arm64.log"
        log.parent.mkdir()
        log.write_text(f"kwasm generated Native {RESULT}\nkwasm stepped Native {RESULT}\nkwasm deterministic Native {RESULT}\n{STEPPED}\n{EXTRA}\n{WASI}\n")
        for malformed in (
            SUMMARY.replace("WABT: 228", "WABT: 229"),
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
        log.write_text(f"kwasm generated Native {RESULT}\nkwasm stepped Native {RESULT}\nkwasm deterministic Native {RESULT}\n{STEPPED}\n{EXTRA}\n{WASI}\n")
        (self.generated / "gc/array.json").rename(self.generated / "extra.json")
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
        for target in ("a", "b"):
            directory = self.tck / "transfer" / target
            directory.mkdir(parents=True)
            (directory / "vector.bin").write_bytes(bytes(65887))
            (directory / "memory64.bin").write_bytes(bytes(65999))
            for stop in ("pause", "fuel", "import", "timer", "write"):
                (directory / f"{stop}.bin").write_bytes(stop.encode())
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
        verify("--received", "snapshot", "b", valid=False)
        report("b", "kwasm portable snapshot: restored external bytes\n"
                    "kwasm vector snapshot: restored external bytes\n"
                    "kwasm memory64 snapshot: restored external bytes\n" +
                    "".join(f"kwasm {stop}.bin snapshot: restored external bytes\n"
                            for stop in ("pause", "fuel", "import", "timer", "write")) + line)
        vector = self.tck / "transfer/b/vector.bin"
        vector.write_bytes(bytes(65886) + b"x")
        verify("--received", "snapshot", "b", valid=False)
        vector.write_bytes(bytes(65887))
        verify("--received", "snapshot", "b", valid=True)
        verify("--received", "snapshot", "--reply-dir", "return", "b", valid=True)
        for name in ("portable.bin", "vector.bin", "memory64.bin", "pause.bin", "import.bin", "fuel.bin", "timer.bin", "write.bin"):
            expected = self.root / ("snapshot" if name == "portable.bin" else name)
            self.assertEqual(expected.read_bytes(), (self.root / "return" / name).read_bytes())
        memory = self.tck / "transfer/b/memory64.bin"
        memory.write_bytes(bytes(65998) + b"x")
        verify("--received", "snapshot", "b", valid=False)
        memory.write_bytes(bytes(65999))
        (self.tck / "transfer/b/import.bin").write_bytes(b"other")
        verify("--received", "snapshot", "b", valid=False)
        (self.tck / "transfer/b/import.bin").write_bytes(b"import")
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
        report("SimdDifferential", "kwasm Wasmtime SIMD: 236 opcodes, 10450 cases passed")
        report("RelaxedSimd", EXTRA)
        runtime = (f"{STEPPED}\nkwasm generated {RESULT}\nkwasm stepped {RESULT}\nkwasm deterministic {RESULT}\n"
                   "kwasm alternatives: 32 either command(s)\nkwasm SIMD malformed text: 509 command(s)")
        for incomplete in (runtime, COMPOSER, f"{runtime}\n{runtime}\n{COMPOSER}"):
            report("GeneratedSpecCorpus", incomplete)
            self.verify(":tck:jvmTest", valid=False)
        for broken in ("stepped", "deterministic", "32 either", "509 command", "113fd"):
            report("GeneratedSpecCorpus", f"{runtime}\n{COMPOSER}".replace(broken, "incomplete"))
            self.verify(":tck:jvmTest", valid=False)
        report("GeneratedSpecCorpus", f"{runtime}\n{COMPOSER}")
        self.verify(":tck:jvmTest", valid=True)
        for broken in (
            WASI.replace("cli-env.wasm wasi:cli/run@0.3.0", "cli-env.wasm wasi:cli/run@0.2.0"),
            WASI.replace("reverse=true", "reverse=false"),
            WASI.replace("wasi:http/middleware@0.3.3 callback", "wasi:http/middleware@0.3.3 sync"),
            WASI.replace("3/3 passed", "2/3 passed"),
            WASI + "\nkwasm WASI 0.2 PASS sum-p2.wasm wasi:cli/run@0.2.12",
            WASI.split("\n")[0],
        ):
            report("ConfiguredWasiTestsuite", broken)
            self.verify(":tck:jvmTest", valid=False)
        report("ConfiguredWasiTestsuite", WASI)
        self.verify(":tck:jvmTest", ":tck:macosArm64Test", valid=False)
        report("RelaxedSimd", EXTRA.replace("101fd", "100fd"))
        self.verify(":tck:jvmTest", valid=False)


if __name__ == "__main__":
    unittest.main()
