"""Shared height and Z translations in ideal CSG over binary64 inputs."""
import json
from math import inf, nextafter
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


# The extrusion selects the volume classifier and clips the moving cube.
# Inside the probe's XY footprint only the cube's lower face moves past it.
MODEL = """
x = 0;
t = 4 + x;
intersection() {
    linear_extrude(height=3, center=true) square(2, center=true);
    translate([0,0,t/2])
        rotate([0,0,31])
            translate([0,0,t/2-1])
                cube([4,2,t+2], center=true);
}
"""
PROBE = dict(min=[-.125, -.125, .25], max=[.125, .125, .75])


class IdealHeightMotionTest(unittest.TestCase):
    def analyze(self, source, kind, domain, resolution, expected=(3, "inconclusive"), probe=PROBE):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "motion.scad"
            path.write_text(source)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path,
                "--inputs", json.dumps({"x": {"real": domain}}),
                "--geometry-engine", "ideal-csg", "--geometry", json.dumps(dict(probe, kind=kind)),
                "--trig-mode", "interval", "--ideal-resolution", str(resolution),
                "--interval-max-boxes", "255",
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        self.assertEqual(expected, (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        metrics = analysis["metrics"]
        self.assertEqual((0, 0, 0), (metrics["pointsChecked"], metrics["geometryEvaluations"],
                                     metrics["geometryPointDecisions"]))
        cover = analysis["idealCoverage"]
        self.assertEqual(expected[0] != 3, cover["complete"])
        self.assertEqual(cover["complete"], not cover["unresolved"])
        if not cover["complete"]:
            self.assertEqual("Some input boxes remain undecided at the requested resolution", analysis["reason"])
        return cover

    def test_rotation_about_z_preserves_the_two_contacts(self):
        # The lower face is t/2 + (t/2 - 1) - (t + 2)/2 = t/2 - 2.
        for kind, c in (("contains_box", .5), ("intersects_box", 1.5), ("disjoint_box", 1.5)):
            with self.subTest(kind=kind):
                cover = self.analyze(MODEL, kind, [0, 2], .002)
                pending = sorted(box["x"] for box in cover["unresolved"])
                # Both ties round to the contact thickness. Every other
                # representable input now has its own side proved.
                self.assertEqual([[c - 2**-51, c + 2**-51]], pending)
                spans = pending.copy()
                for leaf in cover["leaves"]:
                    lo, hi = leaf["inputs"]["x"]
                    spans.append([lo, hi])
                    # Even nextafter(c, +inf) still rounds to the contact thickness.
                    before = 4 + hi < 4 + c
                    self.assertTrue(before or 4 + lo > 4 + c)
                    holds = not before if kind == "disjoint_box" else before
                    self.assertEqual("satisfied" if holds else "violated", leaf["idealCsg"]["relation"])
                spans.sort()
                self.assertEqual((0, 2), (spans[0][0], spans[-1][1]))
                for left, right in zip(spans, spans[1:]):
                    self.assertEqual(nextafter(left[1], inf), right[0])

    def test_overflow_on_an_optional_branch_still_allows_splitting(self):
        # Each half is covered by one of the first two boxes. Only the
        # refinement on the whole domain needs the overflowing inverse.
        source = """
        x=4;
        translate([0,0,x-4.25]) cube([16,16,2], center=true);
        translate([0,0,5.75-x]) cube([16,16,2], center=true);
        intersection() {
            translate([0,0,x/2]) cube([16,16,x], center=true);
            scale([3e-308,1,1]) cube(2, center=true);
        }
        """
        cover = self.analyze(source, "contains_box", [4, 6], .002, (0, "ideal_satisfied"),
                             dict(min=[-6, .01, .01], max=[6, .1, .1]))
        self.assertEqual(2, len(cover["leaves"]))

    def test_reversed_motion_and_lost_precision_do_not_cancel(self):
        domain = [.1875, .4375]
        self.analyze(MODEL, "contains_box", domain, .25, (0, "ideal_satisfied"))
        # The first replacement has t's range but moves in the other direction.
        # The second rounds to 4 throughout. The lower faces are 1.5*x-.3125
        # and x respectively, so both cross .25 inside this single input box.
        for height in ("4.625-x", "(t+9007199254740992)-9007199254740992"):
            with self.subTest(height=height):
                source = MODEL.replace("t+2", f"({height})+2")
                cover = self.analyze(source, "contains_box", domain, .25)
                self.assertEqual([{"x": domain}], cover["unresolved"])
                self.assertEqual([], cover["leaves"])
