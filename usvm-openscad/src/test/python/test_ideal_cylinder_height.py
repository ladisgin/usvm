"""Ideal cylinder caps between adjacent binary64 inputs, including a screw recess."""
import json
from math import inf, nextafter
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


CYLINDER = "translate([0,0,-0.1]) cylinder(h=t+0.1,r=1);"
RECESS = "difference() { cube(16,center=true); " + CYLINDER.replace("t+0.1", "0.1+t") + " }"


class IdealCylinderHeightTest(unittest.TestCase):
    def analyze(self, body, kind, domain=(5., 6.), *, boxes=15, z=(5.4, 5.6), x=(-.1, .1)):
        query = dict(kind=kind, min=[x[0], -.1, z[0]], max=[x[1], .1, z[1]])
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "depth.scad"
            path.write_text("t=5; " + body)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path,
                "--inputs", json.dumps({"t": {"real": domain}}), "--trig-mode", "interval",
                "--geometry-engine", "ideal-csg", "--geometry", json.dumps(query),
                "--ideal-resolution", "0.002", "--interval-max-boxes", str(boxes),
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        status = report["status"]
        codes = {"ideal_satisfied": 0, "ideal_violated": 1, "ideal_mixed": 1,
                 "budget_exhausted": 3, "inconclusive": 3}
        self.assertEqual(codes.get(status), proc.returncode, report)
        self.assertNotIn("replay", report)
        metrics = report["analysis"]["metrics"]
        self.assertEqual((0, 0, 0), (metrics["pointsChecked"], metrics["geometryEvaluations"],
                                     metrics["geometryPointDecisions"]))
        self.assertEqual(metrics["boxesChecked"], metrics["geometryBoxChecks"])
        self.assertLessEqual(metrics["boxesChecked"], boxes)
        cover = report["analysis"]["idealCoverage"]
        self.assertEqual(status.startswith("ideal_"), cover["complete"])
        self.assertEqual(cover["complete"], not cover["unresolved"])
        leaves = [(leaf["inputs"]["t"], leaf["idealCsg"]["relation"]) for leaf in cover["leaves"]]
        spans = sorted([span for span, _ in leaves] + [box["t"] for box in cover["unresolved"]])
        self.assertTrue(spans and all(lo <= hi for lo, hi in spans))
        if len(spans) > 1:
            self.assertGreaterEqual(metrics["boxesChecked"], 1 + len(leaves))
        self.assertEqual(tuple(domain), (spans[0][0], spans[-1][1]))
        for left, right in zip(spans, spans[1:]):
            self.assertEqual(nextafter(left[1], inf), right[0])
        return status, leaves, spans

    def check_transition(self, body, kind, threshold, holds_before, **kwargs):
        status, leaves, _ = self.analyze(body, kind, **kwargs)
        self.assertEqual("ideal_mixed", status)
        # fl(t + 0.1) - 0.1 falls short by 13/2**55 at either threshold
        # and clears the threshold by 19/2**55 at the next input.
        for (lo, hi), relation in leaves:
            self.assertTrue(hi <= threshold or lo > threshold)
            holds = (hi <= threshold) == holds_before
            self.assertEqual("satisfied" if holds else "violated", relation)

    def test_cylinder_and_its_complement_in_the_probe(self):
        for kind, solid, cut in (
            ("contains_box", (5.6, False), (5.4, True)),
            ("intersects_box", (5.4, False), (5.6, True)),
            ("disjoint_box", (5.4, True), (5.6, False)),
        ):
            for body, expected in ((CYLINDER, solid), (RECESS, cut)):
                with self.subTest(kind=kind, body=body):
                    self.check_transition(body, kind, *expected)

    def test_lower_cap_after_constant_translations_and_z_rotation(self):
        # The lower cap is -(fl(t + 0.1) - 0.1)/2.
        body = ("translate([0,0,0.025]) rotate([0,0,31]) translate([0,0,0.025]) "
                "cylinder(h=t+0.1,r=1,center=true);")
        self.check_transition(body, "intersects_box", 5.4, False, z=(-2.8, -2.7))

    def test_guarded_positional_height_and_radial_separation(self):
        body = "translate([0,0,-0.1]) cylinder(t+0.1,r=1,$fn=16);"
        self.check_transition(body, "contains_box", 5.6, False)
        status, _, _ = self.analyze(body, "disjoint_box", x=(1.2, 1.3))
        self.assertEqual("ideal_satisfied", status)

    def test_budget_keeps_every_unchecked_child(self):
        status, leaves, spans = self.analyze(RECESS, "contains_box", boxes=1)
        self.assertEqual("budget_exhausted", status)
        self.assertEqual([], leaves)
        self.assertGreater(len(spans), 1)

    def test_exact_contact_cannot_prove_a_strict_relation(self):
        for kind, domain in (("contains_box", (5.6, 5.601)), ("intersects_box", (5.4, 5.401)),
                             ("disjoint_box", (5.399, 5.4))):
            with self.subTest(kind=kind):
                status, leaves, _ = self.analyze("cylinder(h=t,r=1);", kind, domain)
                self.assertEqual("inconclusive", status)
                self.assertEqual([], leaves)

    def test_transforms_change_the_crossing_inside_one_resolution_cell(self):
        # Each changed cap misses at the left endpoint and overlaps at the
        # right. Without the transform the cylinder overlaps throughout.
        for transform, x in (("translate([0,0,t-5.401])", (-.1, .1)),
                             ("scale([1,1,0.9999])", (-.1, .1)),
                             ("rotate([0,90,0])", (5.4005, 5.5))):
            with self.subTest(transform=transform):
                body = transform + " " + CYLINDER.replace("r=1", "r=16")
                status, leaves, _ = self.analyze(body, "intersects_box", (5.4001, 5.401), x=x)
                self.assertIn(status, ("inconclusive", "ideal_mixed"))
                for (lo, hi), relation in leaves:
                    if lo == 5.4001:
                        self.assertEqual("violated", relation)
                    if hi == 5.401:
                        self.assertEqual("satisfied", relation)

    def test_earlier_rounding_cannot_be_erased_in_height_or_shift(self):
        # Binary64 rounds every t in this range to 5.375 after adding
        # and subtracting 2**48. Even a shift with zero net slope retains
        # this error. Both caps stay below the probe.
        rounded = "((t+281474976710656)-281474976710656)"
        for body in (CYLINDER.replace("t+0.1", rounded + "+0.1"),
                     f"translate([0,0,{rounded}-t]) " + CYLINDER):
            with self.subTest(body=body):
                status, leaves, _ = self.analyze(body, "intersects_box", (5.4001, 5.401))
                self.assertIn(status, ("inconclusive", "ideal_violated"))
                for _, relation in leaves:
                    self.assertEqual("violated", relation)
