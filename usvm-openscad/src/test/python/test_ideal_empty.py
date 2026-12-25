"""Proofs of empty ideal CSG require evidence in the selected, completed tree."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


ZERO = "cube([2,0,2]);"
LOOP = "module run(xs){ for(i=xs) translate([i,0,0]) cube(1); } run(%s);"


class IdealEmptyTests(unittest.TestCase):
    def analyze(self, source, expected, *, kind="empty", interval=None, flags=()):
        inputs = {} if interval is None else {"x": {"real": interval}}
        if interval is not None:
            flags = (*flags, "--trig-mode", "interval", "--interval-max-boxes", "1")
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "part.scad"
            path.write_text(source)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path,
                "--inputs", json.dumps(inputs), "--geometry-engine", "ideal-csg",
                "--geometry", json.dumps(dict(kind=kind, dimension=3)), *flags,
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        self.assertEqual(expected, (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        self.assertEqual(report["status"], analysis["status"])
        self.assertEqual(0, analysis["metrics"]["geometryEvaluations"])
        if interval is not None:
            self.assertEqual(0, analysis["metrics"]["pointsChecked"])
        return analysis

    def check_empty(self, obs, proof, kind="empty"):
        self.assertEqual(dict(kind=kind, semantics="ideal_csg_without_native_meshing",
                              relation="satisfied" if kind == "empty" else "violated",
                              emptyProof=proof), obs)

    def test_empty_results_survive_the_opposite_query(self):
        for source, proof in (("union(){}", "empty_groups"), ("rotate([90,0,-90]) union(){}", "empty_groups"),
                              (LOOP % "[]", "empty_groups"), (ZERO, "empty_operands")):
            with self.subTest(source=source):
                direct = self.analyze(source, (0, "ideal_satisfied"))
                reverse = self.analyze(source, (1, "ideal_violated"), kind="nonempty")
                self.check_empty(direct["idealCsg"], proof)
                self.check_empty(reverse["idealCsg"], proof, "nonempty")
                self.assertEqual(1, direct["metrics"]["completedModels"])
                self.assertEqual(direct["metrics"], reverse["metrics"])

    def test_empty_operands_respect_their_boolean_roles(self):
        for body in ("difference(){" + ZERO + "cube(1);}",
                     "intersection(){cube(1);" + ZERO + "}", "intersection(){" + ZERO + "cube(1);}"):
            with self.subTest(body=body):
                result = self.analyze(body, (0, "ideal_satisfied"))
                self.check_empty(result["idealCsg"], "empty_operands")
        for body in ("difference(){cube(1);" + ZERO + "}", LOOP % "[1]", "union(){} cube(1);"):
            with self.subTest(body=body):
                obs = self.analyze(body, (1, "ideal_violated"))["idealCsg"]
                self.assertIn("witnessBox", obs)
                self.assertNotIn("emptyProof", obs)

    def test_absent_unsupported_and_interrupted_results_cannot_certify_emptiness(self):
        for source in ("module unused(){cube(1);}", "square(2);", "%cube(1);",
                       "cube([2,undef,-1]);", "scale([1,0,1]) cube(2);",
                       "difference(){cube(2); rotate(45) cube(8,center=true);}"):
            with self.subTest(source=source):
                result = self.analyze(source, (3, "inconclusive"))
                self.assertNotIn("emptyProof", result.get("idealCsg", {}))
        interrupted = self.analyze(ZERO + " assert(false);", (3, "inconclusive"),
                                   flags=("--assertion-coverage",))
        self.assertEqual("assertion", interrupted["reason"])
        self.assertNotIn("idealCsg", interrupted)

    def test_collapsed_cutter_cannot_reach_material_away_from_its_plane(self):
        for axis in range(3):
            scale = [1, 1, 1]
            scale[axis] = 0
            source = f"difference(){{cube(2); scale({scale}) cube(2);}}"
            obs = self.analyze(source, (1, "ideal_violated"))["idealCsg"]
            self.assertGreater(obs["witnessBox"]["min"][axis], 0)
            self.assertNotIn("emptyProof", obs)

    def test_empty_sibling_needs_no_inverse_when_the_scale_can_vanish(self):
        source = "x=0; cube(2); scale([x,1,1]) union(){}"
        cover = self.analyze(source, (0, "ideal_satisfied"), kind="nonempty", interval=[-1, 1])["idealCoverage"]
        self.assertTrue(cover["complete"])
        leaf, = cover["leaves"]
        self.assertEqual({"x": [-1, 1]}, leaf["inputs"])
        self.assertIn("witnessBox", leaf["idealCsg"])

    def test_whole_interval_needs_a_uniform_reason(self):
        source = "x=0; cube([2,x,2]);"
        cover = self.analyze(source, (0, "ideal_satisfied"), interval=[-1, 0])["idealCoverage"]
        self.assertTrue(cover["complete"])
        self.assertEqual([], cover["unresolved"])
        leaf, = cover["leaves"]
        self.assertEqual({"x": [-1, 0]}, leaf["inputs"])
        self.check_empty(leaf["idealCsg"], "empty_operands")
        mixed = self.analyze(source, (3, "inconclusive"), interval=[-1, 1],
                             flags=("--ideal-resolution", "2"))["idealCoverage"]
        self.assertFalse(mixed["complete"])
        self.assertEqual([], mixed["leaves"])
        self.assertEqual([{"x": [-1, 1]}], mixed["unresolved"])
