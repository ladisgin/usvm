"""Inspect local polygon planarity on evaluated CSG paths through the installed CLI."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


QUERY = {"kind": "polyhedron_planar", "identity": "csg6"}
PANEL = """
module panel(single, h) {
    points = [[0,0,1],[1,0,1],[2,0,1],[2,2,1],[0,2,h]];
    if (single)
        polyhedron(points, [[0,1,2,3,4]]);
    else
        polyhedron(points, [[0,1,4],[1,3,4],[1,2,3]]);
}
"""


class PolyhedronPlanarTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.source = Path(work.name) / "part.scad"

    def analyze(self, code, status, engine, inputs, *args, query=QUERY):
        cmd = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.source,
               "--geometry", json.dumps(query), "--geometry-engine", engine, "--inputs", json.dumps(inputs), *args]
        run = subprocess.run(cmd, capture_output=True, text=True, timeout=90)
        self.assertEqual(code, run.returncode, (run.stdout, run.stderr))
        report = json.loads(run.stdout)
        self.assertEqual(status, report["status"], report)
        return report

    def test_witness_depends_on_both_branch_and_printed_height(self):
        # The first three vertices are collinear. Only the pentagon needs a
        # planarity check, and 1.000001 rounds back to 1 in the CSG export.
        self.source.write_text(PANEL)
        args = ("--module", "panel")
        for engine in ("symbolic", "native"):
            self.analyze(0, "no_violation", engine, {"single": [True], "h": [1.000001]}, *args)
            self.analyze(0, "no_violation", engine, {"single": [False], "h": [1.00001]}, *args)
            report = self.analyze(1, "confirmed", engine, {"single": [False, True], "h": [1.000001, 1.00001]}, *args)
            self.assertEqual({"single": True, "h": 1.00001}, report.get("analysis", report)["inputs"])
            if engine == "symbolic":
                self.assertEqual("postcondition", report["analysis"]["reason"])
                self.assertGreater(report["analysis"]["metrics"]["forks"], 0)
                self.assertEqual("geometry", report["replay"]["reason"])
            self.assertEqual(dict(QUERY, passed=False, vertices=5, faces=1, faceIndices=[0]),
                             report.get("replay", report)["observation"])

    def test_all_warped_faces_before_boolean_operations(self):
        self.source.write_text("""
            dz=0;
            difference() {
                cube(1);
                translate([20,0,0])
                    polyhedron([[0,0,0],[1,0,0],[1,1,dz],[0,1,0],
                                [0,0,2],[1,0,2],[1,1,2],[0,1,2+dz]],
                               [[0,1,2,3],[4,5,1,0],[7,6,5,4],[5,6,2,1],[6,7,3,2],[7,4,0,3]]);
            }
        """)
        for engine in ("symbolic", "native"):
            self.analyze(0, "no_violation", engine, {"dz": [0]})
            report = self.analyze(1, "confirmed", engine, {"dz": [0.25]})
            self.assertEqual(dict(QUERY, passed=False, vertices=8, faces=6, faceIndices=[0, 2]),
                             report.get("replay", report)["observation"])

    def test_coincident_and_collinear_points_are_coplanar(self):
        self.source.write_text("polyhedron([[1,1,1],[1,1,1],[2,2,2],[3,3,3]], [[0,1,2,3]]);")
        for engine in ("symbolic", "native"):
            self.analyze(0, "no_violation", engine, {})

    def test_invalid_mesh_is_not_a_planarity_witness(self):
        for faces in ("[]", "[[0,1]]", "[[0,1,2,0]]", "[[0,1,2,4]]"):
            with self.subTest(faces=faces):
                self.source.write_text(f"polyhedron([[0,0,0],[1,0,0],[1,1,0],[0,1,0]], {faces});")
                self.analyze(3, "unsupported", "symbolic", {})
        self.source.write_text(PANEL + "panel(true, 2); panel(false, 2);")
        self.analyze(3, "unsupported", "symbolic", {})
        self.analyze(3, "inconclusive", "native", {})

    def test_query_requires_a_standalone_finite_domain(self):
        self.source.write_text(PANEL + "h=1; panel(true, h);")
        report = self.analyze(2, "error", "symbolic", {"h": {"real": [1, 2]}}, "--trig-mode", "interval")
        self.assertIn("requires finite inputs", report["reason"])
        self.analyze(2, "error", "symbolic", {}, query=dict(QUERY, identity="index"))
        self.analyze(2, "error", "symbolic", {}, query={"kind": "all", "checks": [QUERY]})

    def test_only_distinct_meshes_consume_the_geometry_budget(self):
        self.source.write_text(PANEL + "d=1; panel(false, d>0 ? 2 : 1);")
        args = ("--max-geometry-evaluations", "1")
        report = self.analyze(0, "no_violation", "symbolic", {"d": [1, 2, 3]}, *args)
        metrics = report["analysis"]["metrics"]
        self.assertEqual((3, 1), (metrics["completedModels"], metrics["geometryEvaluations"]))
        self.analyze(3, "budget_exhausted", "symbolic", {"d": [-1, 1]}, *args)
