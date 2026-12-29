import hashlib
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "module-study"))
import archive_check
import build_cost
import collate
import delivery
import guests
import lifetime
import inspect_jvm
import jit_cost
import matrix
import measure
import observations
import publish
import recovery
import retry
import single
import stage


class ModuleStudyTest(unittest.TestCase):
    def test_load_guard_waits_before_launch_and_never_resamples_saved_trials(self):
        receipts = measure.process_receipts
        with tempfile.TemporaryDirectory() as folder, patch.dict(os.environ, KWASM_STUDY_MAX_LOAD="10"):
            log = Path(folder) / "first.log"
            def child(command, path, env):
                path.write_text("finished")
                return "finished", {"process": 11}
            with patch.object(os, "getloadavg", side_effect=[(19, 0, 0), (10, 0, 0)]) as readings, \
                    patch.object(receipts.time, "sleep") as hold:
                self.assertEqual(receipts.run(child, ["host"], log, {}), ("finished", {"process": 11}))
                self.assertEqual(receipts.read(log, "finished")["load"], 10)
                self.assertEqual(receipts.run(None, ["host"], log, {}), ("finished", {"process": 11}))
                self.assertEqual(readings.call_count, 2)
                hold.assert_called_once_with(5)
            with patch.object(os, "getloadavg", side_effect=OSError):
                with self.assertRaises(RuntimeError):
                    receipts.launch_load()
                del os.environ["KWASM_STUDY_MAX_LOAD"]
                self.assertIsNone(receipts.launch_load())
            for value in ("0", "nan", "-1", "inf"):
                os.environ["KWASM_STUDY_MAX_LOAD"] = value
                with self.assertRaises(ValueError):
                    receipts.launch_load()

    def test_original_compiler_has_no_request_callbacks_and_matches_work(self):
        part = ("BREAKDOWN source=40 compiled=15 entries=2 exits=1 kernels=0\n"
                "REGISTER entries=23\nSTORE index={} result=66 linkNs=10 runNs=100 closeNs=2\n")
        expected = dict(source=40, compiled=15, entries=2, exits=1, kernels=0, firstRegister=23, regions=1, bytes=405)
        log = part.format(0) + part.format(1) + "CACHE regions=1 bytes=405\n"
        retry.check_original(log, "original", expected)
        vm = dict(expected, entries=0, compiled=0, exits=0, bytes=0, regions=0)
        plain = part.replace("compiled=15 entries=2 exits=1", "compiled=0 entries=0 exits=0")
        retry.check_original(plain.format(0) + plain.format(1), "original-vm", vm)
        for old, new in (("source=40", "source=41"), ("compiled=15", "compiled=0"),
                         ("REGISTER entries=23", "REGISTER entries=25"), ("bytes=405", "bytes=406")):
            with self.assertRaises(ValueError):
                retry.check_original(log.replace(old, new, 1), "original", expected)
        for invalid in ("REQUEST function=0 body=4 status=hit\n" + log, log + "REGISTER entries=23\n"):
            with self.assertRaises(ValueError):
                retry.check_original(invalid, "original", expected)
        with self.assertRaises(ValueError):
            retry.check_original(log, "original-vm", expected)
        with self.assertRaisesRegex(ValueError, "cache installed"):
            retry.check_original(plain.format(0) + plain.format(1) + "CACHE regions=0 bytes=0\n", "original-vm", vm)

    def test_bounded_refusal_is_distinct_from_recompile_or_silent_vm_fallback(self):
        module = "MODULE hash=guest decodeNs=3\n"
        store = "STORE index={} result=66 linkNs=10 runNs=100 closeNs=2\n"
        work = "BREAKDOWN source=40 compiled=15 entries=2 exits=1 kernels=0\nREGISTER entries=23\n"
        built = "REQUEST function=0 body=4 status=build\n"
        declined = "REQUEST function=2 body=7 status=UnsupportedBody\n"
        first = module + built + declined + work + store.format(0)
        second = (built.replace("build", "hit") + declined.replace("UnsupportedBody", "remembered") +
                  work + store.format(1) + "CACHE regions=1 bytes=405\n")
        _, sites, cache, registers = retry.proof(first + second, "bounded", 40, True)
        self.assertEqual(registers, (23, 23))
        pruned = declined.replace("UnsupportedBody", "pruned")
        later = (pruned + built.replace("build", "hit") + work.replace("=23", "=42") +
                 store.format(1) + "CACHE regions=1 bytes=405\n")
        self.assertEqual(retry.proof(first + later, "precheck", 40, True)[3], (23, 42))
        for bad in (later.replace(pruned, ""), second, second.replace("remembered", "pruned"),
                    later.replace("body=7", "body=0"), later.replace("=42", "=-1")):
            with self.assertRaises(ValueError):
                retry.proof(first + bad, "precheck", 40, True)
        earlier = declined.replace("function=2", "function=1")
        with self.assertRaisesRegex(ValueError, "reordered"):
            retry.proof(first.replace(declined, earlier + declined) +
                        later.replace(pruned, pruned + earlier.replace("UnsupportedBody", "pruned")),
                        "precheck", 40, True)
        with self.assertRaisesRegex(ValueError, "register path"):
            retry.proof(first.replace(declined, "") + later.replace(pruned, ""), "precheck", 40, True)
        self.assertEqual((sites[2, 7], cache["bytes"]), ("UnsupportedBody", 405))
        self.assertEqual(retry.validate(module + store.format(0) + store.format(1), "guest", 66, 2, False),
                         dict(firstNs=115, repeatNs=112, totalNs=227, linkNs=10, runNs=100,
                              total1Ns=115, total2Ns=227))
        longer = module + "".join(store.format(i).replace("runNs=100", f"runNs={100 + i}") for i in range(8))
        profile = retry.validate(longer, "guest", 66, 8, False)
        self.assertEqual([profile[f"total{n}Ns"] for n in (1, 2, 4, 8)], [115, 228, 457, 927])
        self.assertEqual(profile["total8Ns"], profile["totalNs"])
        with self.assertRaisesRegex(ValueError, "power of two"):
            retry.validate(module + "".join(store.format(i) for i in range(3)), "guest", 66, 3, False)
        with self.assertRaises(ValueError):
            retry.validate(first + second, "guest", 66, 2, False)
        for old, new in (("hit", "build"), ("remembered", "UnsupportedBody"), ("source=40", "source=41"),
                         ("body=7", "body=5"), ("compiled=15", "compiled=0"), ("regions=1", "regions=2")):
            with self.assertRaises(ValueError):
                retry.proof(first + second.replace(old, new), "bounded", 40, True)
        for arm in ("vm", "disabled", "stock"):
            with self.assertRaises(ValueError):
                retry.proof(first + second, arm, 40, True)

    def test_frame_admission_only_removes_refusals(self):
        events = {(3, 5): "build", (6, 8): "UnsupportedBody", (7, 9): "build"}
        work = dict(source=45, compiled=12, entries=8, kernels=0, exits=4)
        cache = dict(bytes=200, regions=2)
        original = (work, events, cache, (2, 2))
        kept = {(3, 5): "build", (7, 9): "build"}
        retry.check_filter(original, (work, kept, cache, (4, 4)), 10, 4, 11)
        for changed in ({(3, 5): "build"}, {(3, 5): "build", (7, 9): "UnsupportedBody"},
                        dict(reversed(list(kept.items()))), {**kept, (8, 4): "UnsupportedBody"}):
            with self.assertRaises(ValueError):
                retry.check_filter(original, (work, changed, cache, (4, 4)), 10, 4, 11)
        for w, c, n in ((dict(work, exits=3), cache, 4), (work, dict(cache, bytes=201), 4),
                        (work, cache, 11), (work, cache, 1)):
            with self.assertRaises(ValueError):
                retry.check_filter(original, (w, kept, c, (4, 4)), 10, n, 11)
        no_code = ({}, {}, {}, (0, 0))
        with self.assertRaisesRegex(ValueError, "VM"):
            retry.check_filter(no_code, no_code, 1, 0, 11)

    def test_frame_admission_precedes_each_store_and_stays_out_of_timing(self):
        receipt = "ARMED loops=3\nREQUEST function=1 body=2 status=build\nSTORE "
        self.assertEqual(3, retry.armed_count(receipt * 2, 2))
        for bad in (receipt * 2 + "ARMED loops=1", receipt + receipt.replace("=3", "=4"),
                    receipt + receipt.replace("=3", "=1"), "REQUEST " + receipt * 2):
            with self.assertRaises(ValueError):
                retry.armed_count(bad, 2)
        run = "STORE index={} result=9 linkNs=2 runNs=3 closeNs=1\n"
        with self.assertRaisesRegex(ValueError, "timing"):
            retry.validate("MODULE hash=guest decodeNs=3\nARMED loops=1\n" + run.format(0) + run.format(1),
                           "guest", 9, 2, False)

    def test_archived_frame_path_requires_same_coverage_and_admitted_set(self):
        key = dict(host="jvm", case="scroll", group="jit", sha256="module")
        survey = dict(sha256="module", loops="8", jvm="2")
        first = {(1, 3): "build", (3, 9): "UnsupportedBody"}
        selected = {(1, 3): "build"}
        trace = [{k: str(v) for k, v in row.items()}
                 for row in retry.frame_sites("jvm", "scroll", "module", "jit", first, selected)]
        vm = dict(source="17", compiled="0", entries="0", exits="0", kernels="0", regions="0", bytes="0",
                  firstRegister="2", reusedRegister="2")
        stock = dict(vm, compiled="10", entries="4", exits="1", regions="1", bytes="22", armed="8",
                     requests="2", skipped="0", declines="1", reasons="UnsupportedBody=1")
        filtered = dict(stock, armed="2", requests="1", declines="0", reasons="", firstRegister="3", reusedRegister="3")
        run = {"vm": (0, vm), "stock": (1, stock), "frames": (2, filtered)}
        archive_check.check_store_work(key, run, "17")
        archive_check.check_frames(key, trace, trace, survey, run)
        for changes in (dict(armed="1"), dict(exits="2"), dict(requests="2"), dict(firstRegister="6")):
            with self.assertRaises(ValueError):
                archive_check.check_frames(key, trace, trace, survey, dict(run, frames=(2, dict(filtered, **changes))))
        with self.assertRaises(ValueError):
            archive_check.check_store_work(key, run, "18")

    def test_jit_reuse_preserves_declined_sites_work_and_cache(self):
        ref = ("STUDY name=scalar bytes=70 hash=wasm result=-64 compiledEntries=1 decodeNs=3 linkNs=10 "
               "coldNs=100 live=0 allocated=0 snapshot=0 snapshotHex=\n"
               "BREAKDOWN source=28 compiled=15 entries=2 exits=1 kernels=0\n")
        cache = "CACHE regions=1 bytes=405\n"
        built = "JIT function=2 body=4 status=build buildNs=24 loadNs=39 totalNs=82\n"
        hit = "JIT function=2 body=4 status=hit buildNs=0 loadNs=0 totalNs=1\n"
        decline = "JIT function=3 body=8 status=UnsupportedBody buildNs=2 loadNs=0 totalNs=4\n"
        first = "PASS 0\n" + decline + built + hit + ref
        second = "PASS 1\n" + decline + hit + hit + ref + cache
        cold, reused = jit_cost.verify_run(first + second, ref + cache, "scalar", "jit", "wasm")
        self.assertEqual((86 + 1, 24, 39, 1, 4),
                         tuple(cold[k] for k in ("totalNs", "buildNs", "loadNs", "hitNs", "declinedNs")))
        self.assertEqual((0, 2, 6), (reused["builds"], reused["hits"], reused["totalNs"]))
        self.assertEqual("UnsupportedBody=1", reused["reasons"])
        for bad in (second.replace("body=8", "body=7"), second.replace("compiled=15", "compiled=17"),
                    second.replace("regions=1", "regions=2"), second.replace("result=-64", "result=64"),
                    second.replace(hit, built, 1), second.replace("compiledEntries=1", "compiledEntries=0")):
            with self.assertRaises(ValueError):
                jit_cost.verify_run(first + bad, ref + cache, "scalar", "jit", "wasm")

    def test_jit_diagnostics_reject_silent_fallback_and_invalid_timers(self):
        row = "JIT function=3 body=7 status=build buildNs=40 loadNs=50 totalNs=96\n"
        for bad in ("", row + row, row.replace("96", "89"), row.replace("40", "0"),
                    row.replace("build ", "hit ").replace("40", "0").replace("50", "0"),
                    row.replace("build ", "UnsupportedOperation ")):
            with self.assertRaises(ValueError):
                jit_cost.compilation(bad, set())

    def test_primary_effect_must_match_the_reversed_process_pairs(self):
        key = dict(target="macosArm64", host="jvm", case="cli", group="general", sha256="input")
        trial = dict(**key, policy="kotlin", reference="vm", processPct=-25, processLow=-25,
                     processHigh=-25, rounds=4)
        processes = [dict(**key, policy=arm, round=r, position=i, process=75 if arm == "kotlin" else 100)
                     for r in range(4) for i, arm in enumerate(measure.order(["vm", "kotlin"], r))]
        result, = collate.order_effects([trial], processes)
        self.assertEqual((result["beforePct"], result["afterPct"]), (-25, -25))
        for change in (dict(sha256="other"), dict(processHigh=-10), dict(rounds=8)):
            with self.assertRaisesRegex(ValueError, "disagree"):
                list(collate.order_effects([dict(trial, **change)], processes))
        with self.assertRaisesRegex(ValueError, "missing"):
            list(collate.order_effects([trial, dict(trial, policy="inner")], processes))

    def test_build_order_checks_clean_and_edited_artifacts_independently(self):
        key = dict(target="macosArm64", host="native", guest="guest", group="single-guests", sha256="input")
        trial = dict(**key, policy="kotlin", reference="vm", cleanNsPct=50, cleanNsLow=50, cleanNsHigh=50,
                     editNsPct=-25, editNsLow=-25, editNsHigh=-25, rounds=4)
        pairs = [dict(**key, policy=arm, round=r, position=i, cleanNs=150 if arm == "kotlin" else 100,
                      editNs=75 if arm == "kotlin" else 100)
                 for r in range(4) for i, arm in enumerate(measure.order(["vm", "kotlin"], r))]
        metrics = ("cleanNs", "editNs")
        clean, edit = collate.order_effects([trial], pairs, metrics)
        self.assertEqual((clean["case"], clean["beforePct"], edit["afterPct"]), ("guest", 50, -25))
        with self.assertRaisesRegex(ValueError, "disagree"):
            list(collate.order_effects([dict(trial, editNsLow=-50)], pairs, metrics))

    def test_guest_capture_refuses_mixed_series_before_building_or_copying(self):
        with tempfile.TemporaryDirectory() as work, patch.object(guests, "prepare") as prepare:
            target = Path(work)
            existing = target / "guest.wasm"
            existing.write_bytes(b"modified")
            with self.assertRaisesRegex(ValueError, "guest.wasm.*" + guests.HASHES["guest"]):
                guests.build(target, register_calls=False)
            with self.assertRaisesRegex(ValueError, "guest.wasm.*" + guests.REGISTER_CALLS):
                guests.build(target, register_calls=True)
            self.assertEqual(list(target.iterdir()), [existing])
            self.assertEqual(existing.read_bytes(), b"modified")
            prepare.assert_not_called()

    def test_collation_binds_saved_conditions_to_the_measured_invocation(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "artifacts.json").write_text("{}")
            metrics = dict(process=330, rss=50, instructions=120, processCpuNs=200)

            def child(command, output, env):
                output.write_text("measured")
                return "measured", metrics

            for mode, extra in (("fixed", []), ("fixed", ["phases"]), ("lifetime", ["1,2"]),
                                ("resume", ["state.bin", "phases"])):
                log = root / f"0-{mode}-{len(extra)}.log"
                cmd = ["native", "kotlin", "state", "0", "0", "1", mode, *extra]
                with patch.object(measure.process_receipts.time, "time_ns", return_value=42):
                    measure.process_receipts.run(child, cmd, log, {})
                row = (dict(recoveryProcessNs=330, recoveryRss=50, recoveryInstructions=120, recoveryCpuNs=200)
                       if mode == "resume" else metrics)
                result = observations.launch_info(log, "kotlin", "state", mode, row=row)
                self.assertEqual((result["startedNs"], result["metrics"]), (42, metrics))
                with self.assertRaisesRegex(ValueError, "different process or mode"):
                    observations.launch_info(log, "vm", "state", mode)
                with self.assertRaisesRegex(ValueError, "different process measurements"):
                    observations.launch_info(log, "kotlin", "state", mode,
                                             row=dict(row, process=1, recoveryProcessNs=1))
                log.write_text("modified")
                with self.assertRaisesRegex(ValueError, "changed measured output"):
                    observations.launch_info(log, "kotlin", "state", mode)

    def test_checkpoint_replays_verified_output_and_process_metrics_without_another_launch(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "scalar.wasm").write_bytes(b"guest")
            (root / "full").mkdir()
            binary = root / "full/native"
            binary.write_bytes(b"first")
            folder = root / "results"
            args = SimpleNamespace(artifacts={}, policies=["vm"], java="java", inputs=root, root=root,
                                   checkpoint=True, resume=False)
            measured = ("complete\n", dict(process=31, rss=5, instructions=7, processCpuNs=23))
            log = folder / "0-vm.log"

            def child(command, output, env):
                output.write_text(measured[0])
                return measured

            with patch.object(measure, "execute", side_effect=child) as run:
                _, commands, launch = measure.process_group(args, folder, "scalar", "native")
                self.assertEqual(launch(commands["vm"], log, {}), measured)
                args.resume, args.checkpoint = True, False
                _, commands, again = measure.process_group(args, folder, "scalar", "native")
                self.assertEqual(again(commands["vm"], log, {}), measured)
                with self.assertRaisesRegex(ValueError, "changed command"):
                    again(commands["vm"] + ["1"], log, {})
                log.write_text("changed")
                with self.assertRaisesRegex(ValueError, "measured output"):
                    again(commands["vm"], log, {})
                lost = folder / "1-vm.log"
                lost.write_text("partial")
                with self.assertRaisesRegex(ValueError, "incomplete process"):
                    again(commands["vm"], lost, {})
                run.assert_called_once()
            for file in (binary, root / "scalar.wasm"):
                original = file.read_bytes()
                file.write_bytes(original[::-1])
                with self.assertRaisesRegex(ValueError, "changed settings"):
                    measure.process_group(args, folder, "scalar", "native")
                file.write_bytes(original)

    def test_jvm_checkpoint_checks_classes_and_libraries(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for path in ("classes/A.class", "lib/B.jar"):
                file = root / path
                file.parent.mkdir()
                file.write_bytes(b"x")
            before = measure.process_receipts.artifact_hash(root)
            for file in (root / "classes/A.class", root / "lib/B.jar"):
                file.write_bytes(b"y")
                self.assertNotEqual(before, measure.process_receipts.artifact_hash(root))
                file.write_bytes(b"x")
                self.assertEqual(before, measure.process_receipts.artifact_hash(root))

    def test_generator_comparisons_pair_by_round_including_reverse_runs(self):
        group = single.Group("suspend", "vm kotlin c llvm clang patch", "native")
        self.assertEqual(collate.comparisons("single-native", group)["c"], ["llvm", "clang", "patch"])
        self.assertEqual(collate.comparisons("single-native", group)["clang"], ["patch"])
        self.assertEqual(collate.comparisons("single-jvm", single.GROUPS["jvm"])["class"], ["jit"])
        self.assertEqual(collate.comparisons("jvm", matrix.GROUPS["jvm"])["baseline"], ["class"])
        self.assertEqual(collate.comparisons("ablation", matrix.GROUPS["ablation"]), {})
        rows = [dict(host="native", case="suspend", policy=p, round=r, total1Ns=(r+1)*time)
                for p, time in (("vm", 3), ("kotlin", 1), ("c", 2), ("llvm", 4), ("clang", 8), ("patch", 2))
                for r in (range(4) if p != "patch" else reversed(range(4)))]
        archive = collate.Archive()
        archive.reuse_effects("arm", "life", group, rows)
        effects = {(r["reference"], r["policy"]): (r["pct"], r["low"], r["high"]) for r in archive.tables["relative"]}
        self.assertEqual(effects["clang", "patch"], (-75, -75, -75))
        self.assertEqual(effects["c", "llvm"], (100, 100, 100))
        with self.assertRaisesRegex(ValueError, "incomplete lifetime pairs"):
            archive.reuse_effects("arm", "life", group, rows[:-1])
        with self.assertRaisesRegex(ValueError, "duplicate lifetime"):
            archive.reuse_effects("arm", "life", group, rows + rows[-1:])

    def test_different_packaging_requires_two_independent_intervals_and_matching_work(self):
        basis = dict(target="arm64", group="initial", host="native", case="compile", policy="kotlin",
                     sha256="d" * 64, reference="vm", source=10, operations=1, warmups=3, samples=7,
                     compiled=8, kernels=0, entries=1, exits=0, rounds=4,
                     setupNsPct=3, setupNsLow=1, setupNsHigh=6, warmNsPct=-12, warmNsLow=-17, warmNsHigh=-8)
        second = dict(basis, group="single-guests", rounds=8, setupNsLow=-4)
        cold, warm = delivery.repeatability([basis, second])
        self.assertEqual((cold["conclusion"], warm["conclusion"]), ("inconclusive", "faster"))
        self.assertEqual((warm["matrixRounds"], warm["singleRounds"]), (4, 8))
        self.assertEqual(warm["executed"], 1)
        inactive = [dict(r, compiled="0", kernels="0", entries=0) for r in (basis, second)]
        _, idle = delivery.repeatability(inactive)
        self.assertEqual((idle["executed"], idle["conclusion"]), (0, "faster"))
        control = dict(inactive[0], throughCalls=8, fasterFrom=1)
        self.assertEqual(delivery.reuse(control), "VM only / 8")
        self.assertEqual(delivery.reuse(dict(control, kernels="7")), "1 / 8")
        self.assertEqual(delivery.reuse(dict(control, policy="vm")), "—")
        recovery = dict(case="suspend", reusedRecoveryNsPct=-25, reusedRecoveryNsLow=-32, reusedRecoveryNsHigh=-8)
        *_, restore = delivery.repeatability([dict(basis, **recovery), dict(second, **recovery)])
        self.assertEqual((restore["metric"], restore["conclusion"]), ("reusedRecoveryNs", "faster"))
        self.assertEqual(len(list(delivery.repeatability([basis, dict(second, **dict(recovery, case="compile"))]))), 2)
        _, reverse = delivery.repeatability([basis, dict(second, warmNsPct=6, warmNsLow=4, warmNsHigh=11)])
        self.assertEqual(reverse["conclusion"], "opposite")
        changed = list(delivery.repeatability([basis, dict(second, exits=1)]))
        self.assertEqual({row["conclusion"] for row in changed}, {"different-path"})
        for bad in (dict(second, samples=1), dict(second, source=8), dict(second, sha256="b" * 64)):
            with self.assertRaises(ValueError):
                list(delivery.repeatability([basis, bad]))
        self.assertEqual(list(delivery.repeatability([dict(basis, target="x64"), second])), [])

    def test_reuse_replication_only_compares_matched_counts_and_package_groups(self):
        basis = dict(target="arm64", group="core-jit", host="jvm", case="coremark", policy="class",
                     sha256="d" * 64, reference="vm", source=10, operations=1, warmups=3, samples=7,
                     compiled=8, kernels=0, entries=1, exits=0, rounds=4,
                     setupNsPct=3, setupNsLow=1, setupNsHigh=6, warmNsPct=-12, warmNsLow=-17, warmNsHigh=-8)
        second = dict(basis, group="single-core-jvm", rounds=8)
        initial = dict(basis, group="initial")
        life = dict(target="arm64", group="core-life", host="jvm", case="coremark", policy="class",
                    reference="vm", rounds="4", calls="1", pct="12", low="5", high="16")
        other = dict(life, group="single-core-jvm", rounds="8")
        totals = [life, dict(life, calls="2", pct="-6", low="-9", high="-4"),
                  dict(life, calls="4"), dict(other, calls="2"), other]
        results = list(delivery.repeatability([basis, second, initial], totals))
        self.assertEqual([r["metric"] for r in results],
                         ["setupNs", "warmNs", "total1Ns", "total2Ns", "setupNs", "warmNs"])
        one, two = results[2:4]
        self.assertEqual((one["matrixGroup"], one["singleRounds"], one["conclusion"]), ("core-life", 8, "slower"))
        self.assertEqual((two["matrixHigh"], two["singleLow"], two["conclusion"]), (-4, 5, "opposite"))
        for bad in (life, dict(life, calls=0), dict(life, reference="kotlin")):
            with self.assertRaisesRegex(ValueError, "invalid lifetime"):
                list(delivery.repeatability([basis, second], totals + [bad]))

    def test_amortization_pairs_builds_and_sessions_separately_and_counts_only_strict_wins(self):
        vm = dict(target="arm64", group="single-guests", host="native", guest="guest", policy="vm",
                  sha256="d" * 64, reference="vm", rounds=2)
        builds = [vm, dict(vm, policy="kotlin")]
        costs = [dict(b, round=i, cleanNs=cost + 60 * j, editNs=cost - 10 * j)
                 for j, b in enumerate(builds) for i, cost in enumerate((300, 900))]
        calls = [dict(vm, case="scroll", policy=p, rounds=4, compiled=int(p == "kotlin"), kernels=0)
                 for p in ("vm", "kotlin", "kernels")]
        totals = [dict(r, calls=n) for r in calls for n in (1, 16)]
        times = [dict(r, round=i, total1Ns=500 + i + extra, total16Ns=cost - extra)
                 for r, extra in zip(calls, (0, 30, 5))
                 for i, cost in enumerate((800, 900, 1200, 700))]
        data = {"builds": builds, "calls": calls, "build-pairs": costs,
                "lifetime": totals, "lifetime-processes": times[::-1], "processes": []}
        cold, used, _, kernels = delivery.amortization(data)
        self.assertIsNone(cold["cleanSessions"])
        self.assertIsNone(cold["editUpperSessions"])
        self.assertEqual((used["cleanSessions"], used["cleanUpperSessions"], used["editSessions"]), (3, 3, 1))
        self.assertEqual((used["sessionDeltaNs"], used["cleanDeltaNs"]), (-30, 60))
        self.assertEqual((kernels["cleanDeltaNs"], kernels["cleanUpperSessions"]), (0, 1))
        self.assertEqual((used["executed"], kernels["executed"]), (1, 0))
        by_host = {("arm64", "jvm"): [(dict(r, throughCalls=16), vm) for r in calls]}
        page = "\n".join(delivery.final_costs({"amortization": [cold, used, kernels]}, by_host))
        self.assertIn("| scroll | kotlin | 16 |", page)
        self.assertIn("| 3 / 3 | 1 / 1 |", page)
        self.assertNotIn("| scroll | kernels |", page)
        for bad in (times[1:], times + times[:1], [dict(t, total16Ns=0) for t in times]):
            with self.assertRaises(ValueError):
                list(delivery.amortization(dict(data, **{"lifetime-processes": bad})))

    def test_amortization_uses_cli_process_and_withholds_bound_on_uncertain_gain(self):
        vm = dict(target="arm64", group="single-guests", host="jvm", guest="cli", policy="vm",
                  sha256="e" * 64, reference="vm", rounds=4)
        builds = [vm, dict(vm, policy="kotlin")]
        calls = [dict(b, case="cli", compiled=int(b["policy"] == "kotlin"), kernels=0) for b in builds]
        prices = [dict(b, round=i, cleanNs=100 + j * 20, editNs=100 + j * 10)
                  for j, b in enumerate(builds) for i in range(4)]
        records = [dict(r, round=i, process=100 + j * delta, firstNs=100)
                   for j, r in enumerate(calls) for i, delta in enumerate((-10, -10, -10, 10))]
        row, = delivery.amortization({"calls": calls, "builds": builds, "lifetime": [],
                                        "build-pairs": prices, "lifetime-processes": [], "processes": records})
        self.assertEqual((row["calls"], row["cleanSessions"], row["editSessions"]), (1, 5, 3))
        self.assertIsNone(row["cleanUpperSessions"])

    def test_delivery_matches_kernel_toggle_and_all_exports_to_the_same_build(self):
        vm = dict(target="arm64", group="single-guests", host="native", guest="guest", policy="vm",
                  sha256="d" * 64, reference="vm")
        rows = [dict(vm, case="compile"), dict(vm, case="scroll", policy="kernels")]
        archive = {"builds": [vm], "calls": rows}
        self.assertEqual([(r, vm) for r in rows], list(delivery.packages(archive)))
        for builds in ([], [vm, vm], [dict(vm, sha256="e" * 64)], [vm, dict(vm, guest="extra")]):
            with self.assertRaises(ValueError):
                list(delivery.packages(dict(archive, builds=builds)))

    def test_warmups_are_fixed_per_workload_not_adapted_to_observed_speed(self):
        for case in ("scalar", "state", "audio", "suspend", "audio-simd", "layout", "scroll", "procedures", "binding"):
            self.assertGreater(measure.warmup_count("jvm", case) * measure.COUNTS[case], 5300)
            self.assertEqual(measure.warmup_count("native", case), 3)
        self.assertEqual(measure.warmup_count("jvm", "scalar", 0), 0)
        self.assertEqual(measure.warmup_count("jvm", "cli", 5), 0)

    def test_hotspot_requires_a_backedge_around_guest_work(self):
        for arm, body, branch in (
            (True, "000000a0 ldr w14, [x4]\n000000a4 eor w2, w16, w13\n", "000000a8 b.le 0xa0"),
            (True, "0x000000a0: eor w2, w16, w13\n", "0x000000a4: cbnz w3, 0x000000a0"),
            (False, "  a0: 41 31 d9    xor %ebx,%r9d\n", "  a3: 75 fb  jne a0 <kwasm_c2+0xa0>"),
        ):
            with self.subTest(branch=branch):
                self.assertTrue(inspect_jvm.has_loop(body + branch, arm))
                self.assertFalse(inspect_jvm.has_loop(body + branch.replace("a0", "b0"), arm))
                self.assertFalse(inspect_jvm.has_loop(body.replace("xor", "add").replace("eor", "add") + branch, arm))

    def test_prepare_preserves_an_existing_guest(self):
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            guest = folder / "scalar.wasm"
            guest.write_bytes(b"old")
            with patch.object(stage.subprocess, "check_output", return_value=b"new".hex()):
                with self.assertRaisesRegex(ValueError, "different guest"):
                    stage.prepare(folder, "java", folder)
            self.assertEqual(guest.read_bytes(), b"old")

    def test_each_policy_has_an_artifact_on_the_requested_host(self):
        args = SimpleNamespace(run=Path("out"), inputs=Path("in"), java="java", root=Path("."),
                               groups=list(matrix.GROUPS))
        with patch.object(matrix, "invoke") as launch:
            matrix.build(args)
        plans = {}
        for call in launch.call_args_list:
            script, _, dest, *command = call.args
            if script != "stage":
                continue
            self.assertNotIn(dest.name, plans)
            plans[dest.name] = command
        for group in matrix.GROUPS.values():
            for policy in group.policies.split():
                name = matrix.artifact(group, policy)
                with self.subTest(group=group, policy=policy):
                    command = plans[name]
                    for host in group.hosts.split():
                        self.assertIn(host, command)
                    if policy not in ("vm", "kernels"):
                        self.assertIn(policy, command)
                        for case in group.cases.split():
                            self.assertIn(case, command)
        self.assertIn("--prepare", plans["vm"])
        self.assertEqual(plans["pgo"][-2:], ["--budget", "16384"])
        self.assertEqual(plans["direct"].count("native"), 0)
        self.assertEqual(plans["native"].count("jvm"), 0)

    def test_generated_sizes_belong_to_the_requested_guest_and_policy(self):
        digest = "d" * 64
        log = f"GENERATED guest=audio policy=kotlin ns=9876 regions=1/2 bytes=4590 sha256={digest} {{Cold=1}}"
        self.assertEqual(build_cost.generation(log, "audio", "kotlin", digest),
                         dict(generationNs=9876, regions=1, emittedBytes=4590))
        self.assertEqual(build_cost.generation("", "audio", "jit", digest)["regions"], 0)
        for policy, observed in [("vm", log), ("kotlin", log + "\n" + log), ("class", log),
                                 ("kotlin", log.replace(digest, "1" * 64)), ("kotlin", "")]:
            with self.subTest(policy=policy, observed=observed), self.assertRaises(ValueError):
                build_cost.generation(observed, "audio", policy, digest)

    def test_linked_code_spans_count_aliases_once_and_exclude_registry_and_data(self):
        prefix = "kfun:io.heapy.kwasm.study.run0_0"
        symbols = [
            "0010 T _start",
            f"0020 t _{prefix}Region#internal",
            f"0030 t _{prefix}Region$$FUNCTION_REFERENCE_FOR$run0_0$0.run#internal",
            "0030 t _alias",
            f"0040 s _{prefix}#internal",
            f"0050 t {prefix}#internal",
            "0080 t host",
            f"0090 T _kwasm_llvm_{'a' * 64}_0_1",
        ]
        self.assertIsNone(build_cost.text_spans("\n".join(symbols)))
        self.assertEqual(build_cost.text_spans("\n".join(symbols + ["00b0 T _end"])), 0x70)
        self.assertIsNone(build_cost.text_spans(""))

    def test_native_runner_is_one_executable_and_keeps_jvm_commands_unchanged(self):
        root = Path("host")
        with patch.dict(measure.os.environ, KWASM_NATIVE_RUNNER="/opt/my emulator"):
            self.assertEqual(measure.command(root, "native", "jdk"), ["/opt/my emulator", "host/native"])
            self.assertEqual(measure.command(root, "jvm", "jdk")[0], "jdk")
        with patch.dict(measure.os.environ, KWASM_NATIVE_RUNNER=""):
            self.assertEqual(measure.command(root, "native", "jdk"), ["host/native"])

    def test_builds_checkpoint_a_complete_pair_without_repeating_the_measurement_schedule(self):
        args = SimpleNamespace(mode="build", rounds=4)
        self.assertEqual([step.rounds for step in single.schedule(args)], [2, 4])
        self.assertEqual(args.rounds, 4)
        args.mode = "measure"
        self.assertEqual(list(single.schedule(args)), [args])
        args.mode, args.rounds = "build", 2
        self.assertEqual(list(single.schedule(args)), [args])
        changes = measure.paired([{"x": 1}, {"x": 2}], [{"x": 1}, {"x": 2}], "x")
        self.assertEqual(changes, [0, 0, 0])

    def test_single_guest_comparisons_pair_each_host_and_guest_once(self):
        cases = []
        binaries = []
        for group in single.GROUPS.values():
            self.assertEqual(group.policies.split()[0], "vm")
            self.assertIn("kotlin", group.policies.split())
            for host in group.hosts.split():
                cases.extend((host, c) for c in group.cases.split())
                binaries.extend((host, g) for g in {measure.GUESTS.get(c, c) for c in group.cases.split()})
        self.assertCountEqual(cases, [(host, c) for host in ("jvm", "native") for c in measure.COUNTS])
        self.assertEqual(len(binaries), len(set(binaries)))
        self.assertEqual(set(matrix.GROUPS["initial"].cases.split()), set(measure.COUNTS) - {"procedures", "binding"})

    def test_lifetimes_cover_each_repeatable_workload_in_its_original_package(self):
        labels = set()
        for name, group in single.GROUPS.items():
            cases = []
            for label, subset in single.lifetime_groups(name).items():
                self.assertNotIn(label, labels)
                labels.add(label)
                self.assertEqual((subset.hosts, subset.policies), (group.hosts, group.policies))
                self.assertIn(subset.max_calls, lifetime.CALLS)
                cases.extend(subset.cases.split())
            self.assertCountEqual(cases, set(group.cases.split()) - {"cli"})

    def test_single_guest_measurements_use_exactly_the_packages_built(self):
        args = SimpleNamespace(run=Path("out"), inputs=Path("in"), java="java", root=Path("."), rounds=None, resume=False)
        for name in single.GROUPS:
            with self.subTest(name=name), patch.object(single, "invoke") as launch:
                args.mode = "build"
                single.run(args, name)
                build, report, vs_kotlin = [c.args for c in launch.call_args_list]
                self.assertIn("--build", report)
                self.assertEqual(vs_kotlin[-2:], ("--reference", "kotlin"))
                launch.reset_mock()
                args.mode = "measure"
                single.run(args, name)
                run, report, vs_kotlin = [c.args for c in launch.call_args_list]
                self.assertNotIn("--build", report)
                self.assertIn("--checkpoint", run)
                self.assertEqual(vs_kotlin[-2:], ("--reference", "kotlin"))
                self.assertEqual(build[build.index("--stage") + 1], run[1])
                self.assertEqual(build[build.index("--rounds") + 1], "4")
                self.assertEqual(run[run.index("--rounds") + 1], "8")
                self.assertEqual(build[build.index("--hosts") + 1:build.index("--guests")],
                                 run[run.index("--hosts") + 1:run.index("--cases")])
                guests = build[build.index("--guests") + 1:build.index("--policies")]
                cases = run[run.index("--cases") + 1:run.index("--policies")]
                self.assertCountEqual(guests, {measure.GUESTS.get(c, c) for c in cases})
                policies = run[run.index("--policies") + 1:run.index("--restores")]
                packages = {p: "vm" if p == "kernels" else p for p in policies}
                self.assertCountEqual(build[build.index("--policies") + 1:], set(packages.values()))
                self.assertCountEqual(run[run.index("--restores") + 1:],
                                      [f"--artifact={p}={d}/{{guest}}" for p, d in packages.items()])

    def test_no_silent_fallback_for_the_target_loop(self):
        for policy in ("jit", "class", "c", "llvm", "patch", "clang", "kotlin"):
            with self.subTest(policy=policy):
                row = dict(name="scalar", compiledEntries=0)
                with self.assertRaisesRegex(ValueError, "fell back"):
                    measure.check_entry(policy, row)
                measure.check_entry(policy, dict(row, compiledEntries=1))
        measure.check_entry("closed", dict(name="compile", compiledEntries=0))

    def test_work_must_be_accounted_for_in_the_selected_backend(self):
        counts = dict(compiled=0, kernels=0, source=8, entries=0, exits=0)
        measure.check_coverage("vm", "scalar", counts)
        measure.check_coverage("kernels", "audio-simd", dict(counts, kernels=7, entries=1))
        for policy, case, bad in [
            ("kernels", "audio-simd", counts),
            ("vm", "scalar", dict(counts, compiled=1)),
            ("class", "scalar", dict(counts, kernels=1)),
            ("jit", "scalar", dict(counts, entries=1)),
            ("llvm", "scalar", dict(counts, compiled=9, entries=1)),
            ("c", "scalar", dict(counts, compiled=8, entries=1, exits=2)),
        ]:
            with self.subTest(policy=policy), self.assertRaises(ValueError):
                measure.check_coverage(policy, case, bad)

    def test_recovery_includes_setup_and_uses_same_process_for_each_total(self):
        phases = dict(coldSetupNs=40, coldRestoreNs=9, coldResumeNs=7,
                      reusedSetupNs=2, reusedRestoreNs=5, reusedResumeNs=3)
        self.assertEqual(measure.recovery_totals(phases), dict(coldRecoveryNs=56, reusedRecoveryNs=10))
        self.assertEqual(measure.recovery_totals({"coldNs": 6}), {})
        with self.assertRaises(ValueError):
            measure.recovery_totals(dict(phases, reusedRestoreNs=-1))

    def test_entry_report_preserves_the_pairing_and_checks_the_actual_image(self):
        group = single.Group("cli", "vm", "native")
        sha = hashlib.sha256(b"a").hexdigest()
        row = dict(host="native", case="cli", policy="vm", rounds="4", sha256="d",
                   snapshot="1", snapshotSha256=sha, entries="0")
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            root = folder / "cli"
            root.mkdir()
            image = root / "entry.bin"
            image.write_bytes(b"a")
            (root / "native-vm.log").write_text("IMAGE sha256=d result=42 bytes=1\n")
            samples = []
            for r, (restore, resume) in enumerate(((1, 100), (2, 1), (100, 2), (90, 90))):
                log = f"COLD restoreNs={restore} resumeNs={resume} entries=0 result=42\n" + \
                      "REUSED restoreNs=4 resumeNs=10 entries=0 result=42\n"
                (root / f"native-{r}-vm.log").write_text(log)
                samples.append(recovery.replay(log, "vm", "cli", 42))
            (root / "native.json").write_text(json.dumps({"vm": samples}))
            observed = list(observations.entries(folder, group, [row]))
            self.assertEqual([x["coldContinueNs"] for x in observed], [101, 3, 102, 180])
            self.assertEqual(row["coldContinueNs"], 101.5)
            self.assertEqual(row["reusedContinueNs"], 14)
            with self.assertRaisesRegex(ValueError, "changed coldRestoreNs"):
                list(observations.entries(folder, group, [dict(row, coldRestoreNs=7)]))
            image.write_bytes(b"b")
            with self.assertRaisesRegex(ValueError, "different entry snapshot"):
                list(observations.entries(folder, group, [row]))

    def test_entry_images_and_both_replays_require_the_same_guest_and_result(self):
        self.assertCountEqual(matrix.GROUPS["entry"].cases.split(), recovery.CASES)
        self.assertEqual(recovery.image_header("IMAGE sha256=abcd result=-42 bytes=30", "abcd"), (-42, 30))
        with self.assertRaises(ValueError):
            recovery.image_header("IMAGE sha256=a result=0 bytes=10", "b")
        cold = "COLD restoreNs=20 resumeNs=50 entries=1 result=42"
        reused = "REUSED restoreNs=4 resumeNs=10 entries=1 result=42"
        trace = cold + "\n" + reused
        sample = recovery.replay(trace, "portable", "scalar", 42)
        self.assertEqual((sample["coldRestoreNs"], sample["reusedResumeNs"]), (20, 10))
        for bad in (cold, reused, trace.replace("result=42", "result=43"),
                    trace.replace("entries=1", "entries=0", 1), trace.replace("restoreNs=4", "restoreNs=0")):
            with self.assertRaises(ValueError):
                recovery.replay(bad, "portable", "scalar", 42)

    def test_cumulative_logs_require_unique_increasing_checkpoints_and_setup(self):
        text = "TOTAL calls=1 elapsedNs=9\nTOTAL calls=2 elapsedNs=13\n"
        self.assertEqual(lifetime.cumulative(text, [1, 2], 9), {1: 9, 2: 13})
        for invalid in (text + text, text.replace("=13", "=9"), text.replace("=2 ", "=4 "), ""):
            with self.assertRaises(ValueError):
                lifetime.cumulative(invalid, [1, 2], 9)
        with self.assertRaises(ValueError):
            lifetime.cumulative(text, [1, 2], 10)

    def test_build_pair_order_comes_from_launch_schedule_and_each_receipt_must_match(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            group = single.Group("compile layout", "vm kernels kotlin", "native")
            root = directory / "native/guest"
            series = {}
            for policy in ("kotlin", "vm"):
                series[policy] = []
                for r in range(2):
                    folder = root / f"{r}-{policy}"
                    folder.mkdir(parents=True)
                    row = dict(digest="abc", cleanNs=10 + r)
                    series[policy].append(row)
                    (folder / "trial.json").write_text(json.dumps(row))
            (root / "report.json").write_text(json.dumps(dict(trials=series)))
            rows = list(observations.trials(directory, group, builds=True))
            self.assertEqual([r["policy"] for r in rows], ["vm", "kotlin", "kotlin", "vm"])
            self.assertEqual([r["position"] for r in rows], [0, 1, 0, 1])
            (root / "1-vm/trial.json").write_text("{}")
            with self.assertRaisesRegex(ValueError, "receipt"):
                list(observations.trials(directory, group, builds=True))

    def test_counting_subtracts_the_empty_probe_before_normalizing(self):
        lines = [f"ALLOC iterations={n} allocated={7 + 4 * n} control=7 calls=4" for n in (1, 16, 8192)]
        self.assertEqual(dict(lifetime.allocations("\n".join(lines), 1)), {1: 1, 16: 16, 8192: 8192})
        for bad in (lines[1:], [lines[0], lines[0], lines[-1]]):
            with self.assertRaises(ValueError):
                list(lifetime.allocations("\n".join(bad), 1))

    def test_report_includes_the_measurement_window_and_excludes_missing_hardware_counters(self):
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            settings = dict(hosts=["native"], cases=["scalar"], policies=["vm"], rounds=4)
            (folder / "settings.json").write_text(json.dumps(settings))
            trial = dict(warmNs=25, instructions=0, hash="abc", bytes=64, snapshot=0, live=0,
                         allocated=0, code=0, scratch=0, sites=0)
            trials = {"vm": [trial] * 4}
            report = dict(operations=512, warmups=3, samples=7, trials=trials,
                          counts={"vm": dict(source=20, kernels=0, compiled=0)}, summary=measure.summary(trials))
            (folder / "native-scalar").mkdir()
            (folder / "native-scalar/report.json").write_text(json.dumps(report))
            row, = publish.measure_rows(folder)
            self.assertEqual((row["operations"], row["warmups"], row["samples"]), (512, 3, 7))
            self.assertEqual(row["opsPerSecond"], 40_000_000)
            self.assertEqual(row["outsideVmPercent"], 0)
            self.assertIsNone(row["instructions"])
            self.assertIsNone(row["instructionsPct"])

    def test_archive_requires_complete_coordinates_and_identical_inputs(self):
        group = single.Group("compile layout", "vm kotlin", "native", max_calls=2)
        calls = [dict(host="native", case=c, policy=p, sha256="abc", source=work)
                 for c, work in (("layout", 10), ("compile", 20)) for p in ("vm", "kotlin")]
        builds = [dict(host="native", guest="guest", policy=p, sha256="abc") for p in ("vm", "kotlin")]
        totals = [dict(r, calls=str(n)) for r in calls for n in (1, 2)]
        archive = collate.Archive()
        for table, rows in (("builds", builds), ("calls", calls), ("lifetime", totals)):
            archive.add(table, "arm", "work", group, rows)
            self.assertEqual(len(archive.tables[table]), len(rows))
            for bad in (rows[1:], rows + [rows[0]], [dict(rows[0], sha256="def"), *rows[1:]]):
                with self.assertRaises(ValueError):
                    archive.add(table, "x64", "work", group, bad)
        with self.assertRaisesRegex(ValueError, "source"):
            archive.add("calls", "x64", "work", group, [dict(calls[0], source=11), *calls[1:]])
        images = [dict(r, snapshotSha256="a") for r in calls]
        archive.add("entry", "arm", "work", group, images)
        with self.assertRaisesRegex(ValueError, "snapshotSha256"):
            archive.add("entry", "x64", "work", group, [dict(images[0], snapshotSha256="b"), *images[1:]])

    def test_preinstall_decode_can_move_the_apparent_threshold(self):
        basis = dict(target="arm", group="single-guest", host="jvm", case="scalar", policy="jit")
        calls = [dict(basis, fasterFrom=1, throughCalls=2, compiled=25, kernels=0)]
        rows = []
        for r in range(4):
            for position, policy in enumerate(measure.order(["vm", "jit"], r)):
                decode, link, cold, second = (60, 10, 30, 50) if policy == "vm" else (20, 20, 30, 10)
                rows.append(dict(basis, policy=policy, sha256="d" * 64, round=r, position=position,
                                 decodeNs=decode, linkNs=link, coldNs=cold, total1Ns=decode + link + cold,
                                 total2Ns=decode + link + cold + second))
        row, = collate.check_reuse(calls, rows)
        self.assertEqual((row["offFrom"], row["linkFrom"], row["linkBlockFrom"], row["executed"]), (1, 2, 2, 1))
        with self.assertRaisesRegex(ValueError, "first call"):
            list(collate.check_reuse(calls, [dict(rows[0], linkNs=9)] + rows[1:]))

    def test_crossover_requires_all_later_intervals_to_exclude_zero(self):
        calls = [dict(target="arm", group=g, host="jvm", case="scalar", policy="jit")
                 for g in ("jvm", "single-jvm", "another")]
        totals = [
            dict(calls[0], group=group, reference="vm", calls=str(2**i), high=str(value))
            for group, values in (("jvm-life", [-1, 0, -4, -7, -3]), ("single-jvm", [-4, -2, 1]))
            for i, value in enumerate(values)
        ]
        collate.add_crossovers(calls, reversed(totals))
        self.assertEqual([(r["throughCalls"], r["fasterFrom"]) for r in calls],
                         [(16, 4), (4, None), (None, None)])
        with self.assertRaisesRegex(ValueError, "unmatched"):
            collate.add_crossovers(calls, [dict(totals[0], target="x64")])

    def test_archive_retains_only_selected_paired_effects_for_additional_references(self):
        archive = collate.Archive()
        row = dict(host="native", guest="guest", policy="trained", reference="module", rounds=8,
                   warmNsPct=-12, warmNsLow=-19, warmNsHigh=-5, instructionsPct=None)
        archive.relative("arm", "pgo", [row, dict(row, policy="module")], {"trained"})
        result, = archive.tables["relative"]
        self.assertEqual(result, dict(target="arm", group="pgo", host="native", case="guest", policy="trained",
                                      reference="module", rounds=8, metric="warmNs", pct=-12, low=-19, high=-5))

    def test_comparisons_pair_trials_and_leave_absent_counters_blank(self):
        baseline = [dict(warmNs=n, instructions=0) for n in (100, 200, 400, 800)]
        other = [dict(warmNs=n, instructions=500) for n in (50, 100, 200, 400)]
        result = measure.summary(dict(vm=baseline, kotlin=other))["kotlin"]
        self.assertEqual(result["warmNs"]["median"], 150)
        for pct in result["warmNs"]["paired"]:
            self.assertAlmostEqual(pct, -50)
        self.assertIsNone(result["instructions"]["paired"])

    def test_archived_entry_trials_check_sums_and_pair_before_averaging(self):
        checker = archive_check
        key = dict(target="test", group="entry", host="native", case="scalar", sha256="d")
        names = ["vm", "portable"]
        group = SimpleNamespace(policies=" ".join(names))
        fields = checker.REPORTS["entry"][1]
        rows = []
        summaries = []
        for factor, name in enumerate(names, 1):
            values = {m: (2 if "Continue" in m else 1) * factor for m in fields}
            common = dict(**key, policy=name, snapshotSha256="s", entries="1")
            for r, scale in enumerate((1, 2, 4, 8)):
                rows.append(dict(common, round=str(r), position=str(measure.order(names, r).index(name)),
                                 **{k: str(v * scale) for k, v in values.items()}))
            medians = {k: str(v * 3) for k, v in values.items()}
            changes = {m + suffix: str(100 * (factor - 1))
                       for m in fields for suffix in ("Pct", "Low", "High")}
            summaries.append(dict(common, rounds="4", **medians, **changes))

        def verify():
            series, = checker.series_by_case(rows, None)
            checker.check_series("entry", *series, group, checker.indexed(summaries), collate.Archive())

        verify()
        rows[0]["coldContinueNs"] = "1"
        with self.assertRaisesRegex(ValueError, "coldContinueNs"):
            verify()
        rows[0]["coldContinueNs"] = "2"
        rows[0]["snapshotSha256"] = "different"
        with self.assertRaisesRegex(ValueError, "snapshotSha256"):
            verify()
        rows[0]["snapshotSha256"] = "s"
        for field in fields:
            rows[0][field], rows[1][field] = rows[1][field], rows[0][field]
        with self.assertRaisesRegex(ValueError, "Low"):
            verify()

    def test_archive_treats_absent_counters_separately_from_zero_or_corruption(self):
        def measure_counter(*values):
            return archive_check.measurements([dict(cost=v) for v in values], "cost")

        self.assertEqual(measure_counter("", ""), [])
        self.assertEqual(measure_counter("0", "0"), [0, 0])
        for invalid in ("", "nan", "inf", "-1"):
            with self.assertRaises(ValueError):
                measure_counter("1", invalid)
        self.assertEqual(archive_check.effects([], [3, 5]), (None,) * 3)

    def test_jit_cache_matches_only_requested_roots_on_the_same_module(self):
        layout = dict(sha256="one", function="2", body="5", classBytes="14", path="1.2", entries="5@0 7@0")
        nested = dict(layout, body="7", entries="7@0", classBytes="9", path="1.2.3")
        survey = [dict(guest="sample", sha256="one", jvm="2")]
        sizes = archive_check.class_sizes(survey, [layout, nested])
        outer = dict(layout, first="build", group="jit")
        archive_check.check_cache_bytes([outer], sizes, "14")
        closed = dict(outer, group="jit-closed", first="NoClosedLoop")
        archive_check.check_cache_bytes([closed], sizes, "0")
        with self.assertRaisesRegex(ValueError, "retained"):
            archive_check.check_cache_bytes([outer], sizes, "23")
        with self.assertRaisesRegex(ValueError, "missing"):
            archive_check.check_cache_bytes([dict(outer, sha256="two")], sizes, "14")
        with self.assertRaisesRegex(ValueError, "eligible"):
            archive_check.check_cache_bytes([dict(outer, first="UnsupportedBody")], sizes, "0")
        for bad in ([layout, layout], [layout], [layout, dict(nested, entries="5@0")]):
            with self.assertRaises(ValueError):
                archive_check.class_sizes(survey, bad)

    def test_request_trace_requires_paid_hits_prechecked_declines_and_their_exact_sites(self):
        sites = {(3, 5): "build", (4, 6): "UnsupportedBody", (7, 9): "build"}
        repeated = {"stock": {(3, 5): "hit", (4, 6): "UnsupportedBody", (7, 9): "hit"},
                    "bounded": {(3, 5): "hit", (4, 6): "remembered", (7, 9): "hit"},
                    "precheck": {(4, 6): "pruned", (3, 5): "hit", (7, 9): "hit"}}
        repeated["disabled"] = repeated["stock"]
        trace = list(retry.site_rows("jvm", "scroll", "guest", "jit", sites, repeated))
        self.assertEqual([row["precheckPosition"] for row in trace], [1, 0, 2])
        trace = [{k: str(v) for k, v in row.items()} for row in trace]
        run = {p: (i, dict(firstRegister="14", reusedRegister="12" if p == "precheck" else "14",
                           requests="3", regions="2", declines="1", reasons="UnsupportedBody=1",
                           skipped="1" if p in ("bounded", "precheck") else "0"))
               for i, p in enumerate(repeated)}
        archive_check.check_sites(trace[0], trace, run)
        for index, changed in ((0, dict(first="UnsupportedBody")), (1, dict(precheckPosition=3)),
                               (0, dict(function=4, body=6)), (1, dict(bounded="hit")),
                               (2, dict(precheck="pruned")), (1, dict(disabled="remembered"))):
            bad = [row.copy() for row in trace]
            bad[index].update(changed)
            with self.assertRaises(ValueError):
                archive_check.check_sites(trace[0], bad, run)
        for a, b in ((0, 2), (0, 1)):
            bad = [row.copy() for row in trace]
            bad[a]["precheckPosition"], bad[b]["precheckPosition"] = (
                bad[b]["precheckPosition"], bad[a]["precheckPosition"])
            with self.assertRaisesRegex(ValueError, "reordered"):
                archive_check.check_sites(trace[0], bad, run)
        run["stock"][1]["regions"] = "1"
        with self.assertRaisesRegex(ValueError, "regions"):
            archive_check.check_sites(trace[0], trace, run)

    def test_store_archive_checks_timings_order_and_independent_confirmation(self):
        names = ["original-vm", "original", *retry.POLICIES]
        rows = []
        summaries = {}
        identity = dict(host="jvm", group="jit", case="kotlin", stores="8", sha256="module",
                        source="5", compiled="0", kernels="0", entries="0", exits="0", regions="0", bytes="0",
                        requests="0", declines="0", skipped="0", firstRegister="1", reusedRegister="1", reasons="")
        for i, name in enumerate(names):
            totals = {f"total{n}Ns": str(5 * n) for n in (1, 2, 4, 8)}
            values = dict(identity, policy=name, process="50", processCpuNs="37", instructions="210",
                          rss="40", totalNs="40", firstNs="5", repeatNs="35", linkNs="7", runNs="26")
            for r in range(4):
                pos = measure.order(names, r).index(name)
                rows.append(dict(values, **totals, round=str(r), position=str(pos), startedNs=str(100 + r * 7 + pos)))
            changes = {metric + k: "0" for metric in retry.METRICS for k in ("Pct", "Low", "High")}
            for base in names[:max(1, i)]:
                summaries["jit", "jvm", "kotlin", name, base] = dict(values, rounds="4", **changes)

        def verify(after=0):
            series, = archive_check.series_by_case(rows, None)
            digests = {measure.GUESTS.get("kotlin", "kotlin"): "module"}
            published = summaries.copy()
            last = archive_check.store_series(*series, published, digests, after)
            self.assertEqual(published, {})
            return last

        with self.assertRaisesRegex(ValueError, "reused process"):
            verify(verify())
        for key, value in (("totalNs", "39"), ("linkNs", "10"), ("reasons", "unknown"), ("startedNs", "102")):
            with patch.dict(rows[0], {key: value}), self.assertRaises(ValueError):
                verify()
        summaries["jit", "jvm", "kotlin", "bounded", "disabled"]["instructionsHigh"] = "0.1"
        with self.assertRaisesRegex(ValueError, "instructionsHigh"):
            verify()

    def test_confirm_delayed_uses_fresh_timings_and_rechecks_prior_proof(self):
        group = ("jvm", "coremark", "jit")
        other = ("jvm", "coremark", "jit-closed")
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            args = SimpleNamespace(output=root / "confirmation", repeat_delayed=root / "first", resume=False)
            source = args.repeat_delayed.joinpath(*group)
            source.mkdir(parents=True)
            data = ["host,case,group,sha256,policy,round,position,process,processCpuNs"]
            for name in (group, other):
                for r in range(4):
                    for i, policy in enumerate(measure.order(["vm", "stock"], r)):
                        wall = 4 if name == group and r == 1 and i == 0 else 1
                        data.append(f"jvm,coremark,{name[2]},digest,{policy},{r},{i},{wall}000000000,1000000000")
            (args.repeat_delayed / "retry-processes.csv").write_text("\n".join(data))
            for p in ("original-vm", "original", *retry.POLICIES):
                (source / f"{p}-proof.log").write_text(p)
                (source / f"{p}-proof.process.json").write_text("receipt")
            (source / "settings.json").write_text("original")
            (source / "arms.json").write_text("seven")
            (source / "0-vm.log").write_text("measurement")
            self.assertEqual(retry.confirm(args, [other]), [])
            self.assertFalse(args.output.exists())
            self.assertEqual(retry.confirm(args, [other, group]), [group])
            target = args.output.joinpath(*group)
            self.assertFalse((target / "0-vm.log").exists())
            self.assertEqual((target / "stock-proof.log").read_text(), "stock")
            self.assertFalse(args.output.joinpath(*other).exists())
            with self.assertRaises(ValueError):
                retry.confirm(args, [group])
            args.resume = True
            self.assertEqual(retry.confirm(args, [group]), [group])
            (target / "arms.json").write_text("changed")
            with self.assertRaisesRegex(ValueError, "different confirmation inputs"):
                retry.confirm(args, [group])
            args.output = args.repeat_delayed
            with self.assertRaisesRegex(ValueError, "separate directory"):
                retry.confirm(args, [group])
