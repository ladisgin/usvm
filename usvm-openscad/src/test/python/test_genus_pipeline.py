"""Exercise the genus of a single solid's exterior through the installed CLI."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


ZERO = {"kind": "genus", "value": 0}
ONE = {"kind": "genus", "value": 1}


class GenusPipelineTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory(prefix="genus project ")
        self.addCleanup(work.cleanup)
        self.model = Path(work.name) / "main.scad"

    def analyze(self, code, status, query, *args):
        command = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.model,
                   "--geometry", json.dumps(query), *args]
        run = subprocess.run(command, capture_output=True, text=True, timeout=90)
        self.assertEqual(code, run.returncode, (run.stdout, run.stderr))
        result = json.loads(run.stdout)
        self.assertEqual(status, result["status"], result)
        return result

    def test_module_crosses_floor_beside_enclosed_cavity(self):
        # The inner cube adds a second shell. Summing Euler characteristics
        # would hide the through channel in the second configuration.
        self.model.write_text("""
module plate(depth) {
    difference() {
        cube(10);
        translate([2,2,-1]) cube([2,2,depth]);
        translate([6,6,6]) cube(2);
    }
}
cube(1);
""")
        for engine in ("symbolic", "native"):
            with self.subTest(engine=engine):
                args = ("--module", "plate", "--geometry-engine", engine, "--inputs")
                self.analyze(0, "no_violation", ZERO, *args, '{"depth":[10]}')
                result = self.analyze(1, "confirmed", ZERO, *args, '{"depth":[10,12]}')
                self.assertEqual({"depth": 12}, result.get("analysis", result)["inputs"])
                if engine == "symbolic":
                    self.assertEqual("geometry", result["replay"]["reason"])
                    self.assertEqual("confirmed", result["replay"]["status"])
                obs = result.get("replay", result)["observation"]
                self.assertEqual("genus", obs["kind"])
                self.assertIs(obs["passed"], False)
                self.assertEqual(1, obs["genus"])
                self.assertEqual(1, obs["cavities"])
                self.assertEqual(0, obs["euler"])

    def test_bent_channel_and_conjunction(self):
        # The two cuts meet inside the cube, opening on the bottom and right.
        self.model.write_text("""
difference() {
    cube(10);
    translate([4,4,-1]) cube([2,2,7]);
    translate([5,4.5,4]) cube([6,1,1]);
}
""")
        solid = {"kind": "nonempty", "dimension": 3}
        self.analyze(0, "no_violation", {"kind": "all", "checks": [solid, ONE]})
        failed = self.analyze(1, "confirmed", {"kind": "all", "checks": [solid, ZERO]})
        first, second = failed["replay"]["observation"]["checks"]
        self.assertIs(first["passed"], True)
        self.assertEqual(1, second["genus"])
        self.assertIs(second["passed"], False)

    def test_two_distinct_channels(self):
        self.model.write_text("""
difference() {
    cube(10);
    translate([2,2,-1]) cube([2,2,12]);
    translate([6,6,-1]) cube([2,2,12]);
}
""")
        self.analyze(0, "no_violation", {"kind": "genus", "value": 2})
        result = self.analyze(1, "confirmed", ONE)
        self.assertEqual(2, result["replay"]["observation"]["genus"])

    def test_invalid_bodies_are_not_violations(self):
        for source, reason in (("difference(){cube();cube();}", "genus requires a nonempty solid"),
                               ("union(){cube();translate([2,0,0])cube();}", "genus requires one solid"),
                               ("union(){cube();translate([1,1,0])cube();}", "Nonmanifold Nef")):
            self.model.write_text(source)
            for engine, status in (("symbolic", "unsupported"), ("native", "inconclusive")):
                with self.subTest(engine=engine, source=source):
                    result = self.analyze(3, status, ZERO, "--geometry-engine", engine)
                    self.assertIn(reason, result.get("analysis", result)["reason"])
                    self.assertNotIn("replay", result)

    def test_invalid_expected_genus(self):
        self.model.write_text("cube();")
        for query in ({"kind": "genus"}, dict(ZERO, dimension=3), dict(ZERO, value=True),
                      dict(ZERO, value=-1), dict(ZERO, value=1.5), dict(ZERO, value="1")):
            with self.subTest(query=query):
                self.analyze(2, "error", query)

    def test_continuous_domain_rejected_even_within_all(self):
        self.model.write_text("x=1; cube(x);")
        for query in (ZERO, {"kind": "all", "checks": [{"kind": "nonempty", "dimension": 3}, ZERO]}):
            with self.subTest(query=query):
                self.analyze(2, "error", query, "--inputs", '{"x":{"real":[1,2]}}', "--trig-mode", "interval")
