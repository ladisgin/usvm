"""Check rounded extrusions for a full input interval without meshing."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class IdealExtrudedCoreTest(unittest.TestCase):
    def check(self, profile, kind, status, *, prefix=""):
        source = f"""
            h=2; $fn=16;
            module plate() {{
                linear_extrude(height=h, center=true)
                    minkowski() {{
                        square([h,2], center=true);
                        {profile}
                    }}
            }}
            minkowski() {{ {prefix} plate(); sphere(r=1); }}
        """
        probe = dict(kind=kind, min=[-1.55, -.1, 1.45], max=[-1.45, .1, 1.55])
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "plate.scad"
            path.write_text(source)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path,
                "--inputs", '{"h":{"real":[2,4]}}', "--trig-mode", "interval",
                "--geometry-engine", "ideal-csg", "--geometry", json.dumps(probe),
                "--interval-max-boxes", "1", "--ideal-resolution", "2",
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        code = {"ideal_satisfied": 0, "ideal_violated": 1, "inconclusive": 3}[status]
        self.assertEqual((code, status), (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        metrics = report["analysis"]["metrics"]
        self.assertEqual((1, 0, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"],
                                        metrics["geometryPointDecisions"], metrics["geometryEvaluations"]))
        cover = report["analysis"]["idealCoverage"]
        domain = {"h": [2, 4]}
        self.assertEqual(code != 3, cover["complete"])
        if code == 3:
            self.assertEqual([], cover["leaves"])
            self.assertEqual([domain], cover["unresolved"])
        else:
            leaf, = cover["leaves"]
            self.assertEqual(domain, leaf["inputs"])
            self.assertEqual(status, "ideal_" + leaf["idealCsg"]["relation"])

    def test_sphere_reaches_past_the_prism_on_two_axes(self):
        self.check("circle(r=.1);", "contains_box", "ideal_satisfied")
        self.check("circle(r=.1);", "disjoint_box", "ideal_violated")

    def test_moving_circle_can_move_the_entire_plate(self):
        # h=2 covers the probe. At h=4 the centre of the disk is at X=6.
        self.check("translate([3*(h-2),0]) circle(r=.1);", "contains_box", "inconclusive")

    def test_empty_first_operand_does_not_replace_the_plate_profile(self):
        self.check("circle(r=.1);", "contains_box", "ideal_satisfied", prefix="cube(0);")
