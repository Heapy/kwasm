import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from service_cost import GUESTS, METRICS, MODES, comparable, controls, effects, verify


class ServiceCostTest(unittest.TestCase):
    def test_preflight_requires_each_image_and_the_same_post_request_fuel(self):
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            request = {}
            for case, name in GUESTS.items():
                guest = case.encode()
                (folder / name).write_bytes(guest)
                (folder / f"http-{case}.bin").write_bytes(b"state")
                request[name] = dict(sha256=hashlib.sha256(guest).hexdigest(), before=55, after=41, calls=3,
                                     final=hashlib.sha256(b"result").hexdigest())
            (folder / "http-requests.json").write_text(json.dumps(request))
            proof = controls(folder, folder)
            first = proof["p2"]
            done = "FINAL 55 41 " + first["final"]
            image = "IMAGE " + hashlib.sha256(b"state").hexdigest()
            verify([done, "SNAPSHOT 0"], "live", first)
            for mode in ("save", "restore"):
                verify([done, image, "SNAPSHOT 5"], mode, first)
                for bad in ([done, "SNAPSHOT 5"], [done.replace("41", "40", 1), image, "SNAPSHOT 5"],
                            [done, image + "0", "SNAPSHOT 5"], [done, image, "SNAPSHOT 0"]):
                    with self.assertRaises(ValueError):
                        verify(bad, mode, first)
            (folder / GUESTS["p2"]).write_bytes(b"modified")
            with self.assertRaises(ValueError):
                controls(folder, folder)

    def test_service_comparison_allows_a_new_format_and_requires_identical_guest_work(self):
        def proof(**values):
            return {p: dict(sha256=p, before=45, after=31, imports="trace", calls=8, **values) for p in GUESTS}
        control = proof(final="old", image="bytes1", size=5)
        fresh = proof(final="new", image="bytes2", size=6)
        comparable(fresh, control)
        for key in ("sha256", "before", "after", "imports", "calls"):
            wrong = proof()
            wrong["p2"][key] = "changed"
            with self.assertRaisesRegex(ValueError, key):
                comparable(fresh, wrong)
        modes = {name: [dict.fromkeys(METRICS, 10) for _ in range(4)] for name in MODES}
        modes.update({"previous-" + name: [dict.fromkeys(METRICS, 20) for _ in range(4)] for name in MODES})
        prior = [r for r in effects("jvm", "p2", modes) if r["reference"].startswith("previous-")]
        self.assertEqual(len(MODES) * len(METRICS), len(prior))
        for row in prior:
            self.assertEqual(("previous-" + row["mode"], -50, -10),
                             (row["reference"], row["pct"], row["delta"]))

    def test_restore_keeps_both_the_live_and_capture_only_references(self):
        series = {mode: [dict.fromkeys(METRICS, cost) for _ in range(4)]
                  for mode, cost in zip(MODES, (2, 4, 6))}
        series["live"][0]["warmInstructions"] = 0
        rows = list(effects("native", "p3", series))
        self.assertNotIn("warmInstructions", {r["metric"] for r in rows})
        amounts = {r["reference"]: (r["delta"], r["pct"]) for r in rows
                   if r["mode"] == "restore" and r["metric"] == "warmNs"}
        self.assertEqual({"live": (4, 200), "save": (2, 50)}, amounts)
        series["restore"].pop()
        with self.assertRaises(ValueError):
            list(effects("native", "p3", series))
