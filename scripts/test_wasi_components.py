import copy
import unittest
from unittest.mock import patch

from wasi_coverage import binding_tests, guest_calls

from wasi_components import Surface, validate_compatibility, kotlin_bindings


class ContractsTest(unittest.TestCase):
    def setUp(self):
        self.example = {
            "packages": [{"name": "wasi:sample@0.3.0", "interfaces": {"sample": 0}}],
            "interfaces": [{
                "types": {"handle": 0},
                "functions": {"f": {"kind": "freestanding", "params": [{"name": "h", "type": 1}],
                                    "result": "u64"}}
            }],
            "types": [{"name": "handle", "kind": "resource", "owner": {"interface": 0}},
                      {"name": None, "kind": {"handle": {"borrow": 0}}}],
        }

    def test_generation_is_deterministic_and_sensitive_to_result(self):
        def generate():
            return kotlin_bindings({"wasi:sample@0.3.0": Surface(self.example)}, "3")
        expected = generate()
        self.assertIn("suspend (ComponentResource) -> Long", expected)
        self.assertEqual(expected, generate())
        self.example["interfaces"][0]["functions"]["f"]["result"] = "bool"
        self.assertNotEqual(expected, generate())

    def test_patch_requires_same_contract(self):
        guest = list(Surface(self.example).interface(0))
        provider = copy.deepcopy(self.example)
        provider["packages"][0]["name"] = "wasi:sample@0.3.3"
        validate_compatibility(guest, Surface(provider).interface(0))
        for kind, result in [("async-freestanding", "u64"), ("freestanding", "u32")]:
            fn = provider["interfaces"][0]["functions"]["f"]
            fn.update(kind=kind, result=result)
            with self.assertRaises(ValueError):
                validate_compatibility(guest, Surface(provider).interface(0))

    def test_ownership_and_version_line_change_are_incompatible(self):
        expected = list(Surface(self.example).interface(0))
        for old, new in [("@0.3.", "@0.2."), ("borrow", "own"), ("#handle", "#file")]:
            with self.assertRaises(ValueError):
                validate_compatibility(expected, [s.replace(old, new) for s in expected])
        with self.assertRaises(ValueError):
            validate_compatibility([], expected)


class CoverageTest(unittest.TestCase):
    def test_each_stable_member_must_be_invoked_by_a_guest(self):
        for version in ("0.2.12", "0.3.3"):
            binding = f"wasi:filesystem/types@{version}"
            method = binding + "#[method]descriptor.readlink-at"
            entry = f"wasi:cli/run@{version}"
            guest = {"probe.wasm": {"imports": [binding], "entry": entry}}
            stable = {method, entry + "#run"}
            line = "kwasm WIT calls probe.wasm"
            with self.assertRaisesRegex(ValueError, "missing WASI guest calls"):
                guest_calls([line], guest, stable, stable)
            guest_calls([f"{line} {method}"], guest, stable, stable)

    def test_mixed_command_does_not_cover_the_other_previews_own_suite(self):
        old = "wasi:cli/run@0.2.12"
        new = "wasi:cli/run@0.3.3"
        streams = "wasi:io/streams@0.2.12"
        write = streams + "#[method]output-stream.write"
        guests = {name: {"imports": [streams], "entry": entry}
                  for name, entry in (("old.wasm", old), ("mixed.wasm", new))}
        stable = {old + "#run", new + "#run", write}
        lines = ["kwasm WIT calls old.wasm", "kwasm WIT calls mixed.wasm " + write]
        with self.assertRaisesRegex(ValueError, "missing WASI guest calls"):
            guest_calls(lines, guests, stable, stable)
        lines[0] += " " + write
        calls = guest_calls(lines, guests, stable, stable)
        self.assertEqual(calls["mixed.wasm"]["imports"], [write])

    def test_require_the_filesystem_call_under_test(self):
        name = "path-link-p2.wasm"
        guest = {name: {"imports": ["wasi:filesystem/types@0.2.0"], "entry": "wasi:cli/run@0.2.0"}}
        link = "wasi:filesystem/types@0.2.12#[method]descriptor.link-at"
        run = "wasi:cli/run@0.2.12#run"
        methods = {link, run}
        line = f"kwasm WIT calls {name}"
        for lines in ([], [line], [line + " " + run], [f"{line} {link} {link}"]):
            with self.assertRaises(ValueError):
                guest_calls(lines, guest, methods, methods)
        self.assertEqual(guest_calls([line + " " + link], guest, methods, methods),
                         {name: dict(entry=run, imports=[link])})

    def test_direct_native_calls_need_completed_tests(self):
        name = "wasi:cli/environment@0.3.3#get-arguments"
        log = "\n".join((
            "[==========] Running 1 test from 1 test case.",
            "kwasm WIT host ignored",
            "[ RUN      ] pkg.CliTest.args",
            f"kwasm WIT host {name}",
            "[       OK ] pkg.CliTest.args (0 ms)",
            "[  PASSED  ] 1 test.",
        ))
        with patch("wasi_coverage.Path.read_text", return_value=log):
            self.assertEqual(binding_tests("linuxArm64", {name}), {name: {"CliTest"}})
            with self.assertRaisesRegex(ValueError, "unregistered host call"):
                binding_tests("linuxX64", set())
        with patch("wasi_coverage.Path.read_text", return_value=log.split("[       OK")[0]):
            with self.assertRaises(ValueError):
                binding_tests("linuxArm64", {name})
