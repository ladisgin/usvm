"""Contacts and strict face witnesses for translated SVG extrusions."""
from fractions import Fraction
import json
from math import inf, nextafter
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


SVG = ('<svg xmlns="http://www.w3.org/2000/svg" width="10mm" height="10mm">'
       '<path d="M1 1 L9 1 9 9 1 9Z"/></svg>')
PROFILE = 'import("part.svg");'


class IdealSvgMotionTest(unittest.TestCase):
    def analyze(self, body, kind, domain, z=(2.75, 3.25)):
        probe = dict(kind=kind, min=[4, 4, z[0]], max=[5, 5, z[1]])
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "part.scad"
            path.write_text("t=1; " + body)
            path.with_suffix(".svg").write_text(SVG)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path,
                "--standard", "2021.01", "--geometry-engine", "ideal-csg", "--geometry", json.dumps(probe),
                "--inputs", json.dumps({"t": {"real": domain}}), "--trig-mode", "interval",
                "--interval-max-boxes", "127", "--ideal-resolution", "0.002",
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        status = report["status"]
        codes = {"ideal_satisfied": 0, "ideal_violated": 1, "ideal_mixed": 1, "inconclusive": 3}
        self.assertEqual(codes.get(status), proc.returncode, report)
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        self.assertNotIn("deferredImports", analysis)
        metrics = analysis["metrics"]
        self.assertEqual((0, 0, 0), (metrics["pointsChecked"], metrics["geometryEvaluations"],
                                     metrics["geometryPointDecisions"]))
        cover = analysis["idealCoverage"]
        self.assertEqual(status.startswith("ideal_"), cover["complete"])
        self.assertEqual(cover["complete"], not cover["unresolved"])
        rows = [(tuple(leaf["inputs"]["t"]), leaf["idealCsg"]["relation"]) for leaf in cover["leaves"]]
        rows.extend((tuple(box["t"]), None) for box in cover["unresolved"])
        rows.sort()
        self.assertEqual(domain, (rows[0][0][0], rows[-1][0][1]))
        start = domain[0]
        for (lo, hi), _ in rows:
            self.assertEqual(start, lo)
            self.assertLessEqual(lo, hi)
            start = nextafter(hi, inf)
        return status, rows

    def check_transition(self, body, kind, domain, holds):
        status, rows = self.analyze(body, kind, domain)
        self.assertEqual("ideal_mixed", status, rows)
        self.assertEqual({"satisfied", "violated"}, {relation for _, relation in rows})
        # Each predicate is monotone. Its transition must lie between
        # adjacent leaves even when the two inputs round to the same 2+t.
        for span, relation in rows:
            for t in span:
                self.assertEqual("satisfied" if holds(t) else "violated", relation, span)

    def test_cut_crosses_both_faces_after_an_outer_translation(self):
        # Material remains strictly below the cut at Z = 2 + t. The lower
        # contact leaves no volume, the upper one leaves the whole box.
        body = ("translate([0,0,2]) difference() { linear_extrude(4) " + PROFILE +
                "translate([0,0,t]) linear_extrude(4) " + PROFILE + "}")
        for kind, holds in (("contains_box", lambda t: t >= 1.25),
                            ("intersects_box", lambda t: t > .75),
                            ("disjoint_box", lambda t: t <= .75)):
            with self.subTest(kind=kind):
                self.check_transition(body, kind, (.5, 1.5), holds)

    def test_centered_height_after_a_fixed_shift(self):
        # Upper cap at 2 + t/2. Tangency has no volume.
        body = "translate([0,0,2]) linear_extrude(height=t,center=true) " + PROFILE
        self.check_transition(body, "intersects_box", (1., 3.), lambda t: t > 1.5)

    def test_cap_contact_does_not_shrink_an_expanded_mask(self):
        # The unexpanded profile starts at X=6 but the offset reaches
        # X=3. Even at t=2.75 the probe is covered by the extrusion.
        body = "translate([5,0,t]) linear_extrude(4) offset(delta=3) " + PROFILE
        status, rows = self.analyze(body, "disjoint_box", (2.749, 2.75))
        self.assertIn(status, ("inconclusive", "ideal_violated"))
        for _, relation in rows:
            self.assertIn(relation, (None, "violated"))

    def test_opposing_motions_with_equal_endpoints(self):
        # A rounded height cancels the translation at both ends, but
        # inside this nine-value domain the top passes above and below 10.
        body = "translate([0,0,t]) linear_extrude(height=10-t) " + PROFILE
        values = [1 + i * 2**-52 for i in range(9)]
        tops = [Fraction(t) + Fraction(10 - t) for t in values]
        self.assertEqual((10, 10), (tops[0], tops[-1]))
        self.assertTrue(tops[1] > 10 > tops[7])
        status, rows = self.analyze(body, "intersects_box", (values[0], values[-1]), (10., 10.1))
        self.assertIn(status, ("inconclusive", "ideal_mixed"))
        for (lo, hi), relation in rows:
            if relation is not None:
                for t, top in zip(values, tops):
                    if lo <= t <= hi:
                        self.assertEqual("satisfied" if top > 10 else "violated", relation, t)
