from hashlib import sha256
import json
import struct
import sys
import tempfile
from types import SimpleNamespace
from unittest.mock import patch
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "compiler-plugin"))
from compiler import bind_series, check_prefix, library_digest, write_csv, check_invocation, check_work, diagnostics, invocation, labels, spans
from continuation import account


def graph(*edges):
    offsets = [len(edges) + 2]
    targets = []
    for children in edges:
        targets.extend(children)
        offsets.append(offsets[-1] + len(children))
    words = [len(edges), *offsets, *targets]
    return struct.pack(f"<{len(words)}i", *words)


class CompilerPluginTest(unittest.TestCase):
    def test_bound_order_checks_the_library_which_wat_compiles_against(self):
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            compiler = folder / "konan/lib/kotlin-native-compiler-embeddable.jar"
            compiler.parent.mkdir(parents=True)
            compiler.write_bytes(b"compiler")
            library = folder / "core/out.klib"
            library.parent.mkdir()
            library.write_bytes(b"types")
            (folder / "wat").mkdir()
            (folder / "wat/out.klib").write_bytes(b"result")
            args = SimpleNamespace(action="measure", work=folder, konan=folder, java=sys.executable, rounds=4)
            arms = ["plain", "collect", "plugin"]
            digest = bind_series(args, "wat", arms)
            self.assertEqual(digest, sha256(b"result").hexdigest())
            self.assertEqual(digest, library_digest(folder / "wat/audited.klib"))
            orders = json.loads((folder / "wat/timing.json").read_text())["orders"]
            for i, sequence in enumerate(orders):
                for position, arm in enumerate(sequence):
                    (folder / f"wat/{i}-{arm}.json").write_text(json.dumps(
                        dict(library=digest, startedNs=100 + i * len(arms) + position)))
            args.action = "report"
            bind_series(args, "wat", arms)
            with self.assertRaisesRegex(ValueError, "changed settings"):
                bind_series(args, "wat", arms[::-1])
            with self.assertRaisesRegex(ValueError, "missing launch schedule"):
                bind_series(args, "core", arms)
            library.write_bytes(b"new types")
            with self.assertRaisesRegex(ValueError, "changed settings"):
                bind_series(args, "wat", arms)

    def test_resuming_never_backfills_a_timed_slot_or_accepts_a_changed_library(self):
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            orders = [["a", "b"], ["b", "a"]]
            def save(index, name, stamp, product="one"):
                (folder / f"{index}-{name}.json").write_text(json.dumps(dict(startedNs=stamp, library=product)))

            save(0, "a", 1)
            check_prefix(folder, orders, "one", False)
            with self.assertRaisesRegex(ValueError, "missing"):
                check_prefix(folder, orders, "one", True)
            save(1, "b", 3)
            with self.assertRaisesRegex(ValueError, "out-of-order"):
                check_prefix(folder, orders, "one", False)
            save(0, "b", 2)
            save(1, "a", 3)
            with self.assertRaisesRegex(ValueError, "launch order"):
                check_prefix(folder, orders, "one", True)
            save(1, "a", 4, "two")
            with self.assertRaisesRegex(ValueError, "changed library"):
                check_prefix(folder, orders, "one", True)
            save(1, "a", 4)
            check_prefix(folder, orders, "one", True)
            with self.assertRaisesRegex(ValueError, "missing compiled library"):
                library_digest(folder / "out.klib")

    def test_replaying_compiler_tables_preserves_recorded_observations(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "table.csv"
            write_csv(path, [dict(a=3)])
            write_csv(path, [dict(a=3)], report=True)
            with self.assertRaisesRegex(ValueError, "differs"):
                write_csv(path, [dict(a=4)], report=True)
            self.assertEqual(path.read_bytes(), b"a\n3\n")

    def test_compiler_diagnostics_are_reparsed_during_report(self):
        output = "CYCLES nodes=3000 hash=77\ninfo: kwasm found 3 recursive groups\n"
        profile = "KWASM_PROFILE source=940 indexed=92\n"
        self.assertEqual(diagnostics("log", output, "plugin", False), dict(nodes=3000, hash=77))
        self.assertEqual(diagnostics("log", output + profile, "indexed", True)["work"],
                         dict(source=940, indexed=92))
        for mode, log in (("plugin", output + profile), ("plain", output), ("indexed", "CYCLES total=9")):
            with self.assertRaises(ValueError):
                diagnostics("log", log, mode, False)

    def test_compiler_control_and_timed_variant_leave_profiling_off(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict("os.environ", {"KWASM_PLUGIN_PROFILE": "1",
                                                                            "KWASM_PLUGIN_POLICY": "stale"}):
            root = Path(tmp)
            source = root / "wasm-wat/src"
            source.mkdir(parents=True)
            (source / "Guest.kt").write_text("fun f() = 0")
            args = SimpleNamespace(java="java", work=root, source=root, konan=root)
            for arm in ("plain", "collect", "plugin", "original", "indexed"):
                command, env = invocation(args, "wat", arm)
                self.assertNotIn("KWASM_PLUGIN_PROFILE", env)
                self.assertNotIn("KWASM_PLUGIN_CAPTURE", env)
                self.assertEqual("KWASM_PLUGIN_MODULE" in env, arm not in ("plain", "collect"))
                self.assertEqual(env.get("KWASM_PLUGIN_POLICY"), "indexed" if arm == "indexed" else None)
                base = root / "original" if arm == "original" else root
                self.assertEqual(f"-Xplugin={base / 'plugin.jar'}" in command, arm != "plain")
            _, env = invocation(args, "wat", "indexed", audit=True)
            self.assertEqual(env["KWASM_PLUGIN_PROFILE"], "tiers")
            self.assertEqual(Path(env["KWASM_PLUGIN_CAPTURE"]), root / "wat/audit-indexed")

    def test_extension_spans_exclude_absent_stages_and_cannot_exceed_process_time(self):
        metrics = dict(process=100, processCpuNs=200, rss=1, instructions=2, extractNs=2, loadNs=5,
                       decodeNs=10, analyzeNs=17, reportNs=1)
        self.assertIsNone(spans(metrics, "plain")["extensionNs"])
        self.assertEqual(spans(metrics, "collect")["extensionNs"], 3)
        self.assertIsNone(spans(metrics, "collect")["analyzeNs"])
        self.assertEqual(spans(metrics, "indexed")["extensionNs"], 35)
        with self.assertRaises(ValueError):
            spans(dict(metrics, analyzeNs=90), "indexed")

    def test_plugin_audit_requires_paid_entries_and_identical_fuel(self):
        control = dict(source=12, Source=10, Inline=2, InlineEntries=1)
        indexed = dict(control, Source=6, Indexed=4, IndexedEntries=1)
        source = check_work("source", dict(source=12, Source=12, remainder=0), None)
        self.assertEqual(check_work("plugin", dict(source=12, Inline=2, remainder=10), source), 12)
        with self.assertRaises(ValueError):
            check_work("source", dict(source=12, Source=11, remainder=1), source)
        with self.assertRaises(ValueError):
            check_work("indexed", dict(indexed, Indexed=6, remainder=-2), source)
        self.assertEqual(check_work("plugin", control, source), 12)
        self.assertEqual(check_work("indexed", indexed, source), 12)
        for arm, row in (("plugin", indexed), ("indexed", control), ("indexed", dict(indexed, IndexedEntries=0)),
                         ("indexed", dict(indexed, Source=5)), ("indexed", dict(indexed, source=13, Source=7))):
            with self.assertRaises(ValueError):
                check_work(arm, row, source)

    def test_compiler_requires_matching_graph_and_full_plugin_labels(self):
        captured = dict(nodes=10, edges=18, hash=-51, result=456)
        check_invocation("core", "plain", {}, captured)
        check_invocation("core", "collect", dict(captured, result=0), captured)
        for key in captured:
            changed = {**captured, key: 0}
            with self.assertRaisesRegex(ValueError, key):
                check_invocation("core", "original", changed, captured)
            if key != "result":
                with self.assertRaisesRegex(ValueError, key):
                    check_invocation("core", "collect", changed, captured)

    def test_counters_cannot_cancel_out_negative_charges(self):
        with self.assertRaisesRegex(ValueError, "negative"):
            check_work("plugin", dict(source=12, remainder=1, Register=12, Inline=-1), 12)

    def test_recorded_compilations_rebuild_exact_guest_replies(self):
        directory = Path(__file__).resolve().parents[1] / "compiler-plugin/inputs"
        manifest = json.loads((directory / "manifest.json").read_text())
        self.assertEqual({"core", "wat"}, set(manifest["cases"]))
        for name, metadata in manifest["cases"].items():
            raw = (directory / f"{name}.bin").read_bytes()
            self.assertEqual(metadata["graph"], sha256(raw).hexdigest())
            entries = labels(raw)
            self.assertEqual(metadata["nodes"], len(entries))
            self.assertEqual(metadata["groups"], len(set(entries) - {-1}))
            self.assertEqual(metadata["labels"], sha256(struct.pack(f"<{len(entries)}i", *entries)).hexdigest())

    def test_redispatch_elision_requires_same_work_and_actual_leaf_completions(self):
        data = dict(RESULT=[["8", "5", "41"]], REGION=[["0", "Inline", "2"]], EXIT=[], CALL=[], CACHE=[])
        trace = "CONTINUE\t12\t8\t1\t3"
        self.assertEqual(account(trace, data, data)["callRef"], 3)
        for output in ("", "CONTINUE\t0\t0\t0\t0", trace + "0", trace + "\n" + trace):
            with self.assertRaises(ValueError):
                account(output, data, data)
        with self.assertRaisesRegex(ValueError, "REGION"):
            account(trace, dict(data, REGION=[]), data)

    def test_components_use_the_lowest_node_and_omit_nonrecursive_singletons(self):
        # The call DAG runs from one cycle through a singleton into a second cycle.
        self.assertEqual([0, 0, 0, -1, 4, 4, 6, -1],
                         labels(graph([2], [0, 3], [1], [4], [5], [4], [6], [])))

    def test_deep_chain_does_not_depend_on_the_host_recursion_limit(self):
        chain = [[i + 1] for i in range(9999)]
        self.assertEqual([-1] * 10000, labels(graph(*chain, [])))
        self.assertEqual([0] * 10000, labels(graph(*chain, [0])))

    def test_invalid_edges_and_offsets_fail_before_reading_neighbors(self):
        for bad in [graph([1]), graph([-1]), graph([])[:-1], struct.pack("<4i", 1, 2, 4, 0),
                    struct.pack("<6i", 2, 4, 7, 6, 0, 1)]:
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                labels(bad)


if __name__ == "__main__":
    unittest.main()
