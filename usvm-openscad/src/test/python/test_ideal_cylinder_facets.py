"""Check ideal polygonal cylinder facets separately from native mesh guards."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


def probe(kind, low, high):
    return dict(kind=kind, min=[*low, .25], max=[*high, .75])


class IdealCylinderFacetsTest(unittest.TestCase):
    def check(self, body, query, domain, status):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "cylinder.scad"
            path.write_text("module part(a) { " + body + " }")
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path, "--module", "part",
                "--standard", "2021.01", "--geometry-engine", "ideal-csg", "--geometry", json.dumps(query),
                "--inputs", json.dumps({"a": {"real": domain}}), "--trig-mode", "interval",
                "--interval-max-boxes", "1", "--ideal-resolution", "1",
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        code = {"ideal_satisfied": 0, "ideal_violated": 1, "inconclusive": 3}[status]
        self.assertEqual((code, status), (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        result = report["analysis"]
        metrics = result["metrics"]
        self.assertEqual((1, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"], metrics["geometryEvaluations"]))
        cover = result["idealCoverage"]
        self.assertEqual(status != "inconclusive", cover["complete"])
        if cover["complete"]:
            leaf, = cover["leaves"]
            self.assertEqual({"a": domain}, leaf["inputs"])
            self.assertEqual(status, "ideal_" + leaf["idealCsg"]["relation"])
        else:
            self.assertEqual([{"a": domain}], cover["unresolved"])
            self.assertEqual([], cover["leaves"])

    def test_square_uses_its_edges_instead_of_the_circumcircle(self):
        # Both boxes lie in the disk. Only the first lies in |x| + |y| < a.
        body = "cylinder(h=1,r=a,$fn=4);"
        inside = probe("contains_box", [.025]*2, [.03]*2)
        outside = probe("disjoint_box", [.032]*2, [.033]*2)
        domain = [.0625, .063]
        self.check(body, inside, domain, "ideal_satisfied")
        self.check(body, outside, domain, "ideal_satisfied")
        contact = probe("intersects_box", [.03125]*2, [.033]*2)
        self.check(body, contact, [.0625]*2, "ideal_violated")
        self.check(body, inside, [-.01, .1], "inconclusive")

    def test_triangle_phase_and_many_short_edges(self):
        # The west face of a triangle is x=-a/2. Its east vertex is at x=a.
        body = "cylinder(h=1,r=a,$fn=3);"
        self.check(body, probe("disjoint_box", [-.025, -.001], [-.021, .001]), [.03, .04], "ideal_satisfied")
        self.check(body, probe("contains_box", [.021, -.001], [.025, .001]), [.03, .04], "ideal_satisfied")
        fine = "cylinder(h=1,r=a,$fn=256);"
        query = probe("contains_box", [.009, -.0001], [.0091, .0001])
        self.check(fine, query, [.01, .011], "ideal_satisfied")
        self.check(fine, query, [.0005, .00075], "inconclusive")

    def test_rotated_diameter_crosses_only_the_middle_of_the_probe_face(self):
        # At a=.4 the corners at |z|=.02 miss the polygon, while y=.199
        # near z=0 lies inside. A common interior sub-box exists for all a.
        body = "rotate([0,90,0]) cylinder(h=2,d=a,center=true,$fn=32);"
        for kind in ("contains_box", "disjoint_box", "intersects_box"):
            with self.subTest(kind=kind):
                query = dict(kind=kind, min=[-.1, .199, -.02], max=[.1, .25, .02])
                expected = "ideal_satisfied" if kind == "intersects_box" else "ideal_violated"
                self.check(body, query, [.4, .42], expected)
