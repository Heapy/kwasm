import hashlib
import sys
import unittest
import json
from types import SimpleNamespace
from unittest.mock import patch
from tempfile import TemporaryDirectory
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "optimizing"))
import profiles
from ir_check import aggregate, corpus, manifest
from allocations import probe as allocation_probe, read as allocations
from compare import (bind_artifacts, check_ui, comparator, guest_inputs, paid_work, phases, receipt,
                     resume_point, save_receipt, totals)
from host_samples import native_frames, workload
from tier_coverage import rows


class OptimizingStudyTest(unittest.TestCase):
    def test_ui_proof_checks_order_types_and_uniqueness(self):
        head = "V8 name=scroll bytes=222 result=42 setupNs=11 coldNs=22\n"
        stream = [[1, 21, 33, -1, 9], [2, 14, 11, 0, 10]]
        row = "PLACEMENTS " + json.dumps(stream) + "\n"
        check_ui(head + row, "V8", 222, 42, stream)
        for text in (row + row, "", row.replace("[1,", "[true,"), row.replace("33,", "22,"),
                     "PLACEMENTS " + json.dumps(stream[::-1])):
            with self.assertRaises(ValueError):
                check_ui(head + text, "V8", 222, 42, stream)
        with self.assertRaises(ValueError):
            check_ui(head + row, "V8", 222, 41, stream)

    def test_external_cli_has_no_warm_samples(self):
        head = "CHASM name=cli bytes=55000 result=42 setupNs=43 coldNs=119"
        actual = comparator(head, "cli", 55000, 0, 0)
        self.assertEqual(actual, {"result": 42, "setupNs": 43, "coldNs": 119})
        for text in (head.replace("55000", "1"), head.replace("119", "0"),
                     head + "\nSAMPLE count=1 elapsedNs=154"):
            with self.assertRaises(ValueError):
                comparator(text, "cli", 55000, 0, 0)

    def test_external_trial_must_match_the_selected_host(self):
        head = "V8 name=compile bytes=111 result=42 setupNs=55 coldNs=37\nSAMPLE count=8 elapsedNs=200"
        self.assertEqual(25, comparator(head, "compile", 111, 1, 8, "V8")["warmNs"])
        with self.assertRaises(ValueError):
            comparator(head, "compile", 111, 1, 8)

    def test_external_warm_samples_count_each_operation(self):
        head = "CHASM name=scroll bytes=222 result=133 setupNs=51 coldNs=17"
        text = head + "\nSAMPLE count=2 elapsedNs=8\nSAMPLE count=2 elapsedNs=4"
        self.assertEqual(comparator(text, "scroll", 222, 2, 2)["warmNs"], 3)
        for count, operations in ((1, 2), (2, 1), (2, 0)):
            with self.assertRaises(ValueError):
                comparator(text, "scroll", 222, count, operations)

    def setUp(self):
        self.source = {
            "MODULE": [["kotlin", "a" * 64, "source"]],
            "RESULT": [["44", "44", "8"]],
            "PROFILE": [["a" * 64, "0", "0"]],
            "REGION": [["3/1.0", "Source", "3", "3", "20", "0", "0", "0", "", "match"],
                       ["3/-2.0", "Source", "1", "1", "24", "0", "0", "0", "", "match"]],
            "REFUSAL": [["3/-2.0", "Lowering", "UnsupportedBody", "-2.0.1", "6", "32", "LocalGet"]],
            "CALL": [["3/1.0", "6", "20", "2", "true", "3", "0", "read"],
                     ["3/-2.0", "6", "20", "2", "true", "2", "0", "read"],
                     ["3/-2.0", "6", "20", "2", "false", "1", "0", "read"]],
        }
        self.fast = {"RESULT": [["44", "20", "8"]], "REGION": [
            ["3/1.0", "Register", "1", "1", "20", "0", "0", "0", "5=1", "match"]]}
        self.sampling = {"SAMPLES": [["8", "0", "5", "8"]], "CPU": [
            ["3/1.0", "7", "8", "match"], ["3/-2.0", "1", "1", "match"]]}

    def test_sibling_paths_and_instances_remain_distinct(self):
        self.assertEqual("8", profiles.check_run(self.source, "kotlin", "a" * 64, "source"))
        left, right = profiles.join(self.source, self.fast, self.sampling, 2)
        self.assertEqual(["3/1.0", "match", "3", "3", "20"], left[:5])
        self.assertEqual(20, left[15])
        self.assertEqual("LocalGet", right[-1])
        self.assertEqual(0, right[15])
        self.assertEqual([1, 2, 2], [r[-1] for r in profiles.targets(self.source, 2)])

    def test_overflow_changed_input_and_overlapping_fuel_stop_publication(self):
        for key, index, value in (("PROFILE", 1, "1"), ("MODULE", 1, "b" * 64), ("RESULT", 0, "40")):
            row = self.source[key][0]
            before, row[index] = row[index], value
            with self.assertRaises(ValueError):
                profiles.check_run(self.source, "kotlin", "a" * 64, "source")
            row[index] = before
        self.fast["RESULT"][0][0] = "45"
        with self.assertRaises(ValueError):
            list(profiles.join(self.source, self.fast, self.sampling, 2))

    def test_timing_resume_cannot_backfill_a_gap_or_start_from_reordered_receipts(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            def record(r, name, stamp):
                (root / f"{r}-{name}.log").touch()
                (root / f"{r}-{name}.json").write_text(json.dumps({"startedNs": stamp}))

            names = ["original", "vm"]
            record(0, "original", 1)
            resume_point(root, names, 4)
            record(1, "vm", 3)
            with self.assertRaisesRegex(ValueError, "earlier trial"):
                resume_point(root, names, 4)
            record(0, "vm", 3)
            with self.assertRaisesRegex(ValueError, "ordered"):
                resume_point(root, names, 4)
            record(0, "vm", 2)
            resume_point(root, names, 4)
            (root / "1-original.log").touch()
            with self.assertRaisesRegex(ValueError, "incomplete"):
                resume_point(root, names, 4)

    def test_resumed_pairs_reject_new_binaries_classpaths_and_reordered_policies(self):
        with TemporaryDirectory() as d:
            root = Path(d)
            host, jars, code = root / "host", root / "lib", root / "classes"
            jars.mkdir()
            code.mkdir()
            host.write_bytes(b"native")
            jar, main = jars / "test.jar", code / "Main.class"
            jar.write_bytes(b"library")
            main.write_bytes(b"jvm")
            arms = dict(vm=[str(host)], selected=["java", "-cp", f"{code}:{jars}/*", "Main"])
            def bind(commands, report=False):
                bind_artifacts(root, commands, ["plugin"], "abc", {"graph": "123"}, ["vm"], True, report)
            bind(arms)
            bind(arms)
            for report in (False, True):
                with self.assertRaises(ValueError):
                    bind(dict(reversed(arms.items())), report)
            for file in (host, jar, main):
                initial = file.read_bytes()
                file.write_bytes(initial + b"!")
                with self.assertRaises(ValueError):
                    bind(arms)
                bind(arms, report=True)
                file.write_bytes(initial)

    def test_existing_logs_are_checked_before_reusing_process_metrics(self):
        with TemporaryDirectory() as d:
            meta = Path(d) / "0-vm.json"
            save_receipt(meta, ["run"], "abc", {"labels": "12"}, "result", metrics={"rss": 10})
            valid = receipt(meta, ["run"], "abc", {"labels": "12"}, "result", True)
            self.assertEqual(valid["metrics"]["rss"], 10)
            for cmd, digest, labels, output in [("run", "abc", "13", "result"), ("run", "bbb", "12", "result"),
                                                 ("run", "abc", "12", "other"), ("rerun", "abc", "12", "result")]:
                with self.assertRaises(ValueError):
                    receipt(meta, [cmd], digest, {"labels": labels}, output, True)
            meta.write_text(json.dumps(dict(command=["run"], sha256="abc")))
            receipt(meta, ["run"], "abc", {}, "result", False)
            with self.assertRaises(ValueError):
                receipt(meta, ["run"], "abc", {}, "result", True)

    def test_metered_trial_requires_paid_work_on_the_planned_path(self):
        vm = "BREAKDOWN source=45 compiled=0 kernels=0 entries=0 exits=0"
        hit = "BREAKDOWN source=45 compiled=4 kernels=0 entries=2 exits=2"
        self.assertEqual(4, paid_work(hit, "kotlin", "take-17", 45)["compiled"])
        for policy in ("vm", "extensions", "extensions-all"):
            for failure in (hit, vm.replace("entries=0", "entries=1")):
                with self.assertRaises(ValueError):
                    paid_work(failure, "kotlin", policy, 45)
        for policy in ("recursive", "recursive+once", "recursive+backedge"):
            self.assertEqual(4, paid_work(hit, "fib", policy, 45)["compiled"])
            with self.assertRaises(ValueError):
                paid_work(vm, "fib", policy, 45)
        self.assertEqual(0, paid_work(vm, "kotlin-echo", "take-17", 45)["compiled"])
        for text, mode, fuel in ((vm, "take-17", 45), (vm, "fixed-aot", 45), (hit, "vm", 45),
                                 (vm, "outer-reg", 45), (vm, "outer-shared", 45),
                                 (hit, "take-17", 46), (hit.replace("exits=2", "exits=4"), "take-17", 45)):
            with self.assertRaises(ValueError):
                paid_work(text, "kotlin", mode, fuel)

    def test_fresh_store_and_cumulative_latency_require_the_same_first_call(self):
        timing = phases("PHASES linkNs=100 firstNs=90 nextNs=60", "kotlin", 1)
        self.assertEqual((190, 60), (timing["reusedFirstNs"], timing["reusedNextNs"]))
        self.assertEqual(4, phases("PHASES firstImportNs=64", "scroll", 16)["firstImportNs"])
        trace = "TOTAL calls=1 elapsedNs=190\nTOTAL calls=2 elapsedNs=250"
        self.assertEqual(250, totals(trace, [1, 2], 190)["total2Ns"])
        for calls, start in (([1], 190), ([1, 2], 191), ([1, 2, 4], 190)):
            with self.assertRaises(ValueError):
                totals(trace, calls, start)

    def test_allocations_reject_unpaid_regions_wrong_hosts_and_result_drift(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            binary = root / "host"
            binary.write_bytes(b"first build")
            case, policy = "coremark", "fixed-aot"
            (root / "coremark.wasm").write_bytes(b"guest")
            _, digest, inputs = guest_inputs(root, case)
            args = SimpleNamespace(inputs=root, output=root / "trials", coverage=root / "proofs",
                                   resume=True, report=False, samples=1, rounds=1, policies=[policy])
            folder = args.coverage / "native" / case
            folder.mkdir(parents=True)
            cmd = [str(binary), policy]
            bind_artifacts(folder, {policy: cmd}, [case], digest, inputs, [policy], False)

            def proof(work):
                log = folder / f"coverage-{policy}.log"
                text = (f"STUDY name={case} hash={digest} result=42 decodeNs=1 linkNs=2 coldNs=3\n"
                        f"BREAKDOWN source=55 compiled={work} kernels=0 entries={int(work > 0)} exits=0\n")
                log.write_text(text)
                save_receipt(log.with_suffix(".json"), cmd + [case, "0", "0", "1", "breakdown"], digest, inputs, text)

            def trial():
                return list(allocation_probe(args, "native", case, digest, inputs, []))

            def execute(cmd, stdout, **options):
                stdout.write("ALLOC\t0\t1\t42\t0\t20\nHEAP\t0\n")

            with patch("allocations.command", return_value=[str(binary)]), \
                    patch("allocations.subprocess.run", side_effect=execute) as launch:
                proof(0)
                with self.assertRaisesRegex(ValueError, "no paid compiled work"):
                    trial()
                proof(12)
                first = trial()
                self.assertEqual(first, trial())
                args.output = root / "changed"
                binary.write_bytes(b"another build")
                with self.assertRaisesRegex(ValueError, "different host"):
                    trial()
                launch.assert_called_once()
                binary.write_bytes(b"first build")
                args.output = root / "drift"
                launch.side_effect = lambda cmd, stdout, **opts: stdout.write("ALLOC\t0\t1\t41\t0\t20\nHEAP\t0\n")
                with self.assertRaisesRegex(ValueError, "result differs from coverage"):
                    trial()

    def test_allocation_receipts_bind_guest_workload_arm_order_and_host(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            binary = root / "host"
            binary.write_bytes(b"first build")
            for f in ("plugin.wasm", "graph.bin", "labels.bin"):
                (root / f).write_bytes(f.encode())
            args = SimpleNamespace(inputs=root, output=root / "trials", resume=False, report=False,
                                   samples=2, rounds=2, policies=["vm", "indexed"], coverage=None)
            capture = []

            def execute(cmd, stdout, **options):
                stdout.write("ALLOC\t0\t1\t42\t1\t17\nALLOC\t0\t1\t42\t1\tnull\nHEAP\t32\n")

            def trial():
                _, guest, auxiliary = guest_inputs(root, "plugin")
                capture.clear()
                return list(allocation_probe(args, "native", "plugin", guest, auxiliary, capture))

            with patch("allocations.command", return_value=[str(binary)]), \
                    patch("allocations.subprocess.run", side_effect=execute) as launch:
                summary = trial()
                self.assertEqual(len(capture), 4)
                self.assertEqual(capture[0][2:5], [hashlib.sha256(f.encode()).hexdigest()
                                                  for f in ("plugin.wasm", "graph.bin", "labels.bin")])
                self.assertEqual(capture[0][-5:], [1, 1, 16, "42", 32])
                self.assertEqual(summary[0][-7:], [2, 4, 2, 16, 16, 16, 32])
                args.resume = True
                self.assertEqual(summary, trial())
                args.policies.reverse()
                with self.assertRaises(ValueError):
                    trial()
                args.policies.reverse()
                for path in (binary, root / "plugin.wasm", root / "graph.bin", root / "labels.bin"):
                    original = path.read_bytes()
                    path.write_bytes(b"changed")
                    with self.assertRaises(ValueError):
                        trial()
                    path.write_bytes(original)
                args.report, args.resume = True, False
                self.assertEqual(summary, trial())
                log = args.output / "native/plugin/0-vm.log"
                log.write_text(log.read_text().replace("17", "19"))
                with self.assertRaises(ValueError):
                    trial()
                self.assertEqual(launch.call_count, 4)

    def test_lost_gc_epoch_does_not_count_as_zero_or_hide_live_roots(self):
        trace = "ALLOC\t16\t8\t112\t1\t17\nALLOC\t16\t8\t112\t1\tnull\nHEAP\t0"
        _, values, lost, _ = allocations(trace, [16], 8, 2)
        self.assertEqual([2], values[16])
        self.assertEqual(1, lost[16])
        with self.assertRaises(ValueError):
            allocations(trace[:-1] + "1", [16], 8, 2)
        with self.assertRaises(ValueError):
            allocations(trace, [16], 8, 3)

    def test_ir_selection_includes_valid_start_failures_and_checks_order_and_identity(self):
        with TemporaryDirectory() as folder:
            root = Path(folder)
            types = ["module", "assert_malformed", "assert_uninstantiable", "assert_invalid", "module_definition"]
            commands = [dict(type=kind, filename=f"{i}.wasm") for i, kind in enumerate(types)]
            for i in (0, 2, 4):
                (root / f"{i}.wasm").write_bytes(bytes([i]))
            (root / "scripts.json").write_text(json.dumps(dict(commands=commands)))
            inputs = corpus(root)
            self.assertEqual(types[::2], [name for name, _ in inputs])
            digest = manifest(inputs)
            log = [f"{i}.wasm functions=1 bodies=1 maps=2 graphs=1 plans=0 managed=1 managedRows=1 managedCalls=0 terminalPlans=0 terminalFlows=0"
                   for i in (0, 2, 4)]
            self.assertEqual(3, len(list(aggregate(inputs, log))))
            with self.assertRaises(ValueError):
                list(aggregate(inputs, log[::-1]))
            (root / "0.wasm").write_bytes(b"other")
            self.assertNotEqual(digest, manifest(inputs))

    def test_host_samples_require_the_same_guest_window_and_actual_tier(self):
        digest = hashlib.sha256(b"wasm").hexdigest()
        text = f"STUDY name=kotlin bytes=4 hash={digest} compiledEntries=3\nSAMPLE count=5 elapsedNs=14000000000"
        self.assertEqual(workload(text, "kotlin", b"wasm", "fixed-class", 8), digest)
        for log, guest, mode in ((text, b"else", "fixed-class"), (text, b"wasm", "vm"),
                                  (text.replace("Entries=3", "Entries=0"), b"wasm", "fixed-class"),
                                  (text.replace("1400", "1399"), b"wasm", "fixed-class")):
            with self.assertRaises(ValueError):
                workload(log, "kotlin", guest, mode, 8)

    def test_native_samples_exclude_workers_and_collapse_recursion(self):
        data = """Call graph:
    14 Thread_123   DispatchQueue_1: com.apple.main-thread  (serial)
    + 14 run  (in sample)
    +   8 run  (in sample)
    +     6 f  (in sample)
    +   2 f  (in sample)
    14 Thread_124: GC
    + 14 sleep  (in libsystem)
"""
        result = native_frames(data)
        self.assertEqual(14, result["total"])
        self.assertEqual({"run": 14, "f": 8}, dict(result["inclusive"]))
        self.assertEqual({"run": 6, "f": 8}, dict(result["self"]))
        with self.assertRaises(ValueError):
            native_frames(data.replace("14 run", "12 run"))

    def test_disabled_optimization_incomplete_exits_or_different_fuel_fail_coverage(self):
        observed, = rows(self.fast, self.source, "Register")
        self.assertEqual("20", observed[4])
        with self.assertRaises(ValueError):
            rows(self.fast, self.source, "Indexed")
        self.fast["REGION"][0][2] = "2"
        with self.assertRaises(ValueError):
            rows(self.fast, self.source, "Register")
        self.fast["REGION"][0][7] = "1"
        self.fast["RESULT"][0][0] = "43"
        with self.assertRaises(ValueError):
            rows(self.fast, self.source, "Register")
