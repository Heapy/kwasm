"""Cross-host checks for actual execution, local source identity and cold restore."""

import json
from pathlib import Path
import tempfile
import unittest

from pinned_matrix import IMAGES, matrix
from pinned_wasm import SERVICE_IMAGES, source_digest


class PinnedMatrixTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.targets = ("jvmTest", "linuxX64")

    def populate(self):
        for target in self.targets:
            backend = dict(functions=12, entries=16, managed=5)
            compiled = {"Kotlin AOT": backend, "Managed register": backend}
            if target == "jvmTest":
                compiled.update({"JVM bytecode": dict(functions=13, entries=11),
                                 "JVM JIT": dict(armed=18, loaded=4, entries=2, refusals=12)})
            calls = dict(sha256="b" * 64, before=9000, after=8100, calls=14, imports="c" * 64, final="d" * 64)
            images = {name: dict(size=33, sha256="a" * 64) for name in IMAGES}
            folder = self.root / target
            folder.mkdir()
            for family, results in {
                "core": dict(manifests=258, commands=65199, opcodes=497, compiled=compiled),
                "wasi-0.1": dict(summary="kwasm official WASI Preview 1: 72 fixture(s), 72 passed, 0 failed, 0 excluded"),
                "wasi-0.2": dict(executions=["a"]), "wasi-0.3": dict(executions=["b"]),
                "wit-link": ["world"], "wit-calls": {"a": ["x"], "b": []}, "compatibility": ["passed"],
                "snapshots": dict(mode="restored", files=images),
                "http-transfer": {guest: calls for guest in SERVICE_IMAGES.values()},
            }.items():
                (folder / f"{family}.json").write_text(json.dumps(
                    dict(target=target, revision="a", family=family, results=results)))

    def test_require_matched_runs_and_restored_images(self):
        self.populate()
        data = matrix(self.root, self.targets)
        jvm, native = data["hosts"]
        self.assertEqual(2, jvm["jitEntries"])
        self.assertEqual(5, native["registerManaged"])
        self.assertIsNone(native["jitEntries"])
        self.assertEqual(16, len(data["snapshots"]))
        self.assertEqual(2, len(data["after-restore"]))
        with self.assertRaises(ValueError):
            matrix(self.root, ["jvmTest", "jvmTest"])
        for name, old, new in (
                ("core", '"revision": "a"', '"revision": "b"'), ("core", "65199", "65198"),
                ("core", '"managed": 5', '"managed": 17'), ("core", '"entries": 2', '"entries": 0'),
                ("core", '"target": "jvmTest"', '"target": "linuxX64"'),
                ("wit-calls", '"x"', '"y"'), ("snapshots", "33", "34"),
                ("snapshots", "restored", "produced"), ("http-transfer", "8100", "8000")):
            with self.subTest(field=old):
                path = self.root / "jvmTest" / f"{name}.json"
                saved = path.read_text()
                self.assertIn(old, saved)
                path.write_text(saved.replace(old, new))
                with self.assertRaises(ValueError):
                    matrix(self.root, self.targets)
                path.write_text(saved)

    def test_reject_identical_incomplete_snapshots(self):
        self.populate()
        for target in self.targets:
            path = self.root / target / "snapshots.json"
            record = json.loads(path.read_bytes())
            del record["results"]["files"]["segment.bin"]
            path.write_text(json.dumps(record))
        with self.assertRaisesRegex(ValueError, "externally restored"):
            matrix(self.root, self.targets)

    def test_local_identity_includes_untracked_sources_and_paths_but_skips_output(self):
        root = self.root
        code = root / "wasm-core/src/main.kt"
        code.parent.mkdir(parents=True)
        code.write_text("before")
        first = source_digest(root)
        build = root / "wasm-core/build"
        build.mkdir()
        (build / "main.kt").write_text("generated")
        self.assertEqual(first, source_digest(root))
        code.write_text("after")
        second = source_digest(root)
        self.assertNotEqual(first, second)
        code.rename(root / "wasm-core/test.kt")
        self.assertNotEqual(second, source_digest(root))
        self.assertNotEqual(first, source_digest(root))
