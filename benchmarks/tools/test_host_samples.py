import json
from pathlib import Path
import sys
import tempfile
import unittest
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "optimizing"))
import host_samples as profiles
from fixed_samples import check_lines, reconcile, split_entries


def markers():
    return dict(marks={"STUDY": [10_000_000_000, 510_000_000_000],
                       "SAMPLE": [24_000_000_000, 524_000_000_000]}, elapsedNs=14_000_000_000)


class HostSampleTest(unittest.TestCase):
    def test_first_export_and_warmed_work_exclude_preparation(self):
        capture = "STUDY name=kotlin hash=abc result=21 bytes=10 compiledEntries=12\n"
        proof = capture + "BREAKDOWN source=100 compiled=77 kernels=0 entries=11 exits=0\n"
        self.assertEqual(dict(result=21, prepareEntries=1, firstEntries=11, warmEntries=8, firstPaid=77, firstSource=100),
                         split_entries(capture, proof, "abc", "kotlin", "fixed-class", 8))
        for changed, warm in [(proof.replace("result=21", "result=20"), 8), (proof.replace("entries=11", "entries=13"), 8),
                              (proof.replace("exits=0", "exits=1"), 8), (proof, 0), (proof, -1)]:
            with self.assertRaises(ValueError):
                split_entries(capture, changed, "abc", "kotlin", "fixed-class", warm)
        vm = capture + "BREAKDOWN source=100 compiled=0 kernels=0 entries=0 exits=0\n"
        with self.assertRaises(ValueError):
            split_entries(capture, vm, "abc", "kotlin", "vm", 0)

    def test_fixed_generators_and_both_hosts_require_the_same_work(self):
        rows = []
        for host in ("jvm", "native"):
            for policy in ("vm", "folded", "fixed-aot", "fixed-class"):
                if policy == "fixed-class" and host == "native":
                    continue
                enabled = int(policy.startswith("fixed-"))
                rows.append(dict(host=host, case="kotlin", sha256="abc", policy=policy, result=21,
                                 firstSource=100, warmSource=90, firstEntries=enabled * 11, prepareEntries=enabled,
                                 warmEntries=enabled * 8, firstPaid=enabled * 77, warmPaid=enabled * 66))
        reconcile(rows)
        for partial in [[], rows[:-1], rows + [rows[-1]]]:
            with self.assertRaises(ValueError):
                reconcile(partial)
        for field in ("result", "prepareEntries", "firstPaid", "warmEntries", "warmPaid", "warmSource"):
            with self.assertRaises(ValueError):
                reconcile([*rows[:-1], {**rows[-1], field: 99}])

    def test_jfr_buckets_partition_the_sampled_stacks(self):
        rows = [dict(host="jvm", case="kotlin", policy="vm", samples=8)]
        a = dict(case="kotlin", policy="vm", category="numeric", samples=4, total=8, pct="50")
        b = dict(a, category="guest-call")
        check_lines(rows, [a, b])
        for bad in ([a], [a, a], [a, dict(b, samples=5)], [a, dict(b, policy="folded")]):
            with self.assertRaises(ValueError):
                check_lines(rows, bad)

    def test_jfr_excludes_startup_other_threads_and_delayed_shutdown(self):
        def event(second, name, thread="main"):
            frame = {"lineNumber": 57, "method": {"type": {"name": "Owner"}, "name": name}}
            return {"values": {"sampledThread": {"javaName": thread}, "stackTrace": {"frames": [frame]},
                               "startTime": f"1970-01-01T00:00:{second:02d}Z"}}
        events = [event(8, "before"), event(14, "warmup"), event(15, "first"),
                  event(17, "background", "JIT"), event(22, "last"), event(23, "late"), event(44, "shutdown")]
        visits = []
        with patch.object(profiles.subprocess, "check_output", return_value=json.dumps({"recording": {"events": events}})):
            result = profiles.hot_frames("jfr", Path("test.jfr"), 8, lambda n, l: visits.append((n, l)), markers())
        self.assertEqual(2, result["total"])
        self.assertEqual([(["Owner.first"], [57]), (["Owner.last"], [57])], visits)

    def test_marker_window_fails_closed_on_clock_jump_and_short_observation(self):
        info = markers()
        self.assertEqual(profiles.recording_end(info, 8), 23)
        info["marks"]["SAMPLE"] = [34_000_000_000, 534_000_000_000]
        self.assertEqual(profiles.recording_end(info, 8), 23)
        info["marks"]["SAMPLE"] = [34_000_000_000, 524_000_000_000]
        with self.assertRaisesRegex(ValueError, "clock"):
            profiles.recording_end(info, 8)
        info["marks"]["SAMPLE"] = [19_000_000_000, 519_000_000_000]
        with self.assertRaisesRegex(ValueError, "interval"):
            profiles.recording_end(info, 8)

    def test_resume_only_reuses_verified_plugin_input_and_same_command(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            args = SimpleNamespace(java="java", inputs=root, output=root / "record", build=root, policy="vm",
                                   seconds=8, report=False, resume=True)
            out = args.output / "jvm/plugin"
            for name in ("plugin.wasm", "graph.bin", "labels.bin", "stage/classes/main", "stage/lib/main.jar"):
                file = root / name
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_bytes(name.encode())

            def launch(*args, **kwargs):
                (out / "vm.jfr").write_bytes(b"recording")
                child = MagicMock()
                child.__enter__.return_value = SimpleNamespace(
                    stdout=["STUDY name=plugin\n", "SAMPLE count=4 elapsedNs=14000000000\n"], wait=lambda: 0,
                )
                return child

            with patch.object(profiles.subprocess, "Popen", side_effect=launch) as popen:
                profiles.sample(args, "plugin", "jvm")
                profiles.sample(args, "plugin", "jvm")
                args.java = "other"
                with self.assertRaisesRegex(ValueError, "changed inputs"):
                    profiles.sample(args, "plugin", "jvm")
                args.java = "java"
                (root / "graph.bin").write_bytes(b"changed")
                with self.assertRaisesRegex(ValueError, "changed inputs"):
                    profiles.sample(args, "plugin", "jvm")
                (out / "profile.json").unlink()
                with self.assertRaisesRegex(ValueError, "missing capture"):
                    profiles.sample(args, "plugin", "jvm")
                popen.assert_called_once()

    def test_classification_rejects_replaced_driver_runtime_or_recording(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            recording = root / "vm.jfr"
            log = root / "vm.log"
            files = [root / "stage/classes/Driver.class", root / "stage/lib/core.jar", log, recording]
            for file in files:
                file.parent.mkdir(exist_ok=True, parents=True)
                file.write_bytes(b"measured")

            def read(policy="vm"):
                return profiles.checked_profile(recording, policy, "kotlin", 8, profiles.jvm_artifacts(root))

            self.assertIsNone(read())
            info = dict(markers(), policy="vm", case="kotlin", seconds=8, artifacts=profiles.jvm_artifacts(root),
                        recording=profiles.digest_file(recording), log=profiles.digest_file(log))
            (root / "profile.json").write_text(json.dumps(info))
            self.assertEqual(info, read())
            with self.assertRaises(ValueError):
                read("folded")
            for file in files:
                file.write_bytes(b"different")
                with self.assertRaises(ValueError):
                    read()
                file.write_bytes(b"measured")
