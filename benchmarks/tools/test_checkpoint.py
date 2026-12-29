"""Check both sides of a persisted function and the separation between proofs and timings."""

from contextlib import redirect_stdout
import hashlib
from io import StringIO
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "optimizing"))
import checkpoint
from verify_trials import verify_checkpoint


class CheckpointStudyTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        root = Path(work.name)
        self.args = SimpleNamespace(inputs=root, output=root / "results", hosts=["native"], original=root,
                                    policies=["vm", "park-shared"], cut=3, rounds=4, java="java",
                                    build=root / "timed", coverage_build=root / "observed",
                                    resume=True, report=False, coverage_only=False)
        for file in ("native", "timed", "observed", "kotlin.wasm"):
            (root / file).write_text(file)
        self.digest = hashlib.sha256(b"kotlin.wasm").hexdigest()
        self.hit = 1
        self.timed_hit = 0

    def execute(self, cmd, path, env):
        proof = path.name.startswith("proof-")
        hits = (self.hit if proof else self.timed_hit) if "park-shared" in cmd else 0
        text = f"LINK hash={self.digest} setupNs=7\n"
        if "park" in cmd:
            text += f"PARK pauseNs=11 captureNs=13 sameStoreNs=17 bytes=2 entries={hits} result=4 fuel=5\n"
            text += "PREFIX 12.\n"
        else:
            text += f"CONTINUE restoreNs=19 resumeNs=23 entries={hits} fuel=5\n"
        text += "SUFFIX 34.\n"
        if path.name == "capture.log":
            text += "1234\n"
        path.write_text(text)
        return text, dict(rss=2, process=56, processCpuNs=55, instructions=4)

    def collect(self):
        observations, proof = [], []
        with patch.object(checkpoint, "execute", self.execute), redirect_stdout(StringIO()), \
                patch.object(checkpoint, "command", lambda args, host: [str(args.build)]), \
                patch.object(checkpoint.process_receipts, "launch_load", return_value=2.5):
            result = list(checkpoint.run(self.args, observations, proof))
        return result, observations, proof

    def test_only_a_separate_probe_enters_with_counters_and_replay_runs_no_guest(self):
        self.args.coverage_only = True
        results, data, proof = self.collect()
        self.assertFalse(results or data)
        self.assertEqual([0, 1, 0, 1], [r["entries"] for r in proof])
        self.args.coverage_only = False
        results, data, repeated = self.collect()
        self.assertEqual(proof, repeated)
        self.assertEqual(24, len(data))
        self.assertEqual({0}, {r["entries"] for r in data})
        self.assertEqual({31, 49}, {r["totalNs"] for r in data})
        self.assertEqual({1}, {r[8] for r in results if r[6] == "park-shared"})
        self.args.report = True
        self.execute = lambda *args: self.fail("launched a timed process while reading receipts")
        self.assertEqual((results, data, proof), self.collect())
        path = self.args.output / "native-continue-1-park-shared.log"
        path.write_text(path.read_text().replace("fuel=5", "fuel=6"))
        with self.assertRaisesRegex(ValueError, "changed measured output"):
            self.collect()

    def test_missed_probe_stops_before_timing(self):
        self.hit = 0
        with self.assertRaisesRegex(ValueError, "invalid coverage"):
            self.collect()
        self.assertFalse(list(self.args.output.glob("native-*.log")))

    def test_live_counters_fail_the_timed_run(self):
        self.timed_hit = 1
        with self.assertRaisesRegex(ValueError, "invalid coverage"):
            self.collect()

    def test_new_build_and_changed_capture_cannot_resume(self):
        self.args.coverage_only = True
        self.collect()
        image = self.args.output / "park.bin"
        image.write_bytes(b"00")
        with self.assertRaisesRegex(ValueError, "changed reference image"):
            self.collect()
        self.args.coverage_build.write_text("changed")
        with self.assertRaisesRegex(ValueError, "changed settings"):
            self.collect()

    def test_archive_requires_both_phases_and_a_proof_for_each_muted_arm(self):
        results, data, proof = self.collect()
        headers = "host sha256 image bytes cut phase policy reference entries pairs metric median pct low high".split()
        summaries = [dict(zip(headers, row)) for row in results]
        verify_checkpoint(data, summaries, proof)
        for key in ("image", "cut", "sha256", "fuel", "bytes", "totalNs", "entries", "position"):
            changed = [dict(data[0], **{key: "999"}), *data[1:]]
            with self.subTest(key=key), self.assertRaises(ValueError):
                verify_checkpoint(changed, summaries, proof)
        with self.assertRaisesRegex(ValueError, "missing checkpoint proof"):
            verify_checkpoint(data, summaries, proof[:-1])
        with self.assertRaisesRegex(ValueError, "execution tier"):
            verify_checkpoint(data, summaries, [*proof[:-1], dict(proof[-1], entries=0)])
        with self.assertRaisesRegex(ValueError, "missing phase"):
            verify_checkpoint([row for row in data if row["group"] == "park"],
                              [row for row in summaries if row["phase"] == "park"],
                              [row for row in proof if row["phase"] == "park"])

    def test_receiver_needs_matching_balance_and_both_streams(self):
        text = (f"LINK hash={self.digest} setupNs=7\n"
                "CONTINUE restoreNs=2 resumeNs=3 entries=0 fuel=5\nSUFFIX 34.ab\n")
        for control in ((6, (b"4", b"\xab")), (5, (b"4", b"")), (5, (b"5", b"\xab"))):
            with self.assertRaisesRegex(ValueError, "continuation changed"):
                checkpoint.parse(text, self.digest, "continue", "vm", control)
