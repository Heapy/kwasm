import hashlib
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "optimizing"))
import budget_check
import checkpoint
import fixed
import policy
from jfr_cost import classifier, register_lines, smap


class CostModelTest(unittest.TestCase):
    def test_replay_rounds_each_estimate_before_publishing_the_residual(self):
        with TemporaryDirectory() as folder:
            root = Path(folder)
            trial = root / "coremark-jvm"
            trial.mkdir()
            (root / "coremark.wasm").write_bytes(b"guest")
            guest = ["jvm", "coremark", hashlib.sha256(b"guest").hexdigest()]
            names = ("frequency", "closed", "entries", "cold", "savings", "weighted")
            policy.write_table(root / "choices.csv", "host case sha256 budget policy mask bytes savedNs startupNs",
                               [[*guest, 32, name, 1, 21, 10.7, 3] for name in names])
            policy.write_table(trial / "results.csv", "host case sha256 policy reference metric median pct low high",
                               [[*guest, name, ref, metric, 100, 0, -1, 1]
                                for name, ref in [("vm", "original"), ("take-1", "vm")]
                                for metric in ("warmNs", "firstNs")])
            policy.write_table(trial / "processes.csv", "host case sha256 policy round warmNs firstNs",
                               [[*guest, "vm", i, 100, 100] for i in range(4)] +
                               [[*guest, "take-1", i, 99.75, 99 + i % 2] for i in range(4)])
            args = SimpleNamespace(cases=["coremark"], hosts=["jvm"], plan=root, inputs=root, output=root,
                                   original=root, build=root, java="java", rounds=4, max_calls=32, mode="steady",
                                   separate_coverage=False, coverage_only=False, report=True)
            with patch.object(policy.subprocess, "run"):
                policy.replay(args)
            rows = budget_check.records(root / "prediction.csv")
            self.assertEqual(len(rows), len(names) * 2)
            for row in rows:
                terms = budget_check.split_error(row, 10.7, 10.7, 10.7, 3)
                expected = 11 if row["metric"] == "warmNs" else 8
                self.assertEqual(sum(terms[:3]), expected)

    def test_error_split_charges_setup_once_and_keeps_stored_forecasts(self):
        def row(metric, predicted, observed):
            return dict(metric=metric, predictedSavingNs=predicted, observedSavingNs=observed,
                        errorNs=predicted - observed, vmNs=100)
        # 10 ns saved on training input, 6 on cold replay, 8 warm. Pay 3 ns only once.
        prices = (10, 6, 8, 3)
        self.assertEqual(budget_check.split_error(row("warmNs", 10, 9), *prices), [2, 0, -1, 1, 1])
        self.assertEqual(budget_check.split_error(row("firstNs", 7, 0), *prices), [2, 2, 3, 7, 3])
        self.assertEqual(budget_check.split_error(row("total4Ns", 37, 21), *prices), [8, 2, 6, 16, 6])
        with self.assertRaisesRegex(ValueError, "forecast"):
            budget_check.split_error(row("total4Ns", 40, 21), *prices)

    def test_first_profile_requires_paid_entries_and_identical_fuel_across_meter_modes(self):
        row = dict(host="jvm", case="coremark", policy="take-7", sha256="x", source="99", compiled="50",
                   entries="10", exits="4", kernels="0")
        paid = {("jvm", "coremark", "7"): dict(row, mask="7", total="99", paid="50")}
        budget_check.match_first(paid, [row, dict(row, case="fuel")])
        for change in (dict(source="98"), dict(compiled="51"), dict(exits="2"), dict(sha256="y"),
                       dict(kernels="1"), dict(policy="take-9")):
            with self.assertRaisesRegex(ValueError, "different cold"):
                budget_check.match_first(paid, [row, dict(row, case="fuel", **change)])
        with self.assertRaisesRegex(ValueError, "incomplete"):
            budget_check.match_first(paid, [])

    def test_selection_bounds_respect_bytes_and_nested_paths(self):
        def row(index, path, size=1):
            return dict(site=path, position=index, bytes=size)
        rows = [row(0, "4/1"), row(1, "4/1.3"), row(2, "4/10"), row(3, "5/-", 2)]
        choices = budget_check.portfolios(rows, 2)
        self.assertEqual(set(choices), {(0, 0), (1, 1), (2, 1), (4, 1), (5, 2), (6, 2), (8, 2)})
        self.assertEqual(budget_check.portfolios([row(0, "4/2.1"), row(1, "4/-")], 2),
                         [(0, 0), (1, 1), (2, 1)])
        for bad in ([row(0, "4/1"), row(1, "4/1")], [row(1, "4/-")], [row(0, "4/-", 0)], rows * 5):
            with self.assertRaises(ValueError):
                budget_check.portfolios(bad, 9)

    def test_observed_mix_keeps_dispatch_and_shared_costs_once(self):
        choices = [dict(site="a", kind="scalar"), dict(site="b", kind="managed")]
        hits = {"a": (3, 10, 2, 0), "b": (1, 15, 1, 0)}
        self.assertEqual(policy.source_work(choices, hits), [0, 10, 15])
        row = dict(mask=3, entries=4, exits=3, exitOpcodes="20=2,15=1", paid=25,
                   fromRegister=0, fromScalar=10, fromManaged=15)
        rates = [1, 2, 3, 4, 5, 6, 7, 8, 9]
        self.assertEqual(budget_check.costs(rates, budget_check.mix(row)), (65, -16, -19, -9))
        site = dict(zip(policy.FEATURES, [0, 10, 0, -3, 0, -2, 0, 0, 0]))
        site.update(prepareNs=4, bindNs=2)
        self.assertEqual(budget_check.estimate([site, site], rates, 2, 1, 3), 2 * (-4 - 4 - 9) - 13)
        self.assertEqual(budget_check.estimate([site], rates, 1, 99, 0), 0)
        for changes in (dict(fromRegister=1), dict(mask=0), dict(entries=2), dict(exitOpcodes="20=2")):
            with self.assertRaisesRegex(ValueError, "audit totals"):
                budget_check.mix(dict(row, **changes))

    def test_training_replay_checks_identity_and_reporting_never_launches(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            guest, runtime, log = root / "kotlin.wasm", root / "host", root / "trial.txt"
            args = SimpleNamespace(inputs=root, report=True)
            guest.write_bytes(b"module")
            runtime.write_bytes(b"binary")

            def capture():
                policy.run(args, "native", "kotlin-echo", log, "tier-vm", 1)

            def respond(*args, stdout, **kwargs):
                stdout.write("measured")

            with patch.object(policy, "command", return_value=[str(runtime)]), \
                    patch.object(policy.subprocess, "run", side_effect=respond) as run:
                with self.assertRaisesRegex(ValueError, "missing training receipt"):
                    capture()
                args.report = False
                capture()
                capture()
                for path in (runtime, guest, log):
                    raw = path.read_bytes()
                    path.write_bytes(raw + b"!")
                    with self.assertRaisesRegex(ValueError, "changed"):
                        capture()
                    path.write_bytes(raw)
                args.report = True
                runtime.unlink()
                capture()
                run.assert_called_once()

    def test_savings_pair_processes_by_round(self):
        processes = [
            {"round": r, "policy": arm, "time": t}
            for arm, times in (("vm", [110, 30, 60]), ("take-1", [100, 20, 90]))
            for r, t in enumerate(times)
        ]
        self.assertEqual(10, policy.paired_saving(processes[::-1], "take-1", "time", 3))
        for bad in (processes[:-1], [*processes, processes[-1]], [*processes[:-1], dict(processes[-1], time="nan")]):
            with self.assertRaises(ValueError):
                policy.paired_saving(bad, "take-1", "time", 3)

    def test_strategy_comparison_reuses_aliases_and_compares_pairs_directly(self):
        names = ("frequency", "closed", "entries", "cold", "savings", "weighted")
        picks = [dict(policy=name, budget="40", mask=str(mask), bytes=str(4 * mask))
                 for name, mask in zip(names, (3, 0, 3, 0, 7, 0))]
        keyed = {
            ("take-3", "warmNs", "vm"): dict(pct=8, low=4, high=11),
            ("take-7", "warmNs", "vm"): dict(pct=-20, low=-30, high=-15),
            ("take-7", "warmNs", "take-3"): dict(pct=-26, low=-32, high=-18),
            ("vm", "warmNs", "take-3"): dict(pct=-7, low=-10, high=-4),
        }
        choices = policy.selected_strategies(picks)
        observed = {(row[0], row[3]): row[-4:] for row in policy.strategy_effects(choices, keyed, "warmNs")}
        self.assertEqual(len(observed), 10)
        self.assertEqual(observed["savings", "frequency"], [0, -26, -32, -18])
        self.assertEqual(observed["savings", "closed"], [0, -20, -30, -15])
        self.assertEqual(observed["entries", "frequency"], [1, "", "", ""])
        self.assertEqual(observed["cold", "closed"], [1, "", "", ""])
        for bad in (picks[:-1], [*picks, picks[0]], [dict(picks[0], bytes="11"), *picks[1:]],
                    [*picks[:-1], dict(picks[-1], mask="9", bytes="41")],
                    [*picks[:-1], dict(picks[-1], budget=41)]):
            with self.assertRaises(ValueError):
                policy.selected_strategies(bad)

    def test_reuse_needs_unbroken_evidence_to_the_last_sample(self):
        self.assertEqual(4, policy.faster_from([(1, -3), (2, 0), (4, -2), (8, -1)]))
        self.assertIsNone(policy.faster_from([(1, -2), (2, 0.1)]))

    def test_live_checkpoint_must_resume_only_the_unemitted_suffix(self):
        prefix = "LINK hash=abc setupNs=60\n"
        source = (prefix + "PARK result=71 bytes=97 entries=5 fuel=8 pauseNs=15 captureNs=21 sameStoreNs=18\n"
                  "PREFIX af.b3\nSUFFIX 33.44\n")
        control, costs, hits = checkpoint.parse(source, "abc", "park", "park-aot")
        self.assertEqual((96, 5), (costs["totalNs"], hits))
        vm = prefix + "CONTINUE entries=0 fuel=8 restoreNs=13 resumeNs=19\nSUFFIX 33.44\n"
        self.assertEqual(92, checkpoint.parse(vm, "abc", "continue", "vm", control)[1]["totalNs"])
        for bad in [vm.replace("33.", "af33."), vm.replace("44", "00"), vm.replace("fuel=8", "fuel=5"),
                    vm.replace("entries=0", "entries=1")]:
            with self.assertRaises(ValueError):
                checkpoint.parse(bad, "abc", "continue", "vm", control)
        with self.assertRaises(ValueError):
            checkpoint.parse(vm, "abc", "continue", "park-shared", control)

    def test_completed_and_missing_work_never_create_savings_by_changing_coverage(self):
        baseline = {"3/": (4, 10, 0, 0), "12/1": (41, 98, 3, 0)}
        fixed.compare(baseline, {"3/": (4, 10, 0, 0)})
        for bad in [{}, {"3/": (4, 11, 0, 0)}, {"3/": (3, 10, 0, 0)}, {"7/": (4, 10, 0, 0)}]:
            with self.assertRaises(ValueError):
                fixed.compare(baseline, bad)

    def test_register_attribution_covers_call_and_all_backedge_polls(self):
        core = Path(__file__).resolve().parents[2] / "wasm-core/src/wasm/core"
        lines = (core / "RegisterExecution.kt").read_text().splitlines()
        costs = register_lines(core)
        polls = [costs.get(i) for i, line in enumerate(lines, 1)
                 if "nextCharge(signals," in line and "fun " not in line]
        self.assertGreaterEqual(len(polls), 4)
        self.assertEqual(set(polls), {"checkpoint"})
        jumps = [costs.get(i + 1) for i, line in enumerate(lines, 1)
                 if line.strip() == "pc = target" and lines[i].strip() == "continue"]
        self.assertGreaterEqual(len(jumps), 2)
        self.assertEqual(set(jumps), {"register-branch"})
        for anchor, category in [("val pos = pc * RegisterOp.WIDTH", "register-decode"),
                                 ("RegisterOp.LOAD_TREE ->", "register-memory"), ("ScalarOp.CALL ->", "register-call"),
                                 ("ScalarOp.NUMERIC ->", "numeric"), ("ScalarOp.JUMP, ScalarOp.IF_TRUE", "register-branch")]:
            line, = [i for i, text in enumerate(lines, 1) if anchor in text]
            self.assertEqual(costs[line], category)

    def test_hidden_classes_are_attributed_before_their_runtime_callers(self):
        core = Path(__file__).resolve().parents[2] / "wasm-core/src/wasm/core"
        classify = classifier(SimpleNamespace(read=lambda name: b""), core)
        transition = "io/heapy/kwasm/CompiledFrame.enter"
        for owner in ("io.heapy.kwasm.compiler.Wasm_module_4_2+0x80010ced00/891",
                      "io/heapy/kwasm/compiler/Wasm_module_4_2/0x00000000001A",
                      "io/heapy/kwasm/compiler/Wasm_module_4_2"):
            self.assertEqual("generated", classify([owner + ".run", transition], [-1, 21]))
        self.assertEqual("generated-transition", classify(["other.Wasm_0.run", transition], [-1, 21]))
        self.assertEqual("numeric", classify(["io/heapy/kwasm/NumericHelpersKt.idiv"], [11]))
        self.assertEqual("stack", classify(["java/util/Arrays.fill", "io/heapy/kwasm/RuntimeValueStack.clear"], [3, 5]))

    def test_jvm_samples_follow_the_inlined_operation_and_control_dispatch(self):
        core = Path(__file__).resolve().parents[2] / "wasm-core/src/wasm/core"
        lines = (core / "Interpreter.kt").read_text().splitlines()
        encoded = (f"SMAP\nInterpreter.kt\nKotlin\n*S Kotlin\n*F\n+ 1 Interpreter.kt\nio/Interpreter\n"
                   f"+ 2 NumericInstructions.kt\nio/NumericInstructionsKt\n*L\n1#1,{len(lines)}:1\n14#2:9999\n*E\n")
        classify = classifier(SimpleNamespace(read=lambda name: encoded.encode()), core)
        method = ["io/heapy/kwasm/Interpreter.runChecked"]
        self.assertEqual("numeric", classify(method, [9999]))
        for anchor, category in [("0xFB -> execGc", "reference"), ("if (executeIrControl(", "interpreter-control"),
                                 ("in 0x28..0x35 -> execLoad", "memory"), ("in 0x45..0xC4 ->", "numeric")]:
            line, = [i for i, text in enumerate(lines, 1) if anchor in text]
            self.assertEqual(category, classify(method, [line]))

    def test_jvm_source_map_follows_primary_inlined_lines(self):
        encoded = (b"classSMAP\ntest.kt\nKotlin\n*S Kotlin\n*F\n+ 1 test.kt\norg/Test\n+ 2 other.kt\norg/Other\n"
                   b"*L\n1#1,2:1\n80#2:3\n*S KotlinDebug\n*F\n+ 1 test.kt\norg/Test\n*L\n1#1:3,2\n*E\n")
        self.assertEqual({1: ("test.kt", 1), 2: ("test.kt", 2), 3: ("other.kt", 80)}, smap(encoded))

    def test_shared_overhead_and_exit_kinds_have_a_single_charge(self):
        visits = [(16, 3), (18, 7), (17, 7), (20, 2), (13, 11), (15, 4), (0x28, 1)]
        one = policy.feature_row("managed", 71, 35, visits)
        two = policy.feature_row("register", 442, 1, [])
        sites = [{"features": one}, {"features": two}]
        self.assertEqual([442, 0, 71, -36, -10, -9, -15, -1, -1], policy.union(sites, 3))
        with self.assertRaises(ValueError):
            policy.union(sites, 4)
        prices = policy.fit([(one, -10), (two, 8), (policy.union(sites, 3), -20)])
        self.assertTrue(all(x >= 0 for x in prices[3:]))
        self.assertGreater(prices[0], 0)
        self.assertLess(prices[2], 0)

    def test_calibration_rejects_an_untaken_compiled_arm(self):
        digest = "f" * 64
        source = {"RESULT": [["40", "40", "13"]], "PROFILE": [[digest, "0", "0"]]}
        with TemporaryDirectory() as temp:
            path = Path(temp) / "trace"
            path.write_text(f"""kwasm-profile-1 {digest}
0 1 4
INPUT example 13 40
SITE 0 0/1 314 false register
kwasm-regions-1 {digest}
r 0/1 Source 0 0 5 5 40 -
execution
r 0/1 Compiled 0 0 3 2 38 4=1,5=2
x 1/ 1 16 1
c 0/1 0 20 1 - l0=1
""")
            sample = policy.trace(path, digest, source)
            self.assertEqual([38, 0, 0, -3, -1, 0, 0, 0, 0], sample["sites"][0]["features"])
            self.assertEqual("kwasm-profile-1 " + digest + "|0 1 4", sample["sparse"])
            self.assertEqual(1, len(sample["guards"]))
            trial = Path(temp) / "trial"
            text = "SHARED 300\nPAIR 1 3 250 220\nPAIR 1 3 300 270\nCOST 1 305 1 18 13\n"
            trial.write_text(text)
            (row, gain), = policy.calibration([trial], sample, 2, 3)
            self.assertEqual(10, gain)
            self.assertEqual(-1, row[-1])
            for bad in [text.replace("18", "0"), text.replace("13", "666"), text.replace(" 250", " 0")]:
                trial.write_text(bad)
                with self.assertRaises(ValueError):
                    policy.calibration([trial], sample, 2, 3)

    def test_sensitivity_rescales_the_same_pairs_without_reordering_the_arms(self):
        site = {"features": policy.feature_row("scalar", 100, 1, [])}
        sample = {"sites": [site], "deltas": {1: 0.0}, "pairs": [
            (0, 1, 0, 1, 2, 200, 150), (1, 1, 0, 0, 2, 600, 450),
        ]}
        for split, expected in ((0, 25), (1, 75), ("relative", 50)):
            (row, gain), = policy.sensitivity_rows(sample, split)
            self.assertEqual(expected, gain)
            self.assertEqual(policy.union([site], 1), row)
        with self.assertRaises(ValueError):
            policy.sensitivity_rows(sample, 2)

    def test_splits_hold_out_own_vm_price_and_measurement(self):
        samples = {"task": {"sites": [{"features": policy.feature_row("scalar", 200, 1, [])}],
                            "deltas": {1: 50.}, "pairs": [
                                (0, 1, 0, 1, 2, 200, 150), (1, 1, 0, 0, 2, 600, 450),
                            ]}}
        (row, gain), = policy.weighted_rows(samples)
        self.assertEqual(0.25, gain)
        self.assertEqual(1., row[1])
        first, second = policy.fit_check(samples, 2)
        self.assertEqual(["task", 1, 0, 100, 25, 75], first[:6])
        self.assertEqual(["task", 1, 1, 300, 75, 25], second[:6])
        samples["task"]["pairs"][0] = (0, 1, 0, 1, 2, 8000, 9000)
        modified, _ = policy.fit_check(samples, 2)
        self.assertEqual(first[5:], modified[5:])
        with self.assertRaises(ValueError):
            list(policy.fit_check(samples, 3))

    def test_unseen_input_can_miss_but_cannot_replace_the_chosen_region(self):
        sites = [dict(position=0, site="4/2", kind="scalar", entry="-8", scalar="75")]
        hot = {"4/2": (8, 75, 4, 0)}
        policy.check_mask(sites, 1, hot, False)
        policy.check_mask(sites, 1, {}, True)
        policy.check_mask(sites, 0, {}, False)
        for mask, counts, held in [(1, {}, False), (1, {"4/2": (8, 74)}, False), (2, {}, True),
                                   (0, hot, True), (1, {"4/3": (8, 75)}, True)]:
            with self.assertRaises(ValueError):
                policy.check_mask(sites, mask, counts, held)

    def test_budget_and_closed_filter_apply_to_replay(self):
        sites = [{"size": 73, "closed": "false"}]
        text = "".join(f"PICK {label} {mask} {mask * 73} {mask * 149.0} {mask * 40.0}\n"
                       for label, mask in zip(("frequency", "closed", "entries", "savings", "cold"), (1, 0, 1, 1, 1)))
        self.assertEqual(5, len(policy.choices(text, sites, 73)))
        for bad, budget in [(text, 70), (text.replace("closed 0 0", "closed 1 73"), 257),
                            (text + "PICK cold 1 73 149 40\n", 73)]:
            with self.assertRaises(ValueError):
                policy.choices(bad, sites, budget)
