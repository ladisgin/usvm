"""Empty cube differences and singleton sums in the OpenSCAD 2021.01 CGAL profile."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


CUBE = "cube(2);"
VOID = "difference(){cube(2);cube(2);}"
IGNORED = "offset(-3) sphere(10);"
WARNING = "WARNING: Ignoring 3D child object for 2D operation"
YES = (0, "ideal_satisfied")
NO = (1, "ideal_violated")
UNKNOWN = (3, "inconclusive")


class IdealIdentityTests(unittest.TestCase):
    def analyze(self, source, expected, *, variable=False, kind="nonempty"):
        inputs = {name: {"real": [1, 2]} for name in ("x", "y")} if variable else {}
        flags = ("--trig-mode", "interval", "--interval-max-boxes", "1", "--ideal-resolution", "1") if variable else ()
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "part.scad"
            path.write_text(source)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path, "--standard", "2021.01", "--backend", "CGAL",
                "--geometry-engine", "ideal-csg", "--geometry", json.dumps(dict(kind=kind, dimension=3)),
                "--inputs", json.dumps(inputs), *flags,
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        self.assertEqual(expected, (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        self.assertEqual("ideal-csg", report["geometryEngine"])
        result = report["analysis"]
        self.assertEqual(report["status"], result["status"])
        self.assertEqual(0, result["metrics"]["geometryEvaluations"])
        self.assertEqual([WARNING] if IGNORED in source else [], result.get("idealWarnings", []))
        return result

    def test_equal_boxes_cancel_and_the_empty_operand_keeps_its_position(self):
        stock = "difference(){" + CUBE + IGNORED + "}"
        for source in (VOID, "difference(){" + VOID + CUBE + "}",
                       "intersection(){" + CUBE + VOID + "}", "intersection(){" + VOID + CUBE + "}",
                       "difference(){" + CUBE + stock + "}", "difference(){" + stock + CUBE + "}"):
            with self.subTest(source=source):
                obs = self.analyze(source, NO)["idealCsg"]
                self.assertEqual("violated", obs["relation"])
                self.assertIn("emptyProof", obs)
                self.assertNotIn("witnessBox", obs)
        self.assertIn("emptyProof", self.analyze(VOID, YES, kind="empty")["idealCsg"])
        self.assertIn("witnessBox", self.analyze("difference(){" + CUBE + VOID + "}", YES)["idealCsg"])

    def test_same_size_does_not_cancel_a_differently_placed_cube(self):
        for cutter in ("cube(2,center=true);", "translate([1,0,0]) cube(2);"):
            with self.subTest(cutter=cutter):
                obs = self.analyze("difference(){" + CUBE + cutter + "}", YES)["idealCsg"]
                self.assertIn("witnessBox", obs)
                self.assertNotIn("emptyProof", obs)

    def test_shared_sizes_and_computed_dimensions_cover_the_whole_domain(self):
        for size in ("x", "(x+1)*2", "[x,y,2]"):
            source = f"x=1;y=1;difference(){{cube({size},true);cube({size},true);}}"
            with self.subTest(size=size):
                result = self.analyze(source, YES, variable=True, kind="empty")
                self.assertEqual(0, result["metrics"]["pointsChecked"])
                cover = result["idealCoverage"]
                self.assertTrue(cover["complete"])
                leaf, = cover["leaves"]
                self.assertEqual({"x": [1, 2], "y": [1, 2]}, leaf["inputs"])
                self.assertIn("emptyProof", leaf["idealCsg"])
        source = "x=1;y=1;difference(){cube(x,true);cube(x+.25,true);}"
        self.assertTrue(self.analyze(source, YES, variable=True, kind="empty")["idealCoverage"]["complete"])

    def test_equal_ranges_do_not_imply_equal_sizes_or_an_absent_summand(self):
        # At x=1,y=2 the sum is at the origin. At x=2,y=1 it lies entirely
        # beyond x=10. No common witness is valid for this input box.
        diff = "difference(){cube(x);cube(y);}"
        moved = "translate([10,0,0])" + diff
        shifted = "difference(){translate([x,0,0])cube(1);translate([y,0,0])cube(1);}"
        for body in (diff, shifted, "minkowski(){" + CUBE + moved + "}", "minkowski(){" + moved + CUBE + "}"):
            with self.subTest(body=body):
                result = self.analyze("x=1;y=1;" + body, UNKNOWN, variable=True)
                self.assertEqual(0, result["metrics"]["pointsChecked"])
                cover = result["idealCoverage"]
                self.assertEqual([], cover["leaves"])
                self.assertEqual([{"x": [1, 2], "y": [1, 2]}], cover["unresolved"])

    def test_single_surviving_minkowski_operand_in_either_order(self):
        for other in ("if(false) sphere(10);", "union(){}", "cube(0);", VOID, IGNORED, "linear_extrude(2) " + IGNORED):
            for pair in (CUBE + other, other + CUBE):
                with self.subTest(pair=pair):
                    obs = self.analyze("minkowski(){" + pair + "}", YES)["idealCsg"]
                    box = obs["witnessBox"]
                    self.assertEqual(3, len(box["min"]))
                    for lo, hi in zip(box["min"], box["max"], strict=True):
                        self.assertTrue(0 <= lo < hi <= 2, box)

    def test_an_unclassified_summand_cannot_be_discarded(self):
        far = "translate([10,0,0]) rotate_extrude() translate([2,0]) square(1);"
        for pair in (CUBE + far, far + CUBE):
            with self.subTest(pair=pair):
                obs = self.analyze("minkowski(){" + pair + "}", UNKNOWN)["idealCsg"]
                self.assertNotIn("witnessBox", obs)
                self.assertNotIn("emptyProof", obs)


if __name__ == "__main__":
    unittest.main()
