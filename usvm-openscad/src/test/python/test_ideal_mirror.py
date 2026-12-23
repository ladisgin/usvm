"""Argument preservation and ideal mirror certificates for OpenSCAD 2021.01."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from peg_machine import compile_source


NONEMPTY = {"kind": "nonempty", "dimension": 3}
BODY = "translate([2,3,4]) cube([1,2,3]);"


class IdealMirrorTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / "part.scad"

    def analyze(self, expected, engine="ideal-csg", domain=None):
        inputs = {} if domain is None else {"t": {"real": domain}}
        flags = [] if domain is None else ["--trig-mode", "interval", "--interval-max-boxes", "1"]
        proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.path,
                               "--standard", "2021.01", "--inputs", json.dumps(inputs),
                               "--geometry-engine", engine, "--geometry", json.dumps(NONEMPTY), *flags],
                              capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        self.assertEqual(expected, (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        analysis = report.get("analysis", report)
        if engine == "ideal-csg":
            self.assertEqual(0, analysis["metrics"]["geometryEvaluations"])
        return analysis

    def test_omitted_and_undefined_keep_distinct_calls_and_the_native_warning(self):
        def mirror_nodes(value):
            if isinstance(value, list):
                if value[:3] == ["op", "geom_node", ["lit", "mirror"]]:
                    yield value
                for child in value:
                    yield from mirror_nodes(child)

        for arg, labels in (("", []), ("undef", [None])):
            with self.subTest(arg=arg):
                self.path.write_text(f"mirror({arg}) {BODY}")
                node, = mirror_nodes(compile_source(self.path, {}, geometry=NONEMPTY)["goal"])
                self.assertEqual(["lit", labels], node[3])
                self.assertEqual(len(labels), len(node[4]) - 1)
                for engine, status in (("native", "inconclusive"), ("symbolic", "unsupported")):
                    report = self.analyze((3, status), engine)
                    self.assertIn("WARNING: Unable to convert mirror(undef)", report["reason"])
                self.analyze((3, "inconclusive"))

    def test_reflection_of_an_asymmetric_solid(self):
        for arg, bounds in [("[1,0,0]", [(-3, -2), (3, 5), (4, 7)]),
                            ("v=[1,1]", [(-5, -3), (-3, -2), (4, 7)]),
                            ("[0,0,-2]", [(2, 3), (3, 5), (-7, -4)])]:
            with self.subTest(arg=arg):
                self.path.write_text(f"mirror({arg}) {BODY}")
                box = self.analyze((0, "ideal_satisfied"))["idealCsg"]["witnessBox"]
                for (a, b), lo, hi in zip(bounds, box["min"], box["max"], strict=True):
                    self.assertTrue(a < lo < hi < b, box)

    def test_reflected_cutter_and_degenerate_normal(self):
        self.path.write_text("difference(){ cube(2); mirror([1,0]) translate([-2,0,0]) cube(2); }")
        self.analyze((3, "inconclusive"))
        self.path.write_text("mirror([0,0,0]) cube(2);")
        self.analyze((3, "inconclusive"))

    def test_a_single_proof_for_the_entire_normal_interval(self):
        self.path.write_text("t=0; mirror([1,t,0]) " + BODY)
        analysis = self.analyze((0, "ideal_satisfied"), domain=[-.005, .005])
        self.assertEqual(0, analysis["metrics"]["pointsChecked"])
        leaf, = analysis["idealCoverage"]["leaves"]
        self.assertEqual({"t": [-.005, .005]}, leaf["inputs"])
        self.assertLess(leaf["idealCsg"]["witnessBox"]["max"][0], -2)
