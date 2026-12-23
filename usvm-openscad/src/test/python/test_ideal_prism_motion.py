"""A sloping prism face crosses opposite probe corners between binary64 inputs."""
from fractions import Fraction
import json
from math import inf, nextafter
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


PROFILE = [[0, 0], [1, 0], [.25, .75], [0, .75]]
LOW, HIGH = [-.1, 34.575, 2.225], [.1, 34.625, 2.275]
SPANS = [(63., nextafter(63.9, -inf)), (63.9, 64.1), (nextafter(64.1, inf), 65.)]
YES, NO = "satisfied", "violated"
STOCK = "translate([-1,30,0]) cube([2,10,4]);"


def prism(points=PROFILE, length=4, angle=-90):
    return ("scale([1,-1,1]) translate([0,-w/2-7+3.5-0.35,0]) "
            f"scale([{length},3.5,3.5]) rotate([0,{angle},0]) "
            f"linear_extrude(height=1,center=true) polygon({points});")


class IdealPrismMotionTest(unittest.TestCase):
    def analyze(self, body, kind, domain=(63., 65.), budget=4):
        probe = dict(kind=kind, min=LOW, max=HIGH)
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "slope.scad"
            path.write_text("w=64; " + body)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path,
                "--inputs", json.dumps({"w": {"real": domain}}), "--trig-mode", "interval",
                "--geometry-engine", "ideal-csg", "--geometry", json.dumps(probe),
                "--ideal-resolution", "0.01", "--interval-max-boxes", str(budget),
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        status = report["status"]
        codes = {"ideal_satisfied": 0, "ideal_violated": 1, "ideal_mixed": 1,
                 "inconclusive": 3, "budget_exhausted": 3}
        self.assertEqual(codes.get(status), proc.returncode, report)
        self.assertNotIn("replay", report)
        metrics = report["analysis"]["metrics"]
        self.assertEqual((0, 0, 0), (metrics["pointsChecked"], metrics["geometryEvaluations"],
                                     metrics["geometryPointDecisions"]))
        self.assertEqual((budget, budget), (metrics["boxesChecked"], metrics["geometryBoxChecks"]))
        cover = report["analysis"]["idealCoverage"]
        self.assertEqual(status.startswith("ideal_"), cover["complete"])
        self.assertEqual(cover["complete"], not cover["unresolved"])
        rows = [(tuple(v["inputs"]["w"]), v["idealCsg"]["relation"]) for v in cover["leaves"]]
        rows.extend((tuple(v["w"]), None) for v in cover["unresolved"])
        return status, sorted(rows)

    def test_rounded_translation_and_both_windings(self):
        # The trapezoid is limited here by u+v <= 1. Preserve each SCAD
        # rounding before composing the three placements in exact CSG.
        def margin(w, y, z):
            t = -w / 2 - 7 + 3.5 - .35
            return (Fraction(y) + Fraction(t) + Fraction(3.5) - Fraction(z)) * 2**51

        self.assertEqual([13, -3], [margin(w, LOW[1], HIGH[2]) for w in (SPANS[0][1], SPANS[1][0])])
        self.assertEqual([3, -13], [margin(w, HIGH[1], LOW[2]) for w in (SPANS[1][1], SPANS[2][0])])
        for points in (PROFILE, PROFILE[::-1]):
            for kind, expected in (("contains_box", [YES, NO, NO]), ("intersects_box", [YES, YES, NO]),
                                   ("disjoint_box", [NO, NO, YES])):
                with self.subTest(points=points, kind=kind):
                    self.assertEqual(("ideal_mixed", list(zip(SPANS, expected))), self.analyze(prism(points), kind))

    def test_cut_reverses_the_material_side_and_respects_other_operands(self):
        cut = "difference(){" + STOCK + prism() + "}"
        for kind, expected in (("contains_box", [NO, NO, YES]), ("intersects_box", [NO, YES, YES]),
                               ("disjoint_box", [YES, NO, NO])):
            with self.subTest(kind=kind):
                self.assertEqual(("ideal_mixed", list(zip(SPANS, expected))), self.analyze(cut, kind))
        removed = "difference(){" + STOCK + prism() + STOCK + "}"
        for body, kind in ((removed, "intersects_box"), (cut + STOCK, "disjoint_box")):
            self.assertEqual(("ideal_violated", [((63., 65.), NO)]), self.analyze(body, kind, budget=1))

    def test_incomplete_partition_keeps_unvisited_inputs(self):
        self.assertEqual(("budget_exhausted", list(zip(SPANS, [YES, None, None]))),
                         self.analyze(prism(), "contains_box", budget=2))

    def test_the_slope_alone_cannot_prove_coverage(self):
        # At 63.8 the unmodified prism covers the probe. Each edit
        # invalidates a different premise of that proof.
        domain = (63.8, nextafter(63.8, inf))
        self.assertEqual(("ideal_satisfied", [(domain, YES)]),
                         self.analyze(prism(), "contains_box", domain, budget=1))
        for body in (prism(length=.1), prism(length=0), prism(angle=30),
                     prism([[0, 0], [1, 1], [1, 0], [0, 1]]), "translate([0,0,w-64]) " + prism()):
            with self.subTest(body=body):
                result = self.analyze(body, "contains_box", domain, budget=1)
                self.assertIn(result, (("ideal_violated", [(domain, NO)]), ("inconclusive", [(domain, None)])))
