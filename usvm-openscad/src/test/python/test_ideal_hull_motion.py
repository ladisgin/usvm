"""Volume probes between four moving cylinder axes, including one exact contact."""
import json
from math import inf, nextafter
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


HULL = """hull() for (p=[[-4,-4,0],[-4,4,0],[4,-4,0],[4,4,0]])
    translate(p) translate([0,0,max(5.7,7*t-1.2)-0.1]) cylinder(r=.5,h=2,$fn=24);"""
CUT = "difference() { cube(20,center=true); " + HULL + " }"
# Sequential binary64 rounding skips 6.1 but hits 6.3 exactly once.
LAST_BELOW = 1.057142857142857
CONTACT = 1.0857142857142856
SPANS = [(1., LAST_BELOW), (nextafter(LAST_BELOW, inf), nextafter(CONTACT, -inf)),
         (CONTACT, CONTACT), (nextafter(CONTACT, inf), 1.2)]


class IdealHullMotionTest(unittest.TestCase):
    def analyze(self, body, kind, domain=(1., 1.2), boxes=5):
        probe = dict(kind=kind, min=[-.1, -.1, 6.1], max=[.1, .1, 6.3])
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "lip.scad"
            path.write_text("t=1; " + body)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path,
                "--inputs", json.dumps({"t": {"real": domain}}), "--trig-mode", "interval",
                "--geometry-engine", "ideal-csg", "--geometry", json.dumps(probe),
                "--ideal-resolution", "0.002", "--interval-max-boxes", str(boxes),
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
        self.assertLessEqual(metrics["boxesChecked"], boxes)
        cover = report["analysis"]["idealCoverage"]
        self.assertEqual(status.startswith("ideal_"), cover["complete"])
        self.assertEqual(cover["complete"], not cover["unresolved"])
        rows = [(tuple(v["inputs"]["t"]), v["idealCsg"]["relation"]) for v in cover["leaves"]]
        rows.extend((tuple(v["t"]), None) for v in cover["unresolved"])
        return status, sorted(rows)

    def test_lip_cutter_crosses_both_faces(self):
        yes, no = "satisfied", "violated"
        for kind, relations in (("contains_box", [no, no, yes, yes]),
                                ("intersects_box", [no, yes, yes, yes]),
                                ("disjoint_box", [yes, no, no, no])):
            with self.subTest(kind=kind):
                self.assertEqual(("ideal_mixed", list(zip(SPANS, relations))), self.analyze(CUT, kind))

    def test_touching_the_top_face_is_not_a_volume_intersection(self):
        yes, no = "satisfied", "violated"
        for kind, relations in (("intersects_box", [yes, yes, no, no]),
                                ("disjoint_box", [no, no, yes, yes])):
            with self.subTest(kind=kind):
                self.assertEqual(("ideal_mixed", list(zip(SPANS, relations))), self.analyze(HULL, kind))

    def test_hull_contact_does_not_override_a_second_operand(self):
        stock = "cube(20,center=true);"
        domain = (CONTACT, CONTACT)
        for body, kind in (("difference(){ " + CUT + stock + " }", "contains_box"),
                           ("union(){ " + HULL + stock + " }", "disjoint_box")):
            with self.subTest(kind=kind):
                self.assertEqual(("ideal_violated", [(domain, "violated")]),
                                 self.analyze(body, kind, domain, boxes=1))

    def test_decreasing_motion_between_the_axes(self):
        spans = [(-hi, -lo) for lo, hi in reversed(SPANS)]
        expected = list(zip(spans, ["violated", "violated", "violated", "satisfied"]))
        result = self.analyze(HULL.replace("7*t", "-7*t"), "contains_box", (-1.2, -1.))
        self.assertEqual(("ideal_mixed", expected), result)

    def test_moving_the_whole_hull_keeps_the_original_probe(self):
        shift = "translate([0,0,max(5.7,7*t-1.2)-0.1])"
        body = shift + " rotate([0,0,13]) " + HULL.replace(shift, "")
        expected = list(zip(SPANS, ["satisfied", "violated", "violated", "violated"]))
        self.assertEqual(("ideal_mixed", expected), self.analyze(body, "contains_box"))

    def test_separated_cylinders_on_opposite_sides_do_not_separate_the_hull(self):
        # All four cylinders miss the slab. Their convex hull contains
        # the centre of the slab, midway between the two rows of axes.
        body = ("hull() for(x=[-4,4]) for(y=[-4,4]) "
                "translate([x,y,5.2+y+t]) cylinder(r=.5,h=2,$fn=24);")
        status, rows = self.analyze(body, "disjoint_box", domain=(0., .0001))
        self.assertIn(status, ("inconclusive", "ideal_violated"))
        self.assertNotIn("satisfied", [relation for _, relation in rows])

    def test_budget_keeps_all_unchecked_children(self):
        expected = list(zip(SPANS, ["violated", None, None, None]))
        self.assertEqual(("budget_exhausted", expected), self.analyze(CUT, "intersects_box", boxes=2))
        expected = list(zip(SPANS, ["violated", "violated", "satisfied", None]))
        self.assertEqual(("budget_exhausted", expected), self.analyze(CUT, "contains_box", boxes=4))

    def test_switching_maximum_keeps_the_constant_lower_bound(self):
        # Near t=1 the moving term would cover the entire probe on its own.
        # The constant keeps the lower face of the hull above 6.1 throughout.
        self.assertEqual(("ideal_violated", [((1., 1.2), "violated")]),
                         self.analyze(HULL.replace("5.7", "6.3"), "contains_box"))

    def test_a_lower_corner_or_earlier_rounding_can_prevent_separation(self):
        # The unmodified hull lies strictly above 6.3. Lowering one corner by
        # one unit shifts the average of the four bases down by .25. In the
        # other case rounding at 2**48 maps the entire input range to 1.0625.
        domain = (nextafter(CONTACT, inf), CONTACT + .0001)
        for body in (HULL.replace("[4,4,0]", "[4,4,-1]"),
                     HULL.replace("7*t", "7*((t+281474976710656)-281474976710656)")):
            with self.subTest(body=body):
                status, rows = self.analyze(body, "disjoint_box", domain)
                self.assertIn(status, ("ideal_violated", "inconclusive"))
                self.assertIn(rows, ([(domain, "violated")], [(domain, None)]))

    def test_outer_transform_moves_the_contact_inside_a_single_resolution_cell(self):
        # At the left input there is material in the probe. At the right
        # input the scaled base is above 6.3 or the inverted top below 6.1.
        domain = (nextafter(CONTACT, inf), CONTACT + .0001)
        for transform in ("scale([1,1,.99999])", "translate([0,0,12.4001]) rotate([180,0,0])"):
            with self.subTest(transform=transform):
                self.assertEqual(("inconclusive", [(domain, None)]),
                                 self.analyze(transform + HULL, "intersects_box", domain))
