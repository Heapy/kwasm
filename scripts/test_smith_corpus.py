import hashlib
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from generate_smith_corpus import PROFILES, generate, seed_bytes


class SmithCorpusTest(unittest.TestCase):
    def test_seed_stream_is_compatible_and_reproducible(self):
        seed = "kwasm-wasm-smith-v1"
        expected = {
            0: "146dae099bee2c1c5a19dd68068a5fbdcce40206a34bd4a33c378c3a20bb648d",
            127: "b10fe6fe5256c98f8c7fe5bbd8ba64b3a8945a3d9378eeec27ef6b6a53e1fc3e",
        }
        for index, digest in expected.items():
            original = seed_bytes(seed, index, PROFILES["fuzz-corpus"])
            extended = seed_bytes(seed, index, PROFILES["extended-corpus"])
            self.assertEqual(hashlib.sha256(original).hexdigest(), digest)
            self.assertEqual(len(extended), 4096)
            self.assertEqual(extended[:256], original)
        self.assertEqual(
            hashlib.sha256(seed_bytes(seed, 127, 128)).hexdigest(),
            "606e8c55ce1a1399a37b699bae71a2ed9218fea3b7a397bc334d1ce25bf8349a",
        )

    def test_preflight_validates_both_profiles_before_generation(self):
        with TemporaryDirectory() as output:
            root = Path(output)
            for count in (0, -1, 513):
                with self.assertRaisesRegex(ValueError, "module count"):
                    generate(root / "unused", root, "seed", count)
            stale = root / "extended-corpus" / "old.wasm"
            stale.parent.mkdir()
            stale.write_bytes(b"old")
            with self.assertRaisesRegex(ValueError, "existing modules"):
                generate(root / "unused", root, "seed", 3)
            self.assertEqual(stale.read_bytes(), b"old")
            self.assertFalse((root / "fuzz-corpus").exists())
