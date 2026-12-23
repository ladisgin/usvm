"""Exact diagonal transitions of two clipped Minkowski sums through the CLI."""
from fractions import Fraction
import json
from math import inf, nextafter
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


DOMAIN = (4., 6.)
LOW, HIGH = 1.4, 1.5
CYLINDER = "cylinder(r=r,h=.5,center=true,$fn=24);"
SPHERE = "sphere(r=r,$fn=24);"
YES, NO = "satisfied", "violated"


def transition(kernel, coordinate):
    # Both coordinates are binary64 values from the probe, including 1.4.
    def inside(radius):
        u = 1 - Fraction(coordinate) / Fraction(radius)
        if kernel == CYLINDER:
            return 2 * u**2 < 1
        # For 24 facets the meridian chord gives 4u²-1 < cos(pi/12).
        # cos²(pi/12) = (2 + sqrt(3))/4. Check signs before squaring.
        a = 4 * u**2 - 1
        b = 4 * a**2 - 2
        return a <= 0 or b <= 0 or b**2 < 3

    lo, hi = DOMAIN
    if not inside(lo) or inside(hi):
        raise AssertionError("radius interval must span the transition")
    while nextafter(lo, inf) < hi:
        mid = (lo + hi) / 2
        if inside(mid):
            lo = mid
        else:
            hi = mid
    return lo, hi


class IdealDiagonalTest(unittest.TestCase):
    def check(self, kernel, kind, status, budget, rows, *, domain=DOMAIN, clip="cube(8);"):
        # Use the XY diagonal of the cylinder and the YZ meridian of the sphere.
        def corner(t, s):
            return [t, t, s] if kernel == CYLINDER else [s, t, t]

        shift = "[r,r,0]" if kernel == CYLINDER else "[0,r,r]"
        stock = f"translate({shift}) cube(10);"
        body = "intersection(){ minkowski(){" + stock + kernel + "}" + clip + "}"
        query = dict(kind=kind, min=corner(LOW, 3), max=corner(HIGH, 4))
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "diagonal.scad"
            path.write_text("module part(r) {" + body + "}")
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path, "--module", "part",
                "--inputs", json.dumps({"r": {"real": domain}}), "--trig-mode", "interval",
                "--geometry-engine", "ideal-csg", "--geometry", json.dumps(query),
                "--ideal-resolution", "0.002", "--interval-max-boxes", str(budget),
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        code = {"ideal_satisfied": 0, "ideal_violated": 1, "ideal_mixed": 1, "budget_exhausted": 3}[status]
        self.assertEqual((code, status), (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        metrics = report["analysis"]["metrics"]
        self.assertEqual((budget, budget), (metrics["boxesChecked"], metrics["geometryBoxChecks"]))
        self.assertEqual((0, 0, 0), (metrics["pointsChecked"], metrics["geometryEvaluations"],
                                     metrics["geometryPointDecisions"]))
        cover = report["analysis"]["idealCoverage"]
        self.assertEqual(code != 3, cover["complete"])
        actual = [(tuple(v["inputs"]["r"]), v["idealCsg"]["relation"]) for v in cover["leaves"]]
        actual.extend((tuple(v["r"]), None) for v in cover["unresolved"])
        self.assertEqual(rows, sorted(actual))

    def test_each_transition_is_between_adjacent_inputs(self):
        for kernel in (CYLINDER, SPHERE):
            for kind, t, before, after in (("contains_box", LOW, YES, NO),
                                           ("intersects_box", HIGH, YES, NO),
                                           ("disjoint_box", HIGH, NO, YES)):
                with self.subTest(kernel=kernel, kind=kind):
                    left, right = transition(kernel, t)
                    self.assertEqual(nextafter(left, inf), right)
                    rows = [((DOMAIN[0], left), before), ((right, DOMAIN[1]), after)]
                    self.check(kernel, kind, "ideal_mixed", 3, rows)
                    # Even below the requested resolution each side is decidable.
                    for span, outcome in (((nextafter(left, -inf), left), before),
                                          ((right, nextafter(right, inf)), after)):
                        self.check(kernel, kind, "ideal_" + outcome, 1, [(span, outcome)], domain=span)

    def test_an_unvisited_interval_stays_open(self):
        left, right = transition(SPHERE, HIGH)
        rows = [((DOMAIN[0], left), YES), ((right, DOMAIN[1]), None)]
        self.check(SPHERE, "intersects_box", "budget_exhausted", 2, rows)

    def test_the_other_operand_can_remove_the_entire_corner(self):
        self.check(CYLINDER, "intersects_box", "ideal_violated", 1, [(DOMAIN, NO)], clip="cube([8,8,2]);")
        self.check(SPHERE, "disjoint_box", "ideal_satisfied", 1, [(DOMAIN, YES)],
                   clip="difference(){ cube(8); cube(6); }")
