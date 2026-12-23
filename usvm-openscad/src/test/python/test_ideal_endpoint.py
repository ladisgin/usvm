"""An endpoint can follow a separate path even when both paths agree on the probe."""
import json
import math
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class IdealEndpointTest(unittest.TestCase):
    before = [1., math.nextafter(1.2, 1.)]
    last = [1.2, 1.2]

    def check(self, condition, status, leaves, pending=(), *, other="cube(.5);", boxes=3, resolution=.002,
              refinements=1, forks=1):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "edge.scad"
            path.write_text(f"h=1; if ({condition}) cube(2); else {other}")
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path,
                "--inputs", '{"h":{"real":[1,1.2]}}', "--trig-mode", "interval",
                "--geometry-engine", "ideal-csg", "--geometry",
                '{"kind":"contains_box","min":[1,1,1],"max":[1.5,1.5,1.5]}',
                "--ideal-resolution", str(resolution), "--interval-max-boxes", str(boxes),
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        code = {"ideal_satisfied": 0, "ideal_mixed": 1, "budget_exhausted": 3, "inconclusive": 3}[status]
        self.assertEqual((code, status), (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        cover = analysis["idealCoverage"]
        self.assertEqual(not pending, cover["complete"])
        self.assertEqual(leaves, [(v["inputs"]["h"], v["idealCsg"]["relation"]) for v in cover["leaves"]])
        self.assertEqual([{"h": span} for span in pending], cover["unresolved"])
        metrics = analysis["metrics"]
        self.assertEqual((refinements + len(leaves), forks, len(leaves)),
                         (metrics["boxesChecked"], metrics["forks"], metrics["geometryBoxChecks"]))
        self.assertEqual((0, 0, 0), (metrics["pointsChecked"], metrics["geometryEvaluations"],
                                     metrics["geometryPointDecisions"]))

    def test_upper_endpoint_can_change_the_geometry(self):
        self.check("h < 1.2", "ideal_mixed", [(self.before, "satisfied"), (self.last, "violated")])

    def test_reversed_comparison_isolates_the_lower_endpoint(self):
        after = [math.nextafter(1., 1.2), 1.2]
        self.check("1 >= h", "ideal_mixed", [([1., 1.], "satisfied"), (after, "violated")])

    def test_identical_solids_on_both_paths_still_require_two_proofs(self):
        self.check("h == 1.2", "ideal_satisfied", [(self.before, "satisfied"), (self.last, "satisfied")],
                   other="cube([2,2,2]);")

    def test_refinement_inside_a_branch_retains_the_outer_cut(self):
        # The nominal false path keeps h=1 in its closed interval.
        # The product comparison asks for refinement before the path ends.
        after = [math.nextafter(1., 1.2), 1.2]
        self.check("h == 1", "ideal_mixed", [([1., 1.], "satisfied"), (after, "violated")],
                   other="if (h * 2 > 2) cube(.5); else cube(2);")

    def test_both_endpoint_guards_are_reevaluated_on_the_remaining_range(self):
        middle = [math.nextafter(1., 1.2), self.before[1]]
        self.check("h == 1 || h == 1.2", "ideal_mixed",
                   [([1., 1.], "satisfied"), (middle, "violated"), (self.last, "satisfied")],
                   boxes=5, refinements=2, forks=3)

    def test_budget_keeps_the_untested_endpoint_pending(self):
        self.check("h < 1.2", "budget_exhausted", [(self.before, "satisfied")], [self.last], boxes=2)

    def test_resolution_still_limits_refinement(self):
        self.check("h < 1.2", "inconclusive", [], [[1., 1.2]], resolution=.25)
