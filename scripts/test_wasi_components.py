import copy
import unittest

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
