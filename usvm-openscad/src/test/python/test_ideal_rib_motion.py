"""Shared rounded thickness in a centred rib and its two translations."""
import json
from math import inf, nextafter
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


RIB = "translate([0,0,t/2]) rotate([0,0,31]) translate([0,0,t/2-1]) cube([4,4,t+2],center=true);"
CLIPPED = "intersection(){ linear_extrude(3,center=true) square(2,center=true); " + RIB + " }"
# With t = fl(4+a) both ties at a distance of half an ulp round to contact.
HALF = 2 ** -51
LOW = (.5 - HALF, .5 + HALF)
HIGH = (1.5 - HALF, 1.5 + HALF)
SPANS = [(0., nextafter(LOW[0], -inf)), LOW, (nextafter(LOW[1], inf), nextafter(HIGH[0], -inf)),
         HIGH, (nextafter(HIGH[1], inf), 2.)]


class IdealRibMotionTest(unittest.TestCase):
    def analyze(self, body, kind, domain=(0., 2.), z=(.25, .75), boxes=6):
        query = dict(kind=kind, min=[-.1, -.1, z[0]], max=[.1, .1, z[1]])
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "rib.scad"
            path.write_text("a=0; t=4+a; " + body)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path,
                "--inputs", json.dumps({"a": {"real": domain}}), "--trig-mode", "interval",
                "--geometry-engine", "ideal-csg", "--geometry", json.dumps(query),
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
        self.assertEqual((boxes, boxes), (metrics["boxesChecked"], metrics["geometryBoxChecks"]))
        cover = report["analysis"]["idealCoverage"]
        self.assertEqual(status.startswith("ideal_"), cover["complete"])
        self.assertEqual(cover["complete"], not cover["unresolved"])
        rows = [(tuple(v["inputs"]["a"]), v["idealCsg"]["relation"]) for v in cover["leaves"]]
        rows.extend((tuple(v["a"]), None) for v in cover["unresolved"])
        return status, sorted(rows)

    def test_lower_contact_contains_and_upper_contact_has_no_common_volume(self):
        yes, no = "satisfied", "violated"
        for kind, answers in (("contains_box", [yes, yes, no, no, no]),
                              ("intersects_box", [yes, yes, yes, no, no]),
                              ("disjoint_box", [no, no, no, yes, yes])):
            with self.subTest(kind=kind):
                self.assertEqual(("ideal_mixed", list(zip(SPANS, answers))), self.analyze(CLIPPED, kind))

    def test_contact_is_local_to_the_rib_in_a_boolean_expression(self):
        stock = "cube(3,center=true);"
        removed = "difference(){ " + stock + RIB + " }"
        cases = (
            (removed, HIGH, "contains_box", "satisfied"),
            (removed, LOW, "disjoint_box", "satisfied"),
            ("difference(){ " + RIB + stock + " }", LOW, "contains_box", "violated"),
            ("union(){ " + RIB + stock + " }", HIGH, "disjoint_box", "violated"),
        )
        for body, domain, kind, relation in cases:
            with self.subTest(body=body, domain=domain, kind=kind):
                self.assertEqual(("ideal_" + relation, [(domain, relation)]),
                                 self.analyze(body, kind, domain, boxes=1))

    def test_wider_probe_skips_both_contacts(self):
        spans = [(0., .39999999999999986), (.3999999999999999, 1.6), (1.6000000000000003, 2.)]
        yes, no = "satisfied", "violated"
        for kind, answers in (("contains_box", [yes, no, no]), ("intersects_box", [yes, yes, no]),
                              ("disjoint_box", [no, no, yes])):
            with self.subTest(kind=kind):
                result = self.analyze(RIB, kind, z=(.2, .8), boxes=4)
                self.assertEqual(("ideal_mixed", list(zip(spans, answers))), result)

    def test_exhausted_budget_retains_decided_contact_and_unvisited_children(self):
        rows = list(zip(SPANS, ["satisfied", "satisfied", None, None, None]))
        self.assertEqual(("budget_exhausted", rows), self.analyze(CLIPPED, "contains_box", boxes=3))

    def test_transverse_separation_and_other_operands(self):
        for body in ("translate([5,0,0]) " + RIB,
                     "difference(){ " + RIB + " cube(3,center=true); }"):
            with self.subTest(body=body):
                self.assertEqual(("ideal_satisfied", [((0., 2.), "satisfied")]),
                                 self.analyze(body, "disjoint_box", boxes=1))

    def test_refined_height_alone_cannot_prove_containment(self):
        # The last input is one step before contact. Z can be proved
        # strictly inside, but either X motion changes the answer.
        domain = (.499, nextafter(LOW[0], -inf))
        self.assertEqual(("ideal_satisfied", [(domain, "satisfied")]),
                         self.analyze(RIB, "contains_box", domain, boxes=1))
        shift = "translate([4000*(a-.499),0,0]) "
        for body in (shift + RIB,
                     "difference(){ " + RIB + shift + "cube(3,center=true); }"):
            with self.subTest(body=body):
                self.assertEqual(("inconclusive", [(domain, None)]),
                                 self.analyze(body, "contains_box", domain, boxes=1))

    def test_lower_contact_does_not_prove_coverage_in_xy(self):
        # t stays at 4.5. The rib covers the probe at a=.5 but shifts four
        # units to either side at the two ends of the same contact plateau.
        body = "translate([9007199254740992*(a-.5),0,0]) " + RIB
        self.assertEqual(("inconclusive", [(LOW, None)]),
                         self.analyze(body, "contains_box", LOW, boxes=1))

    def test_crossings_hidden_by_an_invalid_affine_reduction(self):
        # Each interval is narrower than the resolution. The lower face
        # crosses the probe inside it, or lies exactly on its lower face.
        cases = (
            # A reversed second shift makes the lower face .55-a/2.
            (RIB.replace("t/2-1", "3.55-t/2"), (.5995, .6005), .25),
            # Rotation swaps the local height and width, giving a/2-.125.
            (RIB.replace("0,0,31", "0,90,0").replace("4,4,", "4.25,4,"), (.7495, .7505), .25),
            # At 2**48 the rounded height jumps by 1/16 near a=.53125.
            (RIB.replace("t+2", "((t+281474976710656)-281474976710656)+2"), (.531, .5315), .27),
            # The rounded sum 1.25+.1 puts the rib exactly on this face.
            (RIB.replace("t/2-1", "t/2-1+.1"), LOW, .3500000000000001),
        )
        for body, domain, lower in cases:
            with self.subTest(body=body):
                result = self.analyze(body, "contains_box", domain, (lower, .75), boxes=1)
                self.assertEqual(("inconclusive", [(domain, None)]), result)
