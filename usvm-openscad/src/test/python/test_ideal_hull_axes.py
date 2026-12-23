"""Interior certificates for hulls of separated cylinders on a real height interval."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class IdealHullAxesTest(unittest.TestCase):
    def check(self, body, kind, status):
        domain = {"h": [4, 5]}
        query = dict(kind=kind, min=[1, 1, 1], max=[1.2, 1.2, 2])
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "hull.scad"
            path.write_text("h=4;\n" + body)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path,
                "--inputs", json.dumps({"h": {"real": domain["h"]}}),
                "--geometry-engine", "ideal-csg", "--geometry", json.dumps(query),
                "--trig-mode", "interval", "--ideal-resolution", "1", "--interval-max-boxes", "1",
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        code = {"ideal_satisfied": 0, "ideal_violated": 1, "inconclusive": 3}[status]
        self.assertEqual((code, status), (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        metrics = analysis["metrics"]
        self.assertEqual((1, 0, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"],
                                        metrics["geometryEvaluations"], metrics["geometryPointDecisions"]))
        cover = analysis["idealCoverage"]
        self.assertEqual(code != 3, cover["complete"])
        if cover["complete"]:
            leaf, = cover["leaves"]
            self.assertEqual(domain, leaf["inputs"])
            self.assertEqual(status, "ideal_" + leaf["idealCsg"]["relation"])
            self.assertEqual([], cover["unresolved"])
        else:
            self.assertEqual("Some input boxes remain undecided at the requested resolution", analysis["reason"])
            self.assertEqual([domain], cover["unresolved"])
            self.assertEqual([], cover["leaves"])

    def test_probe_between_four_cylinders(self):
        body = """hull() for (x=[-4,4], y=[-4,4])
            translate([x,y,0]) cylinder(r=.5,h=h,$fn=24);"""
        self.check(body, "contains_box", "ideal_satisfied")
        self.check(body, "disjoint_box", "ideal_violated")

    def test_hull_of_cones_removes_entire_probe(self):
        body = """difference() {
            cube(12,center=true);
            hull() for (x=[-4,4], y=[-4,4])
                translate([x,y,0]) cylinder(r1=.5,r2=0,h=h,$fn=24);
        }"""
        self.check(body, "disjoint_box", "ideal_satisfied")

    def test_fourth_axis_can_be_cut_away(self):
        # At h=4 only three cylinders remain, all in x+y < 1.
        # At h=5 the cutter misses the fourth cylinder and the hull covers the probe.
        body = """hull() {
            for (p=[[-4,-4,0], [-4,4,0], [4,-4,0]])
                translate(p) cylinder(r=.5,h=h,$fn=24);
            difference() {
                translate([4,4,0]) cylinder(r=.5,h=h,$fn=24);
                translate([4+3*(h-4),4,2]) cube([2,2,12],center=true);
            }
        }"""
        self.check(body, "contains_box", "inconclusive")
