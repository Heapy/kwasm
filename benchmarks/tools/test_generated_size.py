from pathlib import Path
import sys
import unittest
from tempfile import TemporaryDirectory
from zipfile import ZipFile

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "optimizing"))
from generated_size import PACKAGE, payload, publish, selection, text_bytes


class IsolatedRegistryTest(unittest.TestCase):
    def test_selects_all_shards_and_callee_without_another_registry(self):
        with TemporaryDirectory() as work:
            folder = Path(work)
            digest = "a" * 64
            (folder / "Calls.kt").write_text(
                f'package {PACKAGE}\npublic object Calls {{ val id = CompilationId("{digest}", 3, spec) }}')
            for name in ("_Calls_0.kt", "_Calls_1.kt", "_CallsProcedures.kt", "_CallsOther_2.kt", "Other.kt"):
                (folder / name).write_text(name)
            sources = selection(folder, "Calls", digest, True)
            self.assertEqual(set(sources), {"Calls.kt", "_Calls_0.kt", "_Calls_1.kt", "_CallsProcedures.kt", "Registry.kt"})
            self.assertIn(b"enableTerminalExits", sources["Registry.kt"])
            self.assertNotIn(b"enableTerminalExits", selection(folder, "Calls", digest, False)["Registry.kt"])
            with self.assertRaises(ValueError):
                selection(folder, "Calls", "b" * 64, True)

    def test_native_includes_alignment_and_excludes_other_text_and_data(self):
        symbols = (f"0010 t _kfun:{PACKAGE}.run1_0#internal\n0010 t _kfun:{PACKAGE}.alias\n"
                   f"0020 s _kfun:{PACKAGE}.data\n0030 t _kfun:elsewhere.foo\n"
                   f"0048 t _kfun:{PACKAGE}#addCalls_0\n")
        self.assertEqual(text_bytes(symbols + "0050 T _main\n"), 40)
        with self.assertRaises(ValueError):
            text_bytes(symbols)

    def test_report_and_resume_cannot_drop_completed_comparisons(self):
        with TemporaryDirectory() as work:
            table = Path(work) / "registry-sizes.csv"
            rows = [dict(name="Caller", bytes=64), dict(name="Loop", bytes=32)]
            publish(table, rows[:1], False)
            publish(table, rows, False)
            publish(table, rows, True)
            for report in (True, False):
                with self.assertRaises(ValueError):
                    publish(table, rows[1:], report)
                with self.assertRaises(ValueError):
                    publish(table, rows[::-1], report)
            publish(table, rows, True)

    def test_jvm_distinguishes_generated_classes_from_distribution(self):
        with TemporaryDirectory() as work:
            folder = Path(work)
            path = folder / "classes" / PACKAGE.replace(".", "/")
            path.mkdir(parents=True)
            (path / "Calls.class").write_bytes(b"code")
            (path.parent / "Other.class").write_bytes(b"other")
            self.assertEqual((9, 4), payload(folder, "jvm"))
            (folder / "lib").mkdir()
            with ZipFile(folder / "lib/runtime.jar", "w") as archive:
                archive.writestr("io/heapy/kwasm/compiler/KwasmCompiler.class", b"compiler")
            with self.assertRaises(ValueError):
                payload(folder, "jvm")
