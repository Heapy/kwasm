"""An empty Gradle filter or conversion-only run must not count as coverage."""

import hashlib
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import proposals


def report(native=False):
    modes = ["generated", "stepped", "deterministic"]
    if native:
        modes = [mode + " Native" for mode in modes]
    else:
        modes.append("JVM bytecode")
    output = [f"kwasm {mode} TCK: 2 manifest(s), 70 command(s), 70 passed, 0 failed, "
              "0 excluded, 0 manifest error(s)" for mode in modes]
    if not native:
        output.extend(["kwasm WAT composer: 23 module(s), 70 commands passed",
                       "kwasm JVM bytecode installed 22 functions with 41 entries"])
    return "\n".join(output)


class ProposalTest(unittest.TestCase):
    def test_pins_name_every_checked_suite_and_every_script(self):
        self.assertEqual(proposals.CORPORA.keys(), proposals.COMPOSED.keys())
        for revision, cases in proposals.CORPORA.values():
            self.assertEqual(len(bytes.fromhex(revision)), 20)
            for path, (digest, count) in cases.items():
                self.assertEqual(len(bytes.fromhex(digest)), hashlib.sha256().digest_size)
                self.assertEqual(Path(path).suffix, ".wast")
                self.assertGreater(count, 0)

    def test_both_hosts_require_each_execution_mode_once(self):
        proposal = "compact-import-section"
        for target in ("jvmTest", "macosArm64Test"):
            log = report(target != "jvmTest")
            result = proposals.execution(proposal, target, log)
            self.assertEqual(result["commands"], 70)
            self.assertIn("stepped", result["modes"])
            for bad in ("", report(target == "jvmTest"), log + "\n" + log, log.replace("70 passed", "69 passed", 1),
                        log.replace("stepped", "generated"), log.replace("deterministic", "unused")):
                with self.assertRaises(ValueError):
                    proposals.execution(proposal, target, bad)

    def test_jvm_needs_the_expected_composer_count_and_a_real_entry(self):
        for old, new in (("23 module", "0 module"), ("41 entries", "0 entries"),
                         ("22 functions", "0 functions"), ("JVM bytecode TCK", "VM TCK")):
            with self.assertRaises(ValueError):
                proposals.execution("compact-import-section", "jvmTest", report().replace(old, new))

    def test_table_requires_the_same_revision_and_all_pinned_modes(self):
        with TemporaryDirectory() as tmp:
            reports = Path(tmp)
            for target in ("jvmTest", "macosArm64Test"):
                folder = reports / target
                folder.mkdir()
                for name, (revision, scripts) in proposals.CORPORA.items():
                    count = sum(n for _, n in scripts.values())
                    result = dict(proposal=revision, manifests=len(scripts), commands=count,
                                  modes=["generated", "stepped", "deterministic"])
                    if target == "jvmTest":
                        result["modes"].append("JVM bytecode")
                        result.update(composed=proposals.COMPOSED[name], functions=1, entries=7)
                    if name in proposals.AOT_PROPOSALS:
                        result["modes"].append("Kotlin AOT")
                        result.update(kotlinAot=dict(functions=1, entries=7))
                    (folder / f"{name}.json").write_text(json.dumps(
                        dict(family=name, target=target, revision="a", results=result)))
            hosts = ["jvmTest", "macosArm64Test"]
            rows = list(proposals.coverage_rows(reports, hosts))
            self.assertEqual(len(rows), len(hosts) * len(proposals.CORPORA))
            for invalid in ([], [hosts[0]] * 2, ["typo"]):
                with self.assertRaises(ValueError):
                    list(proposals.coverage_rows(reports, invalid))
            file = reports / hosts[1] / "compact-import-section.json"
            record = json.loads(file.read_text())
            for bad in (dict(record, revision="b"), dict(record, target=hosts[0]),
                        dict(record, results=dict(record["results"], kotlinAot=dict(functions=1, entries=0)))):
                file.write_text(json.dumps(bad))
                with self.assertRaises(ValueError):
                    list(proposals.coverage_rows(reports, hosts))

    def test_aot_evidence_cannot_be_substituted_by_another_mode_or_host(self):
        for target in ("jvmTest", "macosArm64Test"):
            native = target != "jvmTest"
            log = report(native)
            aot = (log.splitlines()[0].replace("generated", "Kotlin AOT") +
                   "\nkwasm Kotlin AOT installed 19 functions with 32 entries")
            result = proposals.execution("compact-import-section", target, log, aot)
            self.assertEqual(result["kotlinAot"], dict(functions=19, entries=32))
            self.assertIn("Kotlin AOT", result["modes"])
            for bad in ("", log, aot.replace("32 entries", "0 entries"), aot.replace("19 functions", "0 functions"),
                        aot.replace("70 passed", "69 passed"), aot + "\n" + aot):
                with self.assertRaises(ValueError):
                    proposals.execution("compact-import-section", target, log + "\n" + aot, bad)

    def test_fallback_only_proposal_must_still_report_real_counts(self):
        row = report().replace("2 manifest", "1 manifest").replace("70", "86").replace("23 module", "0 module")
        row = row.replace("22 functions with 41 entries", "0 functions with 0 entries")
        result = proposals.execution("rounding-mode-control", "jvmTest", row)
        self.assertEqual(result["entries"], 0)
        self.assertNotIn("Kotlin AOT", result["modes"])
        with self.assertRaises(ValueError):
            proposals.execution("rounding-mode-control", "jvmTest", row.replace("0 entries", "1 entries"))

    def test_native_bundle_requires_each_mode_in_a_completed_case(self):
        def case(name, text):
            identifier = "io.heapy.kwasm.tck." + name
            return f"[ RUN      ] {identifier}\n{text}\n[       OK ] {identifier} (12 ms)"

        base = report(native=True).splitlines()
        executed = [case(f"GeneratedSpecCorpusNativeTest.{mode}SpecCorpus", line)
                    for mode, line in zip(("generated", "stepped", "deterministic"), base)]
        aot = base[0].replace("generated", "Kotlin AOT") + "\nkwasm Kotlin AOT installed 22 functions with 39 entries"
        executed.append(case("KotlinAotCorpusTest.kotlinAotExecutesTheSameCommands", aot))
        log = "\n".join(["[==========] Running 4 tests from 2 test cases.", *executed, "[  PASSED  ] 4 tests."])
        name = "compact-import-section"
        self.assertIn("KotlinAotCorpusTest", proposals.native_filter(name))
        self.assertNotIn("KotlinAotCorpusTest", proposals.native_filter("rounding-mode-control"))
        actual = proposals.native_execution(name, "linuxArm64", log)
        self.assertEqual(actual["kotlinAot"]["entries"], 39)
        for bad in (log.replace(" PASSED  ", " FAILED  "), log.replace("39 entries", "0 entries"),
                    log.replace("steppedSpecCorpus", "ignored"), log.replace("kotlinAotExecutes", "unused"),
                    log.replace(base[0], "").replace(base[1], base[0] + "\n" + base[1])):
            with self.assertRaises(ValueError):
                proposals.native_execution(name, "linuxArm64", bad)

    def test_bundle_uses_one_generator_and_a_distinct_test_root_per_profile(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name in ("compact-import-section", "rounding-mode-control"):
                with patch.object(proposals.subprocess, "run") as call, patch.object(proposals, "verify") as verify:
                    proposals.run(name, root, Path(__file__), ["jvmTest", "macosArm64Test"], root, bundle=True)
                args = call.call_args.args[0]
                self.assertIn(f"-Pkwasm.tck.wastDir={root.resolve()}", args)
                self.assertIn("-Pkwasm.tck.kotlinAot=true", args)
                self.assertIn("-Pkwasm.tck.proposalBundle=true", args)
                self.assertIn(f"-Pkwasm.tck.proposal={name}", args)
                self.assertIn("-Pkwasm.validatedStackChecks=true", args)
                self.assertEqual(args.count("*GeneratedSpecCorpus*"), 2)
                compiled = name in proposals.AOT_PROPOSALS
                self.assertEqual(args.count("*KotlinAotCorpus*"), 2 if compiled else 0)
                verify.assert_called_once_with(name, Path("wasm-tck/build/generated/tck") / name,
                                               ["jvmTest", "macosArm64Test"], root, compiled)

    def test_bundle_rejects_stale_suites_and_duplicate_selections(self):
        with TemporaryDirectory() as root:
            with self.assertRaisesRegex(ValueError, "distinct"):
                proposals.stage_bundle(Path(root), ["threads", "threads"])
            # A local fixture lets this test exercise the input check without downloading anything.
            with patch.dict(proposals.CORPORA, local=("1", {"sample.wast": (hashlib.sha256(b"").hexdigest(), 0)})):
                folder = Path(root) / "local"
                folder.mkdir()
                (folder / "sample.wast").write_bytes(b"")
                proposals.stage_bundle(Path(root), ["local"])
                (Path(root) / "stale.wast").write_bytes(b"")
                with self.assertRaisesRegex(ValueError, "dedicated"):
                    proposals.stage_bundle(Path(root), ["local"])

    def test_conversion_rejects_an_extra_manifest_even_if_it_is_empty(self):
        with TemporaryDirectory() as root:
            name = "compact-import-section"
            for rel, (_, count) in proposals.CORPORA[name][1].items():
                file = (Path(root) / rel).with_suffix(".json")
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_text(json.dumps({"commands": [{}] * count}))
            (Path(root) / "extra.json").write_text('{"commands":[]}')
            with self.assertRaises(ValueError):
                proposals.verify(name, Path(root))
