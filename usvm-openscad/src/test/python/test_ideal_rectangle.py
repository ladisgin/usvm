"""Check ideal CSG coverage of a Cartesian product of two binary64 intervals."""
import json
from math import inf, nextafter
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


INPUTS = {"y": {"real": [3, 5]}, "h": [2], "x": {"real": [1, 3]}}
CUBE = "cube([x,y,h]);"
PROBE = dict(kind="contains_box", min=[.25, .5, .5], max=[2, 4, 1.5])


class IdealRectangleTest(unittest.TestCase):
    def check(self, expected, *, body=CUBE, inputs=INPUTS, query=PROBE, budget=1, engine="ideal-csg", args=()):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "part.scad"
            path.write_text("x=1; y=1; h=1;\n" + body)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path,
                "--inputs", json.dumps(inputs), "--trig-mode", "interval",
                "--geometry-engine", engine, "--geometry", json.dumps(query),
                "--interval-max-boxes", str(budget), *args,
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        self.assertEqual(expected, (proc.returncode, report["status"]), report)
        if proc.returncode == 2:
            return report["reason"]
        self.assertNotIn("replay", report)
        domain = {name: inputs[name]["real"] for name in ("x", "y")}
        self.assertEqual(domain, report["continuousInputs"])
        analysis = report["analysis"]
        metrics = analysis["metrics"]
        self.assertLessEqual(metrics["boxesChecked"], budget)
        self.assertEqual((0, 0, 0), (metrics["pointsChecked"], metrics["geometryEvaluations"],
                                     metrics["geometryPointDecisions"]))
        cover = analysis["idealCoverage"]
        self.assertEqual(proc.returncode != 3, cover["complete"])
        self.assertEqual(cover["complete"], not cover["unresolved"])
        self.assert_partition(domain, [leaf["inputs"] for leaf in cover["leaves"]] + cover["unresolved"])
        return analysis

    def assert_partition(self, domain, boxes):
        # Check every vertical strip where the set of active rectangles can change.
        starts = {domain["x"][0]}
        for box in boxes:
            self.assertEqual(domain.keys(), box.keys())
            for key, (low, high) in box.items():
                self.assertTrue(domain[key][0] <= low <= high <= domain[key][1], box)
            starts.update((box["x"][0], nextafter(box["x"][1], inf)))
        for x in starts:
            if x > domain["x"][1]:
                continue
            spans = sorted(box["y"] for box in boxes if box["x"][0] <= x <= box["x"][1])
            self.assertTrue(spans, x)
            self.assertEqual(domain["y"], [spans[0][0], spans[-1][1]])
            for left, right in zip(spans, spans[1:]):
                self.assertEqual(nextafter(left[1], inf), right[0], (x, spans))

    def test_one_rectangle_for_uniform_contracts(self):
        plate = "linear_extrude(height=h) difference(){square(8); translate([x,y]) square(1);}"
        outside = dict(min=[3, 5], max=[4, 6])
        for body, query, holds in (
            (CUBE, dict(kind="empty", dimension=3), False),
            (CUBE, dict(kind="nonempty", dimension=3), True),
            ("square([x,y]);", dict(kind="intersects_box", **outside), False),
            ("square([x,y]);", dict(kind="disjoint_box", **outside), True),
            (plate, dict(kind="genus", value=1), True),
        ):
            with self.subTest(query=query):
                expected = (0, "ideal_satisfied") if holds else (1, "ideal_violated")
                analysis = self.check(expected, body=body, query=query)
                leaf, = analysis["idealCoverage"]["leaves"]
                self.assertEqual(query["kind"], leaf["idealCsg"]["kind"])
                self.assertEqual("satisfied" if holds else "violated", leaf["idealCsg"]["relation"])

    def test_probe_fits_only_when_both_dimensions_reach_their_thresholds(self):
        analysis = self.check((1, "ideal_mixed"), budget=16)
        leaves = analysis["idealCoverage"]["leaves"]
        self.assertEqual({"satisfied", "violated"}, {leaf["idealCsg"]["relation"] for leaf in leaves})
        for leaf in leaves:
            # Monotonicity makes the two opposite corners sufficient for the whole rectangle.
            for x, y in zip(leaf["inputs"]["x"], leaf["inputs"]["y"]):
                expected = "satisfied" if x >= 2 and y >= 4 else "violated"
                self.assertEqual(expected, leaf["idealCsg"]["relation"], leaf)

    def test_branch_guards_cut_their_own_axes_at_interior_constants(self):
        source = "if (4.25 < y) { if (x < 1.75) cube(8); else cube(1); } else cube(1);"
        analysis = self.check((1, "ideal_mixed"), body=source, budget=5, args=("--interval-trace", "5"))
        first = analysis["intervalTrace"][0]
        self.assertEqual({"input": "y", "leftUpper": 4.25}, first["intervalSplit"])
        leaves = analysis["idealCoverage"]["leaves"]
        self.assertEqual(3, len(leaves))
        inside, = [leaf["inputs"] for leaf in leaves if leaf["idealCsg"]["relation"] == "satisfied"]
        self.assertEqual({"x": [1, nextafter(1.75, -inf)], "y": [nextafter(4.25, inf), 5]}, inside)
        self.assertGreater(analysis["metrics"]["forks"], 0)

    def test_same_domain_does_not_make_two_inputs_identical(self):
        adjacent = [1, nextafter(1, inf)]
        inputs = {key: {"real": adjacent} for key in ("x", "y")}
        analysis = self.check((1, "ideal_mixed"), inputs=inputs, budget=7,
                              body="if (x == y) cube(8); else cube(1);")
        leaves = analysis["idealCoverage"]["leaves"]
        self.assertEqual(4, len(leaves))
        for leaf in leaves:
            axes = leaf["inputs"]
            self.assertEqual(axes["x"] == axes["y"], leaf["idealCsg"]["relation"] == "satisfied")

    def test_independent_translation_and_extent_cannot_cancel(self):
        # The diagonal y=x misses the whole probe. The upper left
        # corner x=1, y=2 contains it, despite identical input bounds.
        options = dict(inputs={key: {"real": [1, 2]} for key in ("x", "y")},
                       query=dict(kind="contains_box", min=[.1, .1, .25], max=[.9, .9, .5]))
        report = self.check((3, "budget_exhausted"), body="translate([0,0,-x]) cube([1,1,y]);", **options)
        self.assertEqual([], report["idealCoverage"]["leaves"])
        self.check((1, "ideal_violated"), body="translate([0,0,-x]) cube([1,1,x]);", **options)

    def test_budget_preserves_the_unvisited_rectangles(self):
        analysis = self.check((3, "budget_exhausted"), budget=2)
        self.assertEqual(2, analysis["metrics"]["boxesChecked"])
        self.assertTrue(analysis["idealCoverage"]["leaves"])
        interrupted = self.check((3, "budget_exhausted"), args=("--max-steps", "1"))
        self.assertEqual([], interrupted["idealCoverage"]["leaves"])

    def test_resolution_applies_to_both_axes(self):
        # x + y crosses 5.5 in both unit strips below y=5. The upper half
        # always contains the probe and needs no further subdivision.
        analysis = self.check((3, "inconclusive"), body="cube([4,6,x+y]);", query=dict(PROBE, max=[2, 4, 5.5]),
                              inputs={"x": {"real": [1, 2]}, "y": {"real": [3, 7]}},
                              budget=5, args=("--ideal-resolution", "1"))
        cover = analysis["idealCoverage"]
        leaf, = cover["leaves"]
        self.assertEqual("satisfied", leaf["idealCsg"]["relation"])
        self.assertEqual([nextafter(5, inf), 7], leaf["inputs"]["y"])
        self.assertEqual(2, len(cover["unresolved"]))
        for box in cover["unresolved"]:
            self.assertEqual([1, 2], box["x"])
            self.assertLessEqual(box["y"][1] - box["y"][0], 1)

    def test_invalid_domain_and_single_input_modes(self):
        bounds = dict(kind="bounds", min=[None, None, None], max=[None, None, 3], tolerance=0)
        for options, reason in (
            (dict(inputs=dict(INPUTS, h={"real": [1, 2]})), "one or two real inputs"),
            (dict(inputs=dict(INPUTS, h=[1, 2])), "singleton finite inputs"),
            (dict(engine="ideal-csg-z", query=bounds), "one real input"),
            (dict(args=("--ideal-solver", "dreal")), "one real input"),
            (dict(args=("--ideal-solver", "mathsat")), "one real input"),
        ):
            with self.subTest(options=options):
                self.assertIn(reason, self.check((2, "error"), **options))
