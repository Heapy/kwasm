"""Regression checks for staging and per-target conformance evidence."""

from pathlib import Path
import csv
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
# Replay the checked-in call inventory, then invalidate one observation at a time.
with (VERIFY.parents[1] / "wasm-tck/components/calls-jvm.csv").open(newline="") as stream:
    MEMBERS = list(csv.DictReader(stream))
for minor, upstream in ((2, 0), (3, 44)):
    cases = json.loads((VERIFY.parents[1] / f"wasm-tck/components/p{minor}.json").read_text())
    for case in cases:
        WASI += f'\nkwasm WASI 0.{minor} PASS {case["name"]} {case["entry"]}'
        WASI += f'\nkwasm WIT calls {case["name"]}'
        WASI += "".join(" " + row["member"] for row in MEMBERS
                        if case["name"] in row["guestImportsCalled"].split())
    WASI += f"\nkwasm WASI 0.{minor} corpus: {len(cases)}/{len(cases)} passed, {upstream} upstream, 0 skipped"
for line in (VERIFY.parents[1] / "wasm-tck/components/stable.wit.txt").read_text().splitlines():
    if line.startswith("world "):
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
            if valid:
                count = 16 if "--http" in args else 14
                self.assertIn(f"{count} portable snapshots", result.stdout)

        line = "kwasm portable snapshot hex: 12ab"
        for target in ("a", "b"):
            directory = self.tck / "transfer" / target
            directory.mkdir(parents=True)
            (directory / "vector.bin").write_bytes(bytes(65887))
            (directory / "memory64.bin").write_bytes(bytes(65999))
            (directory / "continuation.bin").write_bytes(bytes(529))
            (directory / "handoff.bin").write_bytes(bytes(398))
            (directory / "segment.bin").write_bytes(bytes(1212))
            (directory / "descriptor.bin").write_bytes(bytes(303))
            (directory / "threads.bin").write_bytes(bytes(134140))
            (directory / "numeric.bin").write_bytes(bytes(408))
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
                    "kwasm memory64 snapshot: restored external bytes\n"
                    "kwasm continuation snapshot: restored external bytes\n"
                    "kwasm handoff snapshot: restored external bytes\n"
                    "kwasm segment snapshot: restored external bytes\n"
                    "kwasm descriptor snapshot: restored external bytes\n"
                    "kwasm threads snapshot: restored external bytes\n"
                    "kwasm numeric snapshot: restored external bytes\n" +
                    "".join(f"kwasm {stop}.bin snapshot: restored external bytes\n"
                            for stop in ("pause", "fuel", "import", "timer", "write")) + line)
        verify("--http", "--received", "snapshot", "b", valid=False)
        http = "".join(
            f"kwasm http-p{m}.bin transfer: {guest} sha256={'a' * 64} fuel=100,75 "
            f"calls=2/{'b' * 64} final={'c' * 64}\n"
            f"kwasm http-p{m}.bin snapshot: restored external bytes\n"
            for m, guest in ((2, "kotlin-proxy.wasm"), (3, "http-service-echo.wasm"))
        )
        for m in (2, 3):
            for folder in (self.root, self.tck / "transfer/a", self.tck / "transfer/b"):
                (folder / f"http-p{m}.bin").write_bytes(bytes([m]) * 16384)
        xml = self.tck / "test-results/b/TEST-GeneratedSpecCorpusTest.xml"
        prior = xml.read_text()
        xml.write_text(prior.replace(line, http + line))
        report("a", http + "\n" + line)
        verify("--http", "--write", "snapshot", "a", "b", valid=True)
        for bad in (http.replace("100,75", "100,100"), http.replace("p2.bin snapshot", "pX.bin snapshot"),
                    http.replace("100,75", "100,76"), http.replace("calls=2/", "calls=3/"),
                    http.replace("final=c", "final=d"), http.replace("b" * 64, "e" * 64), http * 2):
            xml.write_text(prior.replace(line, bad + line))
            verify("--http", "--received", "snapshot", "b", valid=False)
        xml.write_text(prior.replace(line, http + line))
        verify("--http", "--received", "snapshot", "--reply-dir", "http-return", "b", valid=True)
        proof = self.root / "http-requests.json"
        reply = self.root / "http-return/http-requests.json"
        self.assertEqual(proof.read_bytes(), reply.read_bytes())
        for bad in ("null", "[]", "{}", "{"):
            proof.write_text(bad)
            verify("--http", "--received", "snapshot", "b", valid=False)
        proof.write_bytes(reply.read_bytes())
        (self.root / "http-p3.bin").write_bytes(b"other")
        verify("--http", "--received", "snapshot", "b", valid=False)
        xml.write_text(prior)
        handoff = self.tck / "transfer/b/handoff.bin"
        handoff.write_bytes(bytes(398) + b"x")
        verify("--received", "snapshot", "b", valid=False)
        handoff.write_bytes(bytes(398))
        segment = self.tck / "transfer/b/segment.bin"
        segment.write_bytes(bytes(1213))
        verify("--received", "snapshot", "b", valid=False)
        segment.write_bytes(bytes(1212))
        vector = self.tck / "transfer/b/vector.bin"
        vector.write_bytes(bytes(65886) + b"x")
        verify("--received", "snapshot", "b", valid=False)
        vector.write_bytes(bytes(65887))
        verify("--received", "snapshot", "b", valid=True)
        verify("--received", "snapshot", "--reply-dir", "return", "b", valid=True)
        for name in ("portable.bin", "vector.bin", "memory64.bin", "continuation.bin", "handoff.bin", "segment.bin", "descriptor.bin", "threads.bin", "numeric.bin", "pause.bin", "import.bin", "fuel.bin", "timer.bin", "write.bin"):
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

    def test_jvm_needs_all_replays_and_cannot_supply_another_targets_evidence(self):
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
                   f"kwasm JVM bytecode {RESULT}\nkwasm JVM bytecode installed 23 functions with 51 entries\n"
                   "kwasm alternatives: 32 either command(s)\nkwasm SIMD malformed text: 509 command(s)")
        jit = (f"kwasm JVM JIT {RESULT}\n"
               "kwasm JVM JIT armed 8 loops, loaded 2 classes, 7 entries, 49 refusals checked")
        report("LoopAdmissionCorpus", jit)
        for incomplete in (runtime, COMPOSER, f"{runtime}\n{runtime}\n{COMPOSER}"):
            report("GeneratedSpecCorpus", incomplete)
            self.verify(":tck:jvmTest", valid=False)
        for broken in ("stepped", "deterministic", "JVM bytecode TCK", "32 either", "509 command", "113fd"):
            report("GeneratedSpecCorpus", f"{runtime}\n{COMPOSER}".replace(broken, "incomplete"))
            self.verify(":tck:jvmTest", valid=False)
        for missing in ("23 functions", "51 entries"):
            report("GeneratedSpecCorpus", f"{runtime}\n{COMPOSER}".replace(missing, "0 " + missing.split()[1]))
            self.verify(":tck:jvmTest", valid=False)
        report("GeneratedSpecCorpus", f"{runtime}\n{COMPOSER}")
        for token in ("65199 passed", "8 loops", "2 classes", "7 entries", "49 refusals"):
            report("LoopAdmissionCorpus", jit.replace(token, "0 " + token.split()[1]))
            self.verify(":tck:jvmTest", valid=False)
        report("LoopAdmissionCorpus", f"{jit}\n{jit}")
        self.verify(":tck:jvmTest", valid=False)
        report("LoopAdmissionCorpus", jit)
        self.verify(":tck:jvmTest", valid=True)
        self.verify("--kotlin-aot", ":tck:jvmTest", valid=False)
        kotlin = (f"kwasm Kotlin AOT {RESULT}\nkwasm Kotlin AOT installed 23 functions with 51 entries\n"
                  "kwasm Kotlin AOT managed 3 entries")
        for bad in ("23 functions", "51 entries", "65199 passed", "3 entries"):
            report("KotlinAotCorpus", kotlin.replace(bad, "0 " + bad.split()[1]))
            self.verify("--kotlin-aot", ":tck:jvmTest", valid=False)
        report("KotlinAotCorpus", kotlin)
        self.verify("--kotlin-aot", ":tck:jvmTest", valid=True)
        register = kotlin.replace("Kotlin AOT", "Managed register")
        report("ManagedRegisterCorpus", register.replace("3 entries", "52 entries"))
        self.verify("--managed-register", ":tck:jvmTest", valid=False)
        report("ManagedRegisterCorpus", register)
        self.verify("--reports", "reports", "--kotlin-aot", "--managed-register", ":tck:jvmTest", valid=True)
        core = json.loads((self.root / "reports/jvmTest/core.json").read_bytes())["results"]
        self.assertEqual((258, 65199), (core["manifests"], core["commands"]))
        saved = core["compiled"]
        self.assertEqual(dict(armed=8, loaded=2, entries=7, refusals=49), saved["JVM JIT"])
        self.assertEqual(dict(functions=23, entries=51), saved["JVM bytecode"])
        self.assertEqual(dict(functions=23, entries=51, managed=3), saved["Kotlin AOT"])
        self.assertEqual(saved["Kotlin AOT"], saved["Managed register"])
        for broken in (
            WASI.replace("cli-env.wasm wasi:cli/run@0.3.0", "cli-env.wasm wasi:cli/run@0.2.0"),
            WASI.replace("reverse=true", "reverse=false"),
            WASI.replace("wasi:http/middleware@0.3.3 callback", "wasi:http/middleware@0.3.3 sync"),
            WASI.replace("11/11 passed", "10/11 passed"),
            WASI.replace(" wasi:io/error@0.2.12#[method]error.to-debug-string", ""),
            WASI.replace(" wasi:http/types@0.2.12#[method]future-trailers.get", ""),
            WASI.replace(" wasi:io/streams@0.2.12#[method]output-stream.blocking-splice", ""),
            WASI.replace(" wasi:random/insecure-seed@0.2.12#insecure-seed", ""),
            WASI.replace("50/50 passed", "49/50 passed"),
            WASI.replace(" wasi:cli/exit@0.3.3#exit-with-code", ""),
            WASI.replace(" wasi:http/types@0.3.3#[static]response.consume-body", ""),
            WASI.replace(" wasi:filesystem/types@0.3.3#[method]descriptor.readlink-at", ""),
            WASI.replace(" wasi:sockets/tcp@0.2.12#[method]tcp-socket.accept", ""),
            WASI.replace(" wasi:sockets/tcp@0.2.12#[method]tcp-socket.set-keep-alive-idle-time", ""),
            WASI.replace(" wasi:sockets/udp@0.2.12#[method]udp-socket.remote-address", ""),
            WASI.replace(" wasi:sockets/types@0.3.3#[method]tcp-socket.get-remote-address", ""),
            WASI.replace(" wasi:sockets/types@0.3.3#[method]udp-socket.send", ""),
            WASI.replace(" wasi:io/poll@0.2.12#[method]pollable.block", ""),
            WASI.replace(" wasi:http/types@0.2.12#[static]response-outparam.set", ""),
            WASI.replace(" wasi:http/client@0.3.3#send", ""),
            WASI.replace(" wasi:filesystem/types@0.2.12#[method]descriptor.write", ""),
            WASI.replace("kwasm WIT calls sum-p2.wasm", "kwasm WIT calls sum-p2.wasm wasi:sockets/types@0.3.3#[method]udp-socket.send"),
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
