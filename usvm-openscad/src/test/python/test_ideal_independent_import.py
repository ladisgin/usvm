"""Independent material beside an active, unavailable STL or SVG in the ideal CSG."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


VOLUME = dict(kind="nonempty", dimension=3)
EMPTY = dict(kind="empty", dimension=3)
BOX = dict(kind="contains_box", min=[.5] * 3, max=[1] * 3)
STL = 'import("relief.stl");'
SVG = 'import("cam.svg");'
YES, NO, UNKNOWN = (0, "ideal_satisfied"), (1, "ideal_violated"), (3, "inconclusive")


class IdealIndependentImportTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.path = Path(work.name) / "body.scad"

    def analyze(self, body, expected, query=VOLUME):
        self.path.write_text(body)
        result = subprocess.run([
            os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.path,
            "--standard", "2021.01", "--backend", "CGAL", "--inputs", "{}",
            "--geometry-engine", "ideal-csg", "--reclaim-call-nodes", "--geometry", json.dumps(query),
        ], capture_output=True, text=True, timeout=60)
        report = json.loads(result.stdout)
        self.assertEqual(expected, (result.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        self.assertEqual(0, analysis["metrics"]["geometryEvaluations"])
        observation = analysis.get("idealCsg", {})
        if expected == UNKNOWN:
            self.assertNotIn("emptyProof", observation)
            self.assertNotIn("witnessBox", observation)
        else:
            self.assertEqual(1, analysis["metrics"]["completedModels"])
            self.assertEqual(query["kind"], observation["kind"])
            self.assertEqual("satisfied" if expected == YES else "violated", observation["relation"])
        return analysis

    def test_nested_union_in_both_orders(self):
        # The transformed cube occupies [4, 8] x [0, 2] x [0, 2].
        probe = dict(BOX, min=[5, .5, .5], max=[6, 1, 1])
        for terms in (STL + "cube(2);", "cube(2);" + STL):
            body = "translate([4,0,0]) scale([2,1,1]) union(){\n" + terms + "}"
            for query, expected in ((VOLUME, YES), (EMPTY, NO), (probe, YES),
                                    (dict(probe, kind="intersects_box"), YES),
                                    (dict(probe, kind="disjoint_box"), NO)):
                with self.subTest(terms=terms, query=query):
                    result = self.analyze(body, expected, query)
                    missing, = result["deferredImports"]
                    self.assertIn("relief.stl", missing["reason"])
                    self.assertEqual(2, missing["source"]["line"])
                    if query in (VOLUME, EMPTY):
                        box = result["idealCsg"]["witnessBox"]
                        for i, (low, high) in enumerate(((4, 8), (0, 2), (0, 2))):
                            self.assertTrue(low <= box["min"][i] < box["max"][i] <= high, box)

    def test_unknown_import_cannot_establish_material_or_emptiness(self):
        for body in (STL, "linear_extrude(4) " + SVG, "cube(0);" + STL):
            for query in (VOLUME, EMPTY):
                with self.subTest(body=body, query=query):
                    result = self.analyze(body, UNKNOWN, query)
                    self.assertTrue(result["deferredImports"])
        # Beyond the known cube all three answers depend on the relief.
        for kind in ("contains_box", "intersects_box", "disjoint_box"):
            with self.subTest(kind=kind):
                self.analyze("translate([4,0,0]) cube(2);" + STL, UNKNOWN, dict(BOX, kind=kind))

    def test_an_extruded_svg_difference_does_not_affect_the_other_part(self):
        cam = 'linear_extrude(4) difference(){ import("cam.svg"); import("hex.svg"); }'
        post = "difference(){ cube(4); translate([0,0,2]) cube(5); }"
        result = self.analyze(cam + post, YES, BOX)
        reasons = [item["reason"] for item in result["deferredImports"]]
        self.assertEqual(2, len(reasons))
        for name in ("cam.svg", "hex.svg"):
            self.assertTrue(any(name in reason for reason in reasons), reasons)
        # The post is cut away here. Only the unknown cam could fill the probe.
        self.analyze(cam + post, UNKNOWN, dict(BOX, min=[.5, .5, 3], max=[1, 1, 3.5]))
        self.analyze(cam, UNKNOWN)

    def test_required_operands_and_outer_cuts(self):
        for body in ("difference(){cube(2);" + STL + "}",
                     "difference(){" + STL + "translate([4,0,0]) cube(2);}",
                     "intersection(){cube(2);" + STL + "}",
                     "difference(){union(){translate([4,0,0]) cube(2);" + STL + "} translate([3,0,0]) cube(4);}",
                     "difference(){cube(2); linear_extrude(4) " + SVG + "}"):
            with self.subTest(body=body):
                self.analyze(body, UNKNOWN)
                self.analyze(body, UNKNOWN, BOX)

    def test_mixed_dimensions_cannot_supply_a_sibling_witness(self):
        self.analyze("cube(2);" + SVG, UNKNOWN)
        self.analyze(SVG + "cube(2);", UNKNOWN, BOX)
        self.analyze("square(2);" + STL, UNKNOWN, dict(VOLUME, dimension=2))
        self.analyze("cube(2); linear_extrude(4) " + STL, UNKNOWN)
        module = 'module face(ext){ import(str("face.", ext)); }'
        self.analyze(module + 'cube(2); face("stl"); face("svg");', UNKNOWN)

    def test_root_selection_precedes_proof_but_not_assertions(self):
        self.analyze("cube(2); !" + STL, UNKNOWN, BOX)
        self.analyze("translate([4,0,0]) !union(){cube(2);" + STL + "}", YES, BOX)
        self.analyze("!cube(2);" + STL, YES, BOX)
        result = self.analyze("!cube(2);" + STL + "assert(false);", UNKNOWN)
        self.assertEqual("assertion", result["reason"])
        self.assertEqual(1, result["metrics"]["assertionChecks"])
        self.assertIn("relief.stl", result["deferredImports"][0]["reason"])
        self.assertNotIn("idealCsg", result)

    def test_computed_name_is_evaluated_at_each_call_site(self):
        module = 'module face(n){\n import(file=str("face_", n, ".stl"));\n}\n'
        body = module + "face(22); face(24); if(false) face(11); cube(2);"
        errors = self.analyze(body, YES, BOX)["deferredImports"]
        self.assertCountEqual([item["reason"] for item in errors], [
            "Computed import asset was not loaded: face_22.stl",
            "Computed import asset was not loaded: face_24.stl",
        ])
        self.assertTrue(all(item["source"]["line"] == 2 for item in errors))
        self.analyze(module + "face(22); face(24);", UNKNOWN)
        guarded = module.replace('str("face_"', 'assert(n > 0) str("face_"')
        failure = self.analyze(guarded + "cube(2); face(22); face(0);", UNKNOWN)
        self.assertEqual("assertion", failure["reason"])
        self.assertEqual(2, failure["metrics"]["assertionChecks"])

    def test_unsupported_computed_format_is_an_error_even_if_hidden(self):
        for prefix in ("cube(2); %", "!cube(2); "):
            for name in ('str("no", ".bad")', 'str("dir/", ".stl")'):
                with self.subTest(prefix=prefix, name=name):
                    result = self.analyze(prefix + f"import({name});", UNKNOWN)
                    self.assertEqual("Unsupported computed import format", result["reason"])
                    self.assertNotIn("deferredImports", result)

    def test_trailing_directory_syntax_is_a_lazy_error(self):
        for name in ("missing.stl/", "missing.stl/."):
            with self.subTest(name=name):
                body = f'import("{name}"); cube(2);'
                self.analyze("if(false) " + body, YES)
                result = self.analyze(body, UNKNOWN)
                self.assertEqual("Expected an import filename", result["reason"])
                self.assertNotIn("deferredImports", result)

    def test_computed_name_does_not_load_an_existing_svg(self):
        self.path.with_name("cam.svg").write_text(
            '<svg xmlns="http://www.w3.org/2000/svg" width="20mm" height="12mm">'
            '<path d="M1 2 L9 2 9 8 1 8z" fill="none" stroke="#000" stroke-width=".1"/></svg>')
        literal = self.analyze("linear_extrude(4) " + SVG, YES)
        self.assertNotIn("deferredImports", literal)
        dynamic = 'module part(name){ linear_extrude(4) import(str(name, ".svg")); } part("cam");'
        result = self.analyze(dynamic, UNKNOWN)
        error, = result["deferredImports"]
        self.assertEqual("Computed import asset was not loaded: cam.svg", error["reason"])
        self.analyze(dynamic + "cube(2);", YES, BOX)
