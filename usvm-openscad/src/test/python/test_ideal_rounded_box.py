"""Check ideal Minkowski sums on a whole radius interval through a module entry."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


STOCK = "translate([r,0,r]) cube(16);"
CYLINDER = "rotate([90,0,0]) cylinder(r=r,h=.01);"
SPHERE = "sphere(r=r);"
CORNER = dict(min=[1.4, 8, 1.4], max=[1.5, 9, 1.5])


class IdealRoundedBoxTest(unittest.TestCase):
    def check(self, body, domain, kind, status, *, facets=64, box=CORNER):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "round.scad"
            path.with_name("resolution.scad").write_text(f"$fn={facets};\n")
            path.write_text("include <resolution.scad>\nmodule part(r) { " + body + " }")
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path, "--module", "part",
                "--standard", "2021.01", "--geometry-engine", "ideal-csg", "--geometry", json.dumps(dict(box, kind=kind)),
                "--inputs", json.dumps({"r": {"real": domain}}), "--trig-mode", "interval",
                "--interval-max-boxes", "1", "--ideal-resolution", "1",
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        code = {"ideal_satisfied": 0, "ideal_violated": 1, "inconclusive": 3}[status]
        self.assertEqual((code, status), (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        metrics = analysis["metrics"]
        self.assertEqual((1, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"], metrics["geometryEvaluations"]))
        cover = analysis["idealCoverage"]
        self.assertEqual(code != 3, cover["complete"])
        if code == 3:
            self.assertEqual([{"r": domain}], cover["unresolved"])
            self.assertEqual([], cover["leaves"])
        else:
            leaf, = cover["leaves"]
            self.assertEqual({"r": domain}, leaf["inputs"])
            self.assertEqual(status, "ideal_" + leaf["idealCsg"]["relation"])

    def test_diagonal_through_a_cylinder_vertex_and_between_sphere_rings(self):
        # The diagonal reaches r for the cylinder and r*cos(pi/64) for the sphere.
        # At the first interval only the cylinder covers the lower corner.
        # At the second interval only the cylinder reaches the upper corner.
        for kernel in (CYLINDER, SPHERE):
            with self.subTest(kernel=kernel):
                status = "ideal_satisfied" if kernel == CYLINDER else "ideal_violated"
                body = "minkowski() {" + kernel + STOCK + "}"
                self.check(body, [4.772, 4.773], "contains_box", status)
                self.check(body, [5.113, 5.114], "intersects_box", status)

    def test_one_interval_uses_the_same_input_for_stock_and_radius(self):
        for kernel in (CYLINDER, SPHERE):
            with self.subTest(kernel=kernel):
                body = "minkowski() {" + kernel + STOCK + "}"
                self.check(body, [4.5, 4.7], "contains_box", "ideal_satisfied")
                self.check(body, [5.2, 5.4], "disjoint_box", "ideal_satisfied")
        # Only a thin sliver near the upper corner remains in the cylinder.
        self.check("minkowski() {" + STOCK + CYLINDER + "}", [5, 5.12109375],
                   "intersects_box", "ideal_satisfied")

    def test_computed_shift_cannot_borrow_the_radius_identity(self):
        for shift in ("9.2-r", "((r+.75)+9007199254740992)-9007199254740992-.75"):
            with self.subTest(shift=shift):
                # The first shift crosses the boundary. The second has exact
                # linear part r, but binary64 rounding moves it to 5.25.
                body = "s=" + shift + "; minkowski() {" + CYLINDER + "translate([s,0,s]) cube(16);}"
                self.check(body, [4.5, 4.7], "contains_box", "inconclusive")

    def test_empty_middle_operand_preserves_the_rounded_corner(self):
        body = "minkowski() {" + SPHERE + "difference(){cube(2);cube(2);}" + STOCK + "}"
        self.check(body, [4.5, 4.7], "contains_box", "ideal_satisfied")

    def test_reversed_operands_in_a_subtractive_mask(self):
        def cut(kernel):
            return "difference() {cube(16); minkowski() {" + STOCK + kernel + "}}"
        self.check(cut(CYLINDER), [4.772, 4.773], "disjoint_box", "ideal_satisfied")
        self.check(cut(SPHERE), [5.113, 5.114], "contains_box", "ideal_satisfied")

    def test_triangle_cannot_be_reflected_across_the_y_axis(self):
        # The western face stops at -r/2. Folding X would put the probe near +r.
        body = "minkowski() {cube(8); cylinder(h=1,r=r);}"
        west = dict(min=[-.8, 3.9, 3.9], max=[-.7, 4.1, 4.1])
        self.check(body, [1, 1.01], "contains_box", "inconclusive", facets=3, box=west)
