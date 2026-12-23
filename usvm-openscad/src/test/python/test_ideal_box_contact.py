"""A moving clipping plane can touch a probe without cutting any volume."""
import json
from math import inf, nextafter
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


LOW, HIGH = 2.8, 3.4
DOMAIN = (2.6, 3.6)
STOCK = "minkowski(){ cube(6); sphere(r=.5,$fn=16); }"
CLIP = "cube([4,4,h]);"
PART = "intersection(){" + STOCK + CLIP + "}"
YES, NO = "satisfied", "violated"


class IdealBoxContactTest(unittest.TestCase):
    def check(self, body, kind, domain, status, rows, budget=1):
        query = dict(kind=kind, min=[1, 1, LOW], max=[2, 2, HIGH])
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "clip.scad"
            path.write_text("module part(h) {" + body + "}")
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path, "--module", "part",
                "--inputs", json.dumps({"h": {"real": domain}}), "--trig-mode", "interval",
                "--geometry-engine", "ideal-csg", "--geometry", json.dumps(query),
                "--ideal-resolution", "0.002", "--interval-max-boxes", str(budget),
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        code = {"ideal_satisfied": 0, "ideal_violated": 1, "ideal_mixed": 1, "budget_exhausted": 3}[status]
        self.assertEqual((code, status), (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        metrics = analysis["metrics"]
        self.assertEqual((budget, budget), (metrics["boxesChecked"], metrics["geometryBoxChecks"]))
        self.assertEqual((0, 0, 0), (metrics["pointsChecked"], metrics["geometryEvaluations"],
                                     metrics["geometryPointDecisions"]))
        cover = analysis["idealCoverage"]
        self.assertEqual(code != 3, cover["complete"])
        observed = [(tuple(v["inputs"]["h"]), v["idealCsg"]["relation"]) for v in cover["leaves"]]
        observed.extend((tuple(v["h"]), None) for v in cover["unresolved"])
        self.assertEqual(rows, sorted(observed))

    def test_contact_belongs_to_the_correct_side_of_each_split(self):
        # At LOW the probe and clipped part share only a face. At HIGH no
        # positive-volume part of the probe remains uncovered.
        for kind, left, right, before, after in (
            ("intersects_box", LOW, nextafter(LOW, inf), NO, YES),
            ("disjoint_box", LOW, nextafter(LOW, inf), YES, NO),
            ("contains_box", nextafter(HIGH, -inf), HIGH, NO, YES),
        ):
            with self.subTest(kind=kind):
                spans = [(DOMAIN[0], left), (right, DOMAIN[1])]
                self.check(PART, kind, DOMAIN, "ideal_mixed", list(zip(spans, (before, after))), budget=3)
                # Each close pair already fits inside one resolution cell.
                neighbors = [(nextafter(left, -inf), left), (right, nextafter(right, inf))]
                for span, outcome in zip(neighbors, (before, after)):
                    self.check(PART, kind, span, "ideal_" + outcome, [(span, outcome)])

    def test_an_unvisited_child_is_not_a_proof(self):
        rows = [((DOMAIN[0], LOW), NO), ((nextafter(LOW, inf), DOMAIN[1]), None)]
        self.check(PART, "intersects_box", DOMAIN, "budget_exhausted", rows, budget=2)

    def test_prism_cut_checks_each_contact_and_the_strict_sliver_between_them(self):
        body = "difference(){cube(6);linear_extrude(h){square([4,1.5]);translate([0,1.5])square([4,2]);}}"
        intervals = [(DOMAIN[0], nextafter(LOW, -inf)), (LOW, LOW),
                     (nextafter(LOW, inf), nextafter(HIGH, -inf)), (HIGH, HIGH),
                     (nextafter(HIGH, inf), DOMAIN[1])]
        for kind, expected in (("contains_box", (YES, YES, NO, NO, NO)),
                               ("intersects_box", (YES, YES, YES, NO, NO)),
                               ("disjoint_box", (NO, NO, NO, YES, YES))):
            with self.subTest(kind=kind):
                self.check(body, kind, DOMAIN, "ideal_mixed", list(zip(intervals, expected)), budget=6)
        rows = list(zip(intervals, (NO, NO, NO, None, None)))
        self.check(body, "disjoint_box", DOMAIN, "budget_exhausted", rows, budget=4)

    def test_other_operands_still_control_the_result(self):
        # The cut removes the whole probe even where the moving box covers
        # it. A sibling union can instead fill the probe at every height.
        cut = "difference(){" + STOCK + "cube(5);}"
        for body in (PART.replace(STOCK, cut), PART.replace(CLIP, "cube([.5,4,h]);"),
                     PART.replace(CLIP, "cube([4,.5,h]);")):
            with self.subTest(body=body):
                self.check(body, "intersects_box", DOMAIN, "ideal_violated", [(DOMAIN, NO)])
        self.check(PART + "cube(5);", "contains_box", DOMAIN, "ideal_satisfied", [(DOMAIN, YES)])
