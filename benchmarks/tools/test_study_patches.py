"""Keep the isolated measurement builds reproducible against the current runtime."""
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
import unittest

PROJECT = Path(__file__).resolve().parents[2]


class StudyPatchTests(unittest.TestCase):
    def check_build(self, *steps):
        with TemporaryDirectory() as work:
            for step in steps:
                patch = (PROJECT / "benchmarks" / f"{step}.patch").read_bytes()
                for line in patch.decode().splitlines():
                    if line.startswith("--- a/"):
                        source = Path(line[6:])
                        dest = Path(work) / source
                        if not dest.exists():
                            dest.parent.mkdir(parents=True, exist_ok=True)
                            shutil.copyfile(PROJECT / source, dest)
                subprocess.run(["git", "apply", "--no-index", "-"], cwd=work, input=patch, check=True)

    def test_isolated_jit_cost(self):
        self.check_build("module-study/jit-cost")

    def test_bounded_jit_refusals(self):
        self.check_build("module-study/retry", "optimizing/counters")

    def test_parallel_after_unwind(self):
        self.check_build("threads/unwind", "threads/parallel")

    def test_observed_dispatch(self):
        self.check_build("compiler-plugin/continuation", "compiler-plugin/continuation-observe")

    def test_counter_free_dispatch(self):
        self.check_build("compiler-plugin/continuation", "optimizing/counters")

    def test_counter_free_decoded_operands(self):
        self.check_build("optimizing/counters", "optimizing/decoded")


if __name__ == "__main__":
    unittest.main()
