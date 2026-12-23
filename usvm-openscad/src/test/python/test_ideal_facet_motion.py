"""The two cylinder facets at a hook tip sweep a box between binary64 inputs."""
from fractions import Fraction
import json
from math import inf, nextafter
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


LOW, HIGH = [-.25, .9, 4.58], [.25, 1., 4.62]
DOMAIN = (-.4, .4)
SPANS = [(-.4, -.20000000000000004), (-.2, -.1999999999999999),
         (-.19999999999999987, .003939656134286651), (.003939656134286652, .4)]
YES, NO = "satisfied", "violated"
STOCK = "cube(16,center=true);"


def hook(size="d=.8+a", z="5-.8/2", angle=90, length=10, facets=32):
    return (f"translate([0,1.2/2,{z}]) rotate([0,{angle},0]) "
            f"cylinder(h={length},{size},center=true,$fn={facets});")


class IdealFacetMotionTest(unittest.TestCase):
    def analyze(self, body, kind, domain=DOMAIN, budget=5):
        probe = dict(kind=kind, min=LOW, max=HIGH)
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "hook.scad"
            path.write_text("module part(a) { " + body + " }")
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path, "--module", "part",
                "--standard", "2021.01", "--geometry-engine", "ideal-csg", "--geometry", json.dumps(probe),
                "--inputs", json.dumps({"a": {"real": domain}}), "--trig-mode", "interval",
                "--interval-max-boxes", str(budget), "--ideal-resolution", "0.005",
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
        rows = [(tuple(v["inputs"]["a"]), v["idealCsg"]["relation"]) for v in cover["leaves"]]
        rows.extend((tuple(v["a"]), None) for v in cover["unresolved"])
        return status, sorted(rows)

    def test_exact_transition_oracle(self):
        # Round the SCAD arithmetic before lifting the placement and radius to rationals.
        y0, z0 = Fraction(1.2 / 2), Fraction(5 - .8 / 2)
        near, far = Fraction(LOW[1]) - y0, Fraction(HIGH[1]) - y0
        offsets = [abs(Fraction(z) - z0) for z in (LOW[2], HIGH[2])]

        def radius(a):
            return Fraction(.8 + a) / 2

        for (_, end), (start, _) in zip(SPANS, SPANS[1:]):
            self.assertEqual(nextafter(end, inf), start)
        self.assertLess(radius(SPANS[0][1]), near)
        a = SPANS[1][0]
        for _ in range(5):
            self.assertEqual(near, radius(a))
            a = nextafter(a, inf)
        self.assertEqual(SPANS[2][0], a)
        # The first overlap is strictly inside the near face. All corners
        # still miss the facets since tan(pi/32) > 3/32.
        self.assertLess(LOW[2], z0)
        self.assertLess(z0, HIGH[2])
        self.assertEqual(Fraction(1, 2**54), radius(a) - near)
        self.assertLess(radius(a) - near, min(offsets) * 3 / 32)
        # Triple angle doubling compares the far corner with tan(pi/32)
        # without calling the floating-point trigonometric functions.
        for a, sign in ((SPANS[2][1], -1), (SPANS[3][0], 1)):
            q = (radius(a) - far) / max(offsets)
            self.assertTrue(0 < q < Fraction(1, 8))
            for _ in range(3):
                self.assertGreater(1 - q*q, 0)
                q = 2*q / (1 - q*q)
            self.assertGreater(sign * (q - 1), 0)

    def test_tangency_partial_overlap_and_coverage(self):
        for kind, expected in (("contains_box", [NO, NO, NO, YES]), ("intersects_box", [NO, NO, YES, YES]),
                               ("disjoint_box", [YES, YES, NO, NO])):
            with self.subTest(kind=kind):
                self.assertEqual(("ideal_mixed", list(zip(SPANS, expected))), self.analyze(hook(), kind))

    def test_reversed_axis_and_decreasing_radius(self):
        spans = [(-hi, -lo) for lo, hi in reversed(SPANS)]
        body = hook(size="r=(.8-a)/2", angle=-90)
        self.assertEqual(("ideal_mixed", list(zip(spans, [YES, NO, NO, NO]))),
                         self.analyze(body, "contains_box"))

    def test_material_after_subtraction_and_other_operands(self):
        cut = "difference(){" + STOCK + hook() + "}"
        for kind, expected in (("contains_box", [YES, YES, NO, NO]), ("intersects_box", [YES, YES, YES, NO]),
                               ("disjoint_box", [NO, NO, NO, YES])):
            with self.subTest(kind=kind):
                self.assertEqual(("ideal_mixed", list(zip(SPANS, expected))), self.analyze(cut, kind))
        removed = "difference(){" + STOCK + hook() + STOCK + "}"
        for body, kind in ((removed, "intersects_box"), (cut + STOCK, "disjoint_box")):
            self.assertEqual(("ideal_violated", [(DOMAIN, NO)]), self.analyze(body, kind, budget=1))

    def test_unvisited_inputs_stay_unresolved(self):
        self.assertEqual(("budget_exhausted", list(zip(SPANS, [NO, NO, None, None]))),
                         self.analyze(hook(), "intersects_box", budget=3))

    def test_facet_angle_axial_extent_and_axis_offset(self):
        domain = (.004, .00401)
        self.assertEqual(("ideal_satisfied", [(domain, YES)]),
                         self.analyze(hook(), "contains_box", domain, budget=1))
        for body in (hook(facets=16), hook(length=.1)):
            with self.subTest(body=body):
                self.assertEqual(("ideal_violated", [(domain, NO)]),
                                 self.analyze(body, "contains_box", domain, budget=1))
        # Shifting the axis below the probe makes the closest point a
        # corner of the cross-section instead of the middle of a face.
        domain = (-.199, -.19899)
        self.assertEqual(("ideal_satisfied", [(domain, YES)]),
                         self.analyze(hook(), "intersects_box", domain, budget=1))
        self.assertEqual(("ideal_violated", [(domain, NO)]),
                         self.analyze(hook(z="4.57"), "intersects_box", domain, budget=1))
