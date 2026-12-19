"""Check the rendered material of a parametric part through the installed distribution."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class GeometryPipelineTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory(prefix="geometry project ")
        self.addCleanup(work.cleanup)
        self.work = Path(work.name)
        self.model = self.work / "main.scad"
        self.cli = os.environ["USVM_OPENSCAD_TEST_CLI"]

    def analyze(self, code, status, query, *args):
        spec = self.work / "property.json"
        spec.write_text(json.dumps(query))
        proc = subprocess.run([self.cli, "analyze", self.model, "--geometry", "@" + str(spec), *args],
                              text=True, capture_output=True, timeout=90)
        self.assertEqual(code, proc.returncode, (proc.stdout, proc.stderr))
        report = json.loads(proc.stdout)
        self.assertEqual(status, report["status"], report)
        return report

    def test_edge_contact_has_interior_despite_nonmanifold_boundary(self):
        self.model.write_text("union() { cube(); translate([1,1,0]) cube(); }")
        empty = {"kind": "empty", "dimension": 3}
        solid = {"kind": "nonempty", "dimension": 3}
        bounds = {"kind": "bounds", "min": [0,0,0], "max": [2,2,1], "tolerance": 0.001}
        for engine in ("native", "symbolic"):
            options = ("--geometry-engine", engine, "--inputs", "{}")
            self.analyze(0, "no_violation", solid, *options)
            report = self.analyze(1, "confirmed", empty, *options)
            if engine == "symbolic":
                self.assertIs(report["replay"]["observation"]["empty"], False)
        self.analyze(0, "no_violation", {"kind": "all", "checks": [solid, solid]})
        report = self.analyze(3, "unsupported", {"kind": "all", "checks": [solid, bounds]})
        self.assertIn("Nonmanifold Nef", report["analysis"]["reason"])

    def test_ascii_stl_rounding_can_make_distinct_vertices_collinear(self):
        self.model.write_text("""
polyhedron([[0,1,0],[2,1,0],[1,x,0],[0,0,1]],[[0,2,1],[0,1,3],[1,2,3],[2,0,3]]);
""")
        query = {"kind": "ascii_stl_nondegenerate"}
        for engine in ("symbolic", "native"):
            options = ("--geometry-engine", engine, "--inputs")
            self.analyze(0, "no_violation", query, *options, '{"x":[2]}')
            report = self.analyze(1, "confirmed", query, *options, '{"x":[2,1.000001]}')
            self.assertEqual({"x": 1.000001}, report.get("analysis", report)["inputs"])
            if engine == "symbolic":
                measured = report["replay"]["observation"]
                self.assertEqual(4, measured["triangles"])
                self.assertEqual(1, measured["degenerateTriangles"])
                self.assertEqual(3, len(set(map(tuple, measured["firstDegenerate"]))))

    def test_polyhedron_intersection_before_boolean(self):
        self.model.write_text("""
difference() {
    cube(1);
    translate([20,0,0])
        polyhedron([[0,0,0],[4,0,0],[0,4,0],[x,1,-1],[x,1,1],[x,2,1]], [[0,1,2],[3,4,5]]);
}
""")
        query = {"kind": "polyhedron_simple", "identity": "csg6"}
        for engine in ("symbolic", "native"):
            options = ("--geometry-engine", engine, "--inputs")
            self.analyze(0, "no_violation", query, *options, '{"x":[5]}')
            report = self.analyze(1, "confirmed", query, *options, '{"x":[5,1]}')
            self.assertEqual({"x": 1}, report.get("analysis", report)["inputs"])
            if engine == "symbolic":
                result = report["replay"]["observation"]
                self.assertEqual("intersection", result["defect"])
                self.assertEqual([0, 1], result["faceIndices"])
        self.analyze(2, "error", dict(query, identity="index"))
        self.model.write_text("polyhedron([[0,0,0],[1,0,0],[1,1,0],[0,1,0]], [[0,1,2,3]]);")
        self.analyze(3, "unsupported", query)

    def test_polyhedron_edges(self):
        self.model.write_text("""
module shell(k=1, reverse=false) {
    translate([10,0,0])
        polyhedron(points=[[1,0,0],[k,0,0],[0,1,0],[0,0,1]],
                   faces=[reverse ? [0,1,2] : [0,2,1],[0,1,3],[1,2,3],[2,0,3]]);
}
shell();
""")
        query = {"kind": "polyhedron_edges", "identity": "csg6"}
        inputs = ('--module', 'shell', '--inputs', '{"k":[2,1.000001]}')
        self.analyze(0, "no_violation", dict(query, identity="index"), *inputs)
        for engine in ("symbolic", "native"):
            report = self.analyze(1, "confirmed", query, *inputs, "--geometry-engine", engine)
            self.assertEqual({"k": 1.000001}, report.get("analysis", report)["inputs"])
            if engine == "symbolic":
                self.assertEqual(2, report["replay"]["observation"]["collapsedFaces"])
                self.assertEqual(2, report["analysis"]["metrics"]["geometryEvaluations"])
        report = self.analyze(1, "confirmed", query, "--module", "shell", "--inputs", '{"k":[2],"reverse":[true]}')
        self.assertEqual(3, report["replay"]["observation"]["sameDirectionPairs"])
        self.analyze(2, "error", dict(query, identity="other"))
        self.analyze(2, "error", {"kind": "all", "checks": [query]})
        self.model.write_text("polyhedron([[0,0,0],[1,0,0],[0,1,0]], [[0,1,2]]);")
        report = self.analyze(1, "confirmed", query)
        self.assertEqual({"1": 3}, report["replay"]["observation"]["edgeIncidences"])
        self.model.write_text(self.model.read_text() * 2)
        self.analyze(3, "unsupported", query)

    def test_polyhedron_edges_round_half_away_from_zero(self):
        query = {"kind": "polyhedron_edges", "identity": "csg6"}
        for sign in (1, -1):
            with self.subTest(sign=sign):
                self.model.write_text(f"""
polyhedron(points=[[{sign * 1.015625},0,0],[{sign * 1.01563},0,0],[0,1,0],[0,0,1]],
           faces=[[0,2,1],[0,1,3],[1,2,3],[2,0,3]]);
""")
                report = self.analyze(1, "confirmed", query)
                self.assertEqual(3, report["replay"]["observation"]["vertices"])

    def test_hybrid_finite_bounds_and_fallback(self):
        self.model.write_text("h=2; cube([1,1,h]);")
        query = {"kind": "bounds", "min": [0,0,0], "max": [1,1,2], "tolerance": 0.001}
        args = ("--geometry-engine", "hybrid")
        found = self.analyze(1, "confirmed", query, *args, "--inputs", '{"h":[2,3]}')
        self.assertEqual({"h": 3}, found["analysis"]["inputs"])
        metrics = found["analysis"]["metrics"]
        self.assertGreater(metrics["analyticalDecisions"], 0)
        self.assertEqual((0, 0), (metrics["geometryEvaluations"], metrics["geometryFallbacks"]))
        self.assertFalse(found["replay"]["observation"]["passed"])
        self.model.write_text("cube(2);")
        probe = {"kind": "contains_box", "min": [0,0,0], "max": [1,1,1]}
        metrics = self.analyze(0, "no_violation", probe, *args)["analysis"]["metrics"]
        self.assertEqual(0, metrics["analyticalDecisions"])
        self.assertEqual((1, 1), (metrics["geometryEvaluations"], metrics["geometryFallbacks"]))

    def test_hybrid_primitive_bounds_match_native(self):
        for source, lo, hi in (
            ("sphere(d=4,$fn=5);", [-1.618034, -1.902113, -1.732051], [2, 1.902113, 1.732051]),
            ("cylinder(h=3,r1=2,r2=1,$fn=5);", [-1.618034, -1.902113, 0], [2, 1.902113, 3]),
            ("translate([1,2,3]) linear_extrude(height=4,center=true) square([2,3]);",
             [1, 2, 1], [3, 5, 5]),
            ("linear_extrude(2) square(4,center=true);", [-2, -2, 0], [2, 2, 2]),
        ):
            with self.subTest(source=source):
                self.model.write_text(source)
                query = {"kind": "bounds", "min": lo, "max": hi, "tolerance": 0.001}
                self.analyze(0, "no_violation", query, "--geometry-engine", "native")
                report = self.analyze(0, "no_violation", query, "--geometry-engine", "hybrid")
                metrics = report["analysis"]["metrics"]
                self.assertEqual((1, 0), (metrics["analyticalDecisions"], metrics["geometryEvaluations"]))

    def test_hybrid_cylinder_support_preserves_longitudes_and_rotation_order(self):
        for shape, low, high in (
            ("rotate([0,0,60]) cylinder(r=2,h=3,$fn=3);",
             [-2, -1.732051, 0], [1, 1.732051, 3]),
            ("rotate([12,23,34]) translate([1,-2,1]) cylinder(r=2,h=3,$fn=5);",
             [0.356889, -2.996169, -0.654571], [4.981107, 0.914453, 3.685261]),
            ("translate([-3.535533906,0,0]) rotate([0,-45,0]) cylinder(d=10,h=20,center=true);",
             [-14.142136, -5, -10.606602], [7.071068, 5, 10.606602]),
        ):
            with self.subTest(shape=shape):
                self.model.write_text(shape)
                query = {"kind": "bounds", "min": low, "max": high, "tolerance": 0.001}
                self.analyze(0, "no_violation", query, "--geometry-engine", "native")
                report = self.analyze(0, "no_violation", query, "--geometry-engine", "hybrid")
                metrics = report["analysis"]["metrics"]
                self.assertEqual((1, 0), (metrics["analyticalDecisions"], metrics["geometryEvaluations"]))

    def test_hybrid_cylinder_empty_branch_and_nonempty_siblings(self):
        query = {"kind": "bounds", "min": [None]*3, "max": [0, None, None], "tolerance": 0.2}
        shape = """
            angle=0;
            shift=-abs(10*cos(angle)+20*sin(angle))/2;
            module wrap(){children();}
            translate([shift,0,0]) rotate([0,angle,0]) cylinder(d=10,h=20,center=true);
            translate([shift,0,0]) wrap();
        """
        self.model.write_text(shape)
        args = ("--geometry-engine", "hybrid")
        report = self.analyze(1, "confirmed", query, *args, "--inputs", '{"angle":[0,-45]}')
        self.assertEqual({"angle": -45}, report["analysis"]["inputs"])
        self.assertAlmostEqual(7.071068, report["replay"]["observation"]["max"][0], places=4)
        metrics = report["analysis"]["metrics"]
        self.assertEqual((2, 0), (metrics["analyticalDecisions"], metrics["geometryEvaluations"]))
        for sibling in ("translate([10,0,0]) cube(2);", "translate([10,0,0]) cylinder(h=2,r=1);"):
            self.model.write_text(shape + sibling)
            report = self.analyze(1, "confirmed", query, *args)
            self.assertEqual(1, report["analysis"]["metrics"]["geometryFallbacks"])

    def test_hybrid_sphere_replay_and_prism_fallback(self):
        self.model.write_text("r=2; sphere(r=r,$fn=8);")
        query = {"kind": "bounds", "min": [-1.847759]*3, "max": [1.847759]*3, "tolerance": 0.001}
        report = self.analyze(1, "confirmed", query, "--geometry-engine", "hybrid", "--inputs", '{"r":[2,3]}')
        self.assertEqual({"r": 3}, report["analysis"]["inputs"])
        self.assertEqual(0, report["analysis"]["metrics"]["geometryEvaluations"])
        self.assertFalse(report["replay"]["observation"]["passed"])
        self.model.write_text("linear_extrude(height=2,scale=2) square(2);")
        query.update(min=[0, 0, 0], max=[4, 4, 2])
        result = self.analyze(0, "no_violation", query, "--geometry-engine", "hybrid")
        self.assertEqual(1, result["analysis"]["metrics"]["geometryFallbacks"])

    def test_extrusion_positional_height_binding(self):
        query = {"kind": "bounds", "min": [0, 0, 0], "max": [4, 4, 2], "tolerance": 0.001}
        for source, height in (("linear_extrude($fn=8,2) square(4);", 100),
                               ("h=2; linear_extrude(h){h=3; square(4);}", 3)):
            self.model.write_text(source)
            for engine in ("native", "hybrid"):
                self.analyze(0, "no_violation", dict(query, max=[4, 4, height]), "--geometry-engine", engine)
            self.analyze(1, "confirmed", query, "--geometry-engine", "hybrid")
        self.model.write_text("linear_extrude(h){h=3; square(4);}")
        result = self.analyze(3, "unconfirmed", dict(query, max=[4, 4, 100]), "--geometry-engine", "hybrid")
        self.assertIn("Ignoring unknown variable 'h'", result["replay"]["reason"])
        self.model.write_text("linear_extrude(2){h=3; square(4);}")
        self.analyze(0, "no_violation", query, "--geometry-engine", "hybrid")
        self.model.write_text("h=2; linear_extrude(height=h){h=3; square(4);}")
        self.analyze(0, "no_violation", query, "--geometry-engine", "hybrid")

    def test_extrusion_height_with_unrelated_child_bindings(self):
        query = {"kind": "bounds", "min": [0, 0, 0], "max": [4, 4, 2], "tolerance": 0.001}
        self.model.write_text("""
module mesh(thickness) {
    linear_extrude(thickness) { R=3; t=1; square(R+t); }
}
mesh(2);
""")
        for engine in ("hybrid", "symbolic", "native"):
            self.analyze(0, "no_violation", query, "--geometry-engine", engine)
        for expr in ("h+1", "$h"):
            self.model.write_text("h=1; $h=2; linear_extrude(" + expr + "){t=4; square(t);}")
            self.analyze(0, "no_violation", query, "--geometry-engine", "hybrid")

    def test_hybrid_native_coordinate_range(self):
        self.model.write_text("cube(1);")
        query = {"kind": "disjoint_box", "min": [5000,0,0], "max": [5001,1,1]}
        result = self.analyze(0, "no_violation", query, "--geometry-engine", "hybrid")
        metrics = result["analysis"]["metrics"]
        self.assertEqual((0, 1, 1), (metrics["analyticalDecisions"], metrics["geometryFallbacks"],
                                     metrics["geometryEvaluations"]))

    def test_hybrid_rejects_inapplicable_queries(self):
        self.model.write_text("cube(2);")
        for query in ({"kind": "volume", "min": 0, "max": 8},
                      {"kind": "bounds", "min": [0,0], "max": [2,2]}):
            self.analyze(2, "error", query, "--geometry-engine", "hybrid")

    def test_preview_complexity_source_flags(self):
        query = {"kind": "csg_complexity", "maxLiterals": 1}
        for source in ("$preview=false; cube(); if($preview) sphere();",
                       "sphere(); !%cube();", "sphere(); %cube();"):
            self.model.write_text(source)
            for engine in ("symbolic", "native"):
                with self.subTest(source=source, engine=engine):
                    args = ("--geometry-engine", engine)
                    self.analyze(0, "no_violation", query, *args)
                    self.analyze(1, "confirmed", dict(query, maxLiterals=0), *args)

    def test_preview_complexity_search(self):
        self.model.write_text("""
module shape(n) {
    if ($preview) intersection_for (i=[1:n]) union() { cube(); sphere(); }
}
shape(n);
""")
        query = {"kind": "csg_complexity", "maxLiterals": 8}
        for engine in ("symbolic", "native"):
            for target in ((), ("--module", "shape")):
                args = (*target, "--geometry-engine", engine, "--inputs")
                self.analyze(0, "no_violation", query, *args, '{"n":[1,2]}')
                report = self.analyze(1, "confirmed", query, *args, '{"n":[1,2,3]}')
                self.assertEqual({"n": 3}, report.get("analysis", report)["inputs"])
                observation = report.get("replay", report)["observation"]
                self.assertEqual((8, 24), (observation["products"], observation["literals"]))

    def test_preview_complexity(self):
        args = [self.cli, "analyze", self.model, "--csg-complexity"]

        def observe(code, **expected):
            self.model.write_text(code)
            run = subprocess.run(args, text=True, capture_output=True, timeout=90, check=True)
            report = json.loads(run.stdout)
            self.assertEqual("observed", report["status"], report)
            self.assertEqual(expected, report["analysis"]["csgComplexity"])
            self.assertEqual(0, report["analysis"]["metrics"]["geometryEvaluations"])

        observe("if ($preview) difference(){ cube(); difference(){ sphere(); cube(); } }",
                products=2, literals=4)
        observe("cube(); !intersection(){ translate([1,0]) { cube(); cube(); }"
                " render(){sphere(); sphere();} %cube(); }", products=2, literals=4)
        observe("%cube();", products=0, literals=0)
        observe("intersection_for(i=[1:70]) union(){cube(); sphere();}",
                products=2**70, literals=70*2**70)
        observe("for(i=[1:1024]) intersection(){cube(); sphere();}", products=1024, literals=2048)
        self.model.write_text("intersection_for(i=[1:1024]) union(){cube(); sphere();}")
        large = subprocess.run(args, text=True, capture_output=True, timeout=90)
        self.assertEqual("budget_exhausted", json.loads(large.stdout)["status"])
        self.assertIn("1024 bits", large.stdout)
        multi = subprocess.run([*args, "--inputs", '{"n":[1,2]}'], text=True, capture_output=True, timeout=90)
        self.assertNotEqual(0, multi.returncode)
        self.assertIn("one finite input configuration", multi.stdout + multi.stderr)

    def test_polyhedron_faces_before_difference(self):
        self.model.write_text("""
module mesh(k=2) {
    difference() {
        cube(5);
        translate([10,0,0]) polyhedron(faces=[[0,2,1]], points=[[0,0,0],[k,0,0],[0,k,0]]);
    }
}
mesh();
mesh();
""")
        args = [self.cli, "analyze", self.model, "--polyhedron-faces"]
        run = subprocess.run([*args, "--module", "mesh", "--inputs", '{"k":[3]}'],
                             text=True, capture_output=True, check=True, timeout=90)
        report = json.loads(run.stdout)
        self.assertEqual("observed", report["status"])
        self.assertEqual({"points": [[0,0,0],[3,0,0],[0,3,0]], "faces": [[0,2,1]]},
                         report["analysis"]["polyhedron"])
        self.assertEqual(0, report["analysis"]["metrics"]["geometryEvaluations"])
        ambiguous = subprocess.run(args, text=True, capture_output=True, timeout=90)
        self.assertEqual(3, ambiguous.returncode)
        self.assertIn("multiple", json.loads(ambiguous.stdout)["analysis"]["reason"])

    def test_original_module_and_material(self):
        self.model.write_text("use <sleeve.scad>\n")
        (self.work / "sleeve.scad").write_text("""
module sleeve(depth) {
    difference() {
        cylinder(h=10,r=10,$fn=32);
        translate([0,0,-1]) cylinder(h=depth,r=4,$fn=32);
    }
}
""")
        query = {"kind": "all", "checks": [
            {"kind": "disjoint_box", "min": [-1,-1,0], "max": [1,1,10]},
            {"kind": "contains_box", "min": [6,-0.5,1], "max": [7,0.5,9]}]}
        for engine in ("symbolic", "native"):
            with self.subTest(engine=engine):
                args = ("--module", "sleeve", "--geometry-engine", engine, "--inputs")
                report = self.analyze(1, "confirmed", query, *args, '{"depth":[13,7]}')
                self.assertEqual({"depth": 7}, report.get("analysis", report)["inputs"])
                self.analyze(0, "no_violation", query, *args, '{"depth":[13]}')

    def test_continuous_faceted_bounds_use_attained_vertices(self):
        args = ("--inputs", '{"r":{"real":[2,2.02]}}', "--trig-mode", "interval", "--interval-max-boxes", "1")
        # At r = 2.01 the octagonal sphere has no equatorial ring and the
        # pentagonal cylinder has no vertex on the negative X axis.
        for model, lo, hi in (
            ("sphere(r=r,$fn=8);", [-1.856998]*3, [1.856998]*3),
            ("cylinder(h=4,r=r,$fn=5);", [-1.626124, -1.911624, 0], [2.01, 1.911624, 4]),
        ):
            with self.subTest(model=model):
                self.model.write_text("r=2; " + model)
                query = {"kind": "bounds", "min": lo, "max": hi, "tolerance": 0.011}
                proof = self.analyze(0, "no_violation", query, *args)
                metrics = proof["analysis"]["metrics"]
                self.assertEqual((1, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"],
                                             metrics["geometryEvaluations"]))
                # The ideal smooth solid would satisfy this negative X bound.
                failure = self.analyze(1, "confirmed", dict(query, min=[-2.01, None, None]), *args)
                self.assertTrue(2 <= failure["analysis"]["inputs"]["r"] <= 2.02)
                self.assertGreater(failure["replay"]["observation"]["min"][0], -1.9)
                self.assertEqual(0, failure["analysis"]["metrics"]["geometryEvaluations"])

    def test_pairwise_axis_separation_and_touching_bounds_fallback(self):
        # The rows separate on Y and the cubes within each row on X. At x=1
        # the lower cubes share a face, while the overall bounds stay fixed.
        self.model.write_text("""
x=2;
union() {
    cube(1);
    translate([x,0,0]) cube(1);
    translate([0,3,0]) cube(1);
    translate([4,3,0]) cube(1);
}
""")
        query = {"kind": "bounds", "min": [0, 0, 0], "max": [5, 4, 1], "tolerance": 0.001}
        proof = self.analyze(0, "no_violation", query, "--inputs", '{"x":{"real":[2,3]}}',
                             "--trig-mode", "interval", "--interval-max-boxes", "1")
        metrics = proof["analysis"]["metrics"]
        self.assertEqual((1, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"],
                                     metrics["geometryEvaluations"]))
        self.analyze(0, "no_violation", query, "--geometry-engine", "native", "--inputs", '{"x":[2,3,1]}')
        for inputs, expected in (('{"x":[2,3]}', (2, 0, 0)), ('{"x":[1]}', (0, 1, 1))):
            with self.subTest(inputs=inputs):
                report = self.analyze(0, "no_violation", query, "--geometry-engine", "hybrid", "--inputs", inputs)
                metrics = report["analysis"]["metrics"]
                self.assertEqual(expected, (metrics["analyticalDecisions"], metrics["geometryFallbacks"],
                                            metrics["geometryEvaluations"]))

    def test_rotated_pentagon_attained_bounds_match_native(self):
        self.model.write_text("r=2; translate([3,-2,7]) rotate([0,90,90]) cylinder(h=4,r=r,$fn=5);")
        # World coordinates are (3-y, z-2, 7-x). The negative X support of
        # the pentagon becomes the positive Z support after rotation.
        query = {"kind": "bounds", "min": [1.088376, -2, 4.99], "max": [4.911624, 2, 8.626124],
                 "tolerance": 0.011}
        args = ("--inputs", '{"r":{"real":[2,2.02]}}', "--trig-mode", "interval", "--interval-max-boxes", "1")
        proof = self.analyze(0, "no_violation", query, *args)
        metrics = proof["analysis"]["metrics"]
        self.assertEqual((1, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"],
                                     metrics["geometryEvaluations"]))
        finite = ("--inputs", '{"r":[2,2.02]}', "--geometry-engine")
        self.analyze(0, "no_violation", query, *finite, "native")
        result = self.analyze(0, "no_violation", query, *finite, "hybrid")
        metrics = result["analysis"]["metrics"]
        self.assertEqual((2, 0, 0), (metrics["analyticalDecisions"], metrics["geometryFallbacks"],
                                     metrics["geometryEvaluations"]))
        bad = dict(query, max=[None, None, 9.01])
        failure = self.analyze(1, "confirmed", bad, *args)
        self.assertLess(failure["replay"]["observation"]["max"][2], 8.65)
        self.assertEqual(0, failure["analysis"]["metrics"]["geometryEvaluations"])

    def test_rectangular_extrusion_variable_section_and_height(self):
        self.model.write_text("w=4; h=6; linear_extrude(height=h,center=true) square([w,4],center=true);")
        query = {"kind": "all", "checks": [
            {"kind": "contains_box", "min": [-1, -1, -2], "max": [1, 1, 2]},
            {"kind": "disjoint_box", "min": [4, -1, -1], "max": [5, 1, 1]},
            {"kind": "disjoint_box", "min": [-1, -1, 5], "max": [1, 1, 6]},
            {"kind": "bounds", "min": [None, -2, None], "max": [None, 2, None], "tolerance": 0.001}]}
        args = ("--inputs", '{"w":{"real":[4,6]},"h":{"real":[6,8]}}',
                "--trig-mode", "interval", "--interval-max-boxes", "1")
        proof = self.analyze(0, "no_violation", query, *args)
        metrics = proof["analysis"]["metrics"]
        self.assertEqual((1, 0, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"],
                                        metrics["geometryEvaluations"], metrics["geometrySectionEvaluations"]))
        bad = {"kind": "bounds", "min": [None, None, None], "max": [1, None, None], "tolerance": 0.001}
        failure = self.analyze(1, "confirmed", bad, *args)
        self.assertAlmostEqual(failure["analysis"]["inputs"]["w"] / 2,
                               failure["replay"]["observation"]["max"][0], delta=0.001)
        self.assertEqual(0, failure["analysis"]["metrics"]["geometryEvaluations"])
        finite = ("--geometry-engine", "hybrid", "--inputs", '{"w":[4,6],"h":[6,8]}')
        report = self.analyze(0, "no_violation", query, *finite)
        metrics = report["analysis"]["metrics"]
        self.assertEqual((4, 0, 0), (metrics["analyticalDecisions"], metrics["geometryFallbacks"],
                                     metrics["geometryEvaluations"]))
        failure = self.analyze(1, "confirmed", dict(query["checks"][0], kind="disjoint_box"), *finite)
        self.assertFalse(failure["replay"]["observation"]["passed"])
        self.assertEqual(0, failure["analysis"]["metrics"]["geometryEvaluations"])

    def test_simple_dxf_extrusion_analytic_and_native(self):
        vertices = [(0, 0), (6, 0), (6, 2), (2, 2), (2, 6), (0, 6)]
        segments = "".join(f"0\nLINE\n8\n0\n10\n{x}\n11\n{a}\n20\n{y}\n21\n{b}\n"
                           for (x, y), (a, b) in zip(vertices, vertices[1:]+vertices[:1]))
        (self.work / "angle.dxf").write_text("0\nSECTION\n2\nENTITIES\n" + segments + "0\nENDSEC\n0\nEOF\n")
        self.model.write_text('h=6; linear_extrude(height=h) import("angle.dxf");')
        query = {"kind": "all", "checks": [
            {"kind": "contains_box", "min": [0.5, 3, 1], "max": [1, 4, 2]},
            {"kind": "disjoint_box", "min": [3, 3, 1], "max": [4, 4, 2]}]}
        self.analyze(0, "no_violation", query, "--geometry-engine", "native")
        proof = self.analyze(0, "no_violation", query, "--trig-mode", "interval",
                             "--inputs", '{"h":{"real":[4,12]}}', "--interval-max-boxes", "1")
        self.assertEqual(0, proof["analysis"]["metrics"]["geometryEvaluations"])
        hybrid = ("--geometry-engine", "hybrid")
        report = self.analyze(0, "no_violation", query, *hybrid)
        self.assertEqual(1, report["analysis"]["metrics"]["analyticalDecisions"])
        self.model.write_text('linear_extrude(height=6) import("angle.dxf", scale=1);')
        report = self.analyze(0, "no_violation", query, *hybrid)
        self.assertEqual(1, report["analysis"]["metrics"]["geometryFallbacks"])

    def test_crossed_rectangles_in_one_interval_and_near_coincident_edges(self):
        self.model.write_text("""
fit=0.2;
translate([0,0,-0.001]) linear_extrude(height=4.002) {
    square([1.1+fit*2,4+fit/4],center=true);
    square([4+fit,1.3+fit],center=true);
}
""")
        query = {"kind": "all", "checks": [
            {"kind": "contains_box", "min": [2.06,-0.01,1.05], "max": [2.07,0.01,1.17]},
            {"kind": "disjoint_box", "min": [-0.01,2.06,1.05], "max": [0.01,2.07,1.17]}]}
        result = self.analyze(0, "no_violation", query, "--inputs", '{"fit":{"real":[0.18,0.3]}}',
                              "--trig-mode", "interval", "--interval-max-boxes", "1")
        metrics = result["analysis"]["metrics"]
        self.assertEqual((1, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"], metrics["geometryEvaluations"]))
        self.analyze(0, "no_violation", query, "--inputs", '{"fit":[0.18,0.3]}', "--geometry-engine", "native")
        # At 2.89 each horizontal arm projects just 0.005 beyond the vertical bar.
        center = {"kind": "contains_box", "min": [-0.1,-0.1,1], "max": [0.1,0.1,2]}
        result = self.analyze(0, "no_violation", center, "--inputs", '{"fit":[2.89]}', "--geometry-engine", "hybrid")
        self.assertEqual(1, result["analysis"]["metrics"]["geometryFallbacks"])

    def test_intersects_box_partial_overlap_contact_and_empty(self):
        self.model.write_text("x=0; translate([x,0,0]) cube(2);")
        probe = dict(kind="intersects_box", min=[1, .25, .25], max=[3, 1.75, 1.75])
        for engine in ("native", "symbolic", "hybrid"):
            opts = ("--geometry-engine", engine, "--inputs")
            self.analyze(0, "no_violation", probe, *opts, '{"x":[0]}')
            report = self.analyze(1, "confirmed", probe, *opts, '{"x":[0,-1]}')
            self.assertEqual({"x": -1}, report.get("analysis", report)["inputs"])
            if engine != "native":
                self.assertIs(report["replay"]["observation"]["intersection_has_interior"], False)
        self.model.write_text("difference(){cube();cube();}")
        self.analyze(1, "confirmed", probe)
        self.analyze(2, "error", dict(probe, min=probe["max"]))

    def test_layers_between_strips_avoid_native_fallback(self):
        probe = dict(kind="intersects_box", min=[-1]*3, max=[1]*3)
        bodies = [
            "cube([4,4,0.1],center=true);",
            """difference() {
                cube(4,center=true);
                translate([0,0, 1.55]) cube([6,6,3],center=true);
                translate([0,0,-1.55]) cube([6,6,3],center=true);
            }""",
            """intersection() {
                translate([ 1.45,0,0]) cube([3,4,4],center=true);
                translate([-1.45,0,0]) cube([3,4,4],center=true);
            }""",
        ]
        for source in bodies:
            with self.subTest(source=source):
                self.model.write_text("x=0; translate([x,0,x]) " + source)
                opts = ("--inputs", '{"x":[0,0.15]}', "--geometry-engine")
                report = self.analyze(0, "no_violation", probe, *opts, "hybrid")
                m = report["analysis"]["metrics"]
                self.assertEqual((2, 0, 0), (m["analyticalDecisions"], m["geometryFallbacks"], m["geometryEvaluations"]))
                self.analyze(0, "no_violation", probe, *opts, "native")

        # The two cutters overlap, so no part of the stock survives.
        self.model.write_text(bodies[1].replace("1.55", "1.48"))
        report = self.analyze(1, "confirmed", probe, "--geometry-engine", "hybrid")
        self.assertEqual(1, report["analysis"]["metrics"]["geometryFallbacks"])
        self.assertIs(report["replay"]["observation"]["intersection_has_interior"], False)

    def test_moving_web_between_six_empty_face_strips(self):
        self.model.write_text("""x=0.15; t=0.1;
        difference() {
            translate([x,-x,0]) cube(0.6,center=true);
            translate([0,0,x+(3+t)/2]) cube([6,6,3],center=true);
            translate([0,0,x-(3+t)/2]) cube([6,6,3],center=true);
        }""")
        probe = dict(kind="intersects_box", min=[-1]*3, max=[1]*3)
        opts = ("--inputs", '{"x":[0.14,0.15,0.16],"t":[0.1]}', "--geometry-engine")
        report = self.analyze(0, "no_violation", probe, *opts, "hybrid")
        m = report["analysis"]["metrics"]
        self.assertEqual((3, 0, 0), (m["analyticalDecisions"], m["geometryFallbacks"], m["geometryEvaluations"]))
        strips = []
        for axis in range(3):
            for lo, hi in ((-.875, -.5), (.5, .875)):
                strip = dict(kind="disjoint_box", min=[-1]*3, max=[1]*3)
                strip["min"][axis], strip["max"][axis] = lo, hi
                strips.append(strip)
        native = self.analyze(0, "no_violation", dict(kind="all", checks=[probe, *strips]), *opts, "native")
        self.assertEqual(3, native["metrics"]["configurationsChecked"])
        for t in (0, -0.04):
            with self.subTest(thickness=t):
                inputs = json.dumps(dict(x=[.15], t=[t]))
                report = self.analyze(1, "confirmed", probe, "--inputs", inputs, "--geometry-engine", "hybrid")
                self.assertEqual(1, report["analysis"]["metrics"]["geometryFallbacks"])
                self.assertIs(report["replay"]["observation"]["intersection_has_interior"], False)

    def test_interval_intersection_uses_interior_not_exterior_strip(self):
        self.model.write_text("x=0; translate([x,0,0]) cube(2);")
        probe = dict(kind="intersects_box", min=[-1, .25, .25], max=[1, 1.75, 1.75])
        opts = ("--trig-mode", "interval", "--interval-max-boxes", "1", "--inputs")
        report = self.analyze(0, "no_violation", probe, *opts, '{"x":{"real":[0,0.1]}}')
        m = report["analysis"]["metrics"]
        self.assertEqual((1, 0, 0), (m["boxesChecked"], m["pointsChecked"], m["geometryEvaluations"]))
        self.analyze(1, "confirmed", probe, *opts, '{"x":{"real":[3,4]}}')

    def test_joint_cube_coverage_and_gap(self):
        query = {"kind": "contains_box", "min": [0.5, 0.5, 0.5], "max": [2.5, 1.5, 1.5]}
        source = "h=3; cube([2,2,h]); translate([%s,0,0]) cube([2,2,h]);"
        self.model.write_text(source % "1")
        args = ("--inputs", '{"h":{"real":[3,4]}}', "--trig-mode", "interval", "--interval-max-boxes", "1")
        proof = self.analyze(0, "no_violation", query, *args)
        metrics = proof["analysis"]["metrics"]
        self.assertEqual((1, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"], metrics["geometryEvaluations"]))
        finite = ("--inputs", '{"h":[3,4]}', "--geometry-engine")
        hybrid = self.analyze(0, "no_violation", query, *finite, "hybrid")
        counts = hybrid["analysis"]["metrics"]
        self.assertEqual((2, 0, 0), (counts["analyticalDecisions"], counts["geometryFallbacks"],
                                     counts["geometryEvaluations"]))
        self.analyze(0, "no_violation", query, *finite, "native")
        self.model.write_text(source % "2.1")
        failure = self.analyze(1, "confirmed", query, *args)
        self.assertFalse(failure["replay"]["observation"]["passed"])

    def test_continuous_rectangular_frame_and_replay(self):
        self.model.write_text("""
t=1;
linear_extrude(height=5) difference() {
    square([12,10],center=true);
    square([12-2*t,10-2*t],center=true);
}
""")
        query = {"kind": "all", "checks": [
            {"kind": "disjoint_box", "min": [-1,-1,1], "max": [1,1,2]},
            {"kind": "contains_box", "min": [5.2,-1,1], "max": [5.8,1,2]},
            {"kind": "bounds", "min": [-6,-5,0], "max": [6,5,5], "tolerance": 0.001}]}
        args = ("--inputs", '{"t":{"real":[1,2]}}', "--trig-mode", "interval", "--interval-max-boxes", "1")
        result = self.analyze(0, "no_violation", query, *args)
        stats = result["analysis"]["metrics"]
        self.assertEqual((1, 0, 0), (stats["boxesChecked"], stats["pointsChecked"], stats["geometryEvaluations"]))
        bad = dict(query["checks"][0], kind="contains_box")
        result = self.analyze(1, "confirmed", bad, "--inputs", '{"t":[1,2]}', "--geometry-engine", "hybrid")
        self.assertFalse(result["replay"]["observation"]["passed"])
        self.assertEqual(0, result["analysis"]["metrics"]["geometryEvaluations"])
        self.analyze(0, "no_violation", query, "--inputs", '{"t":[1,2]}', "--geometry-engine", "native")

    def test_faceted_sphere_box_proof_and_native_counterexample(self):
        self.model.write_text("r=10; sphere(r=r,$fn=8);")
        side = {"kind": "disjoint_box", "min": [8.7,3.55,-0.1], "max": [8.8,3.65,0.1]}
        args = ("--inputs", '{"r":{"real":[10,10.1]}}', "--trig-mode", "interval", "--interval-max-boxes", "1")
        proof = self.analyze(0, "no_violation", side, *args)
        stats = proof["analysis"]["metrics"]
        self.assertEqual((1, 0, 0), (stats["boxesChecked"], stats["pointsChecked"], stats["geometryEvaluations"]))
        self.analyze(0, "no_violation", side, "--geometry-engine", "native")
        report = self.analyze(1, "confirmed", dict(side, kind="contains_box"), "--geometry-engine", "hybrid")
        self.assertFalse(report["replay"]["observation"]["passed"])
        self.assertEqual(0, report["analysis"]["metrics"]["geometryEvaluations"])

    def test_continuous_mixed_probe_point_is_replayed_once(self):
        self.model.write_text("w=5; cube([w,4,4]);")
        args = ("--inputs", '{"w":{"real":[4.9,5.1]}}', "--trig-mode", "interval", "--interval-max-boxes", "1")
        for kind in ("contains_box", "disjoint_box"):
            query = {"kind": "all", "checks": [
                {"kind": "bounds", "min": [0,0,0], "max": [None,4,4], "tolerance": 0.001},
                {"kind": kind, "min": [4,1,1], "max": [6,2,2]}]}
            failure = self.analyze(1, "confirmed", query, *args)
            stats = failure["analysis"]["metrics"]
            self.assertEqual((1, 1, 0), (stats["pointsChecked"], stats["geometryPointDecisions"],
                                         stats["geometryEvaluations"]))
            self.assertTrue(failure["replay"]["observation"]["checks"][0]["passed"])
            self.assertFalse(failure["replay"]["observation"]["checks"][1]["passed"])

    def test_continuous_bore_and_wall(self):
        self.model.write_text("""
module sleeve(hole, depth) {
    difference() {
        cylinder(h=10, d=hole+16, $fn=32);
        translate([0,0,-1]) cylinder(h=depth, d=hole, $fn=32);
    }
}
""")
        query = {"kind": "all", "checks": [
            {"kind": "disjoint_box", "min": [-1, -1, 0], "max": [1, 1, 10]},
            {"kind": "contains_box", "min": [6, -0.5, 1], "max": [7, 0.5, 9]}]}
        args = ("--module", "sleeve", "--trig-mode", "interval", "--interval-max-boxes", "1", "--inputs")
        proof = self.analyze(0, "no_violation", query, *args, '{"hole":{"real":[4,8]},"depth":[13]}')
        metrics = proof["analysis"]["metrics"]
        self.assertEqual(1, metrics["boxesChecked"])
        self.assertEqual(0, metrics["pointsChecked"])
        self.assertEqual(0, metrics["geometryEvaluations"])
        self.assertGreater(metrics["geometryBoxChecks"], 0)
        failure = self.analyze(1, "confirmed", query, *args, '{"hole":{"real":[4,8]},"depth":[7]}')
        self.assertEqual("geometry", failure["replay"]["reason"])
        self.assertFalse(failure["replay"]["observation"]["passed"])
        self.assertEqual(1, failure["analysis"]["metrics"]["geometryPointDecisions"])
        self.assertEqual(0, failure["analysis"]["metrics"]["geometryEvaluations"])
        witness = failure["analysis"]["inputs"]
        self.assertEqual(7, witness["depth"])
        self.assertTrue(4 <= witness["hole"] <= 8)

    def test_continuous_xyz_bounds_prove_and_replay_a_horizontal_violation(self):
        self.model.write_text("width=2; translate([1,0,0]) cube([2,width,6]);")
        args = ("--inputs", '{"width":{"real":[2,4]}}', "--trig-mode", "interval", "--interval-max-boxes", "1")
        query = {"kind": "bounds", "min": [1, 0, 0], "max": [3, None, 6], "tolerance": 0.001}
        proof = self.analyze(0, "no_violation", query, *args)
        metrics = proof["analysis"]["metrics"]
        self.assertEqual((1, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"], metrics["geometryEvaluations"]))
        query["max"] = [3, 1, 6]
        failure = self.analyze(1, "confirmed", query, *args)
        width = failure["analysis"]["inputs"]["width"]
        self.assertTrue(2 <= width <= 4)
        self.assertEqual(width, failure["replay"]["observation"]["max"][1])
        self.assertEqual(0, failure["analysis"]["metrics"]["geometryEvaluations"])

    def test_branch_narrows_the_size_used_by_geometry(self):
        self.model.write_text("s=1; if(s<10) cube([s,2,2]); else translate([20,0,0]) cube([s,2,2]);")
        query = {"kind": "disjoint_box", "min": [12, 0.5, 0.5], "max": [13, 1.5, 1.5]}
        proof = self.analyze(0, "no_violation", query, "--inputs", '{"s":{"real":[1,20]}}',
                             "--trig-mode", "interval", "--interval-max-boxes", "1")
        metrics = proof["analysis"]["metrics"]
        self.assertEqual((1, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"], metrics["geometryEvaluations"]))

    def test_root_selects_the_reached_instantiation(self):
        self.model.write_text("""
module part() { translate([40,0,0]) !%translate([5,0,0]) children(); }
part() cube(2);
part() cube(4);
cube(100);
""")
        bounds = {"kind": "bounds", "min": [5, 0, 0], "max": [7, 2, 2]}
        for engine in ("symbolic", "native"):
            with self.subTest(engine=engine):
                self.analyze(0, "no_violation", bounds, "--geometry-engine", engine)
        failure = self.analyze(1, "confirmed", dict(bounds, min=[0, 0, 0]))
        self.assertEqual("geometry", failure["replay"]["reason"])

    def test_root_dynamic_child_selector(self):
        self.model.write_text("""
module part(selector) { !children(selector); }
selector=0;
part(selector) cube(2);
cube(4);
""")
        bounds = {"kind": "bounds", "min": [0, 0, 0], "max": [4, 4, 4]}
        for engine in ("symbolic", "native"):
            with self.subTest(engine=engine):
                args = ("--geometry-engine", engine, "--inputs")
                self.analyze(0, "no_violation", bounds, *args, '{"selector":[0]}')
                self.analyze(0, "no_violation", dict(bounds, max=[2, 2, 2]), *args, '{"selector":[[0]]}')

    def test_root_conflicting_marks_and_reachable_assertion(self):
        self.model.write_text("include <part.scad>\ninclude <part.scad>\n")
        (self.work / "part.scad").write_text("!cube(2);")
        query = {"kind": "nonempty", "dimension": 3}
        self.analyze(0, "no_violation", query)
        self.analyze(0, "no_violation", query, "--geometry-engine", "native")
        self.model.write_text("!cube(2); assert(false);")
        self.assertEqual("assertion", self.analyze(1, "confirmed", query)["replay"]["reason"])

    def test_root_continuous_proof_and_inactive_mark(self):
        self.model.write_text("s=1; !if(false) cube(1); *!cube(1); translate([100,0,0]) !cube(s);")
        query = {"kind": "contains_box", "min": [1, 1, 1], "max": [3, 3, 3]}
        proof = self.analyze(0, "no_violation", query, "--inputs", '{"s":{"real":[4,8]}}',
                             "--trig-mode", "interval", "--interval-max-boxes", "1")
        metrics = proof["analysis"]["metrics"]
        self.assertEqual((1, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"], metrics["geometryEvaluations"]))
        self.assertGreater(metrics["geometryBoxChecks"], 0)

    def test_repeated_geometry_and_limit(self):
        self.model.write_text("d=1; cube(d>0 ? 2 : 1);\n")
        args = ("--inputs", '{"d":[1,2,3]}', "--max-geometry-evaluations", "1")
        query = {"kind": "nonempty", "dimension": 3}
        report = self.analyze(0, "no_violation", query, *args)
        self.assertEqual(1, report["analysis"]["metrics"]["geometryEvaluations"])
        self.analyze(3, "budget_exhausted", query, "--inputs", '{"d":[-1,1]}', *args[-2:])
        self.analyze(3, "budget_exhausted", query, "--inputs", '{"d":[1,2]}',
                     "--geometry-engine", "native", "--max-steps", "1")

    def test_svg_import_center_uses_path_bounds(self):
        (self.work / "shift.svg").write_text(
            '<svg xmlns="http://www.w3.org/2000/svg" width="40mm" height="30mm" viewBox="0 0 40 30">'
            '<rect x="3" y="4" width="12" height="6"/></svg>')
        centered = {"kind": "bounds", "min": [-6,-3,0], "max": [6,3,1], "tolerance": 0.001}
        default = dict(centered, min=[3,20,0], max=[15,26,1])
        self.model.write_text('linear_extrude(height=1) import("shift.svg");')
        self.analyze(0, "no_violation", default, "--inputs", "{}")
        self.model.write_text('linear_extrude(height=1) import("shift.svg", center=true);')
        self.analyze(0, "no_violation", centered, "--inputs", "{}")
        self.model.write_text('c=true; linear_extrude(height=1) import(file="shift.svg", center=c);')
        for engine in ("symbolic", "native"):
            options = ("--geometry-engine", engine, "--inputs")
            self.analyze(0, "no_violation", centered, *options, '{"c":[true]}')
            report = self.analyze(1, "confirmed", centered, *options, '{"c":[true,false]}')
            self.assertEqual({"c": False}, report.get("analysis", report)["inputs"])
            observation = report.get("replay", report)["observation"]
            for side in ("min", "max"):
                self.assertEqual(default[side], observation[side])
        self.model.write_text('import("shift.svg",center=false,center=true);')
        report = self.analyze(3, "unsupported", centered, "--inputs", "{}")
        self.assertIn("Ambiguous import arguments", report["analysis"]["reason"])
        self.model.write_text('linear_extrude(1) import("shift.svg", id="unavailable");')
        self.analyze(0, "no_violation", default, "--inputs", "{}")
        for source in ('import("missing.stl", center=true);', 'import_dxf("missing.dxf", center=true);'):
            self.model.write_text(source)
            report = self.analyze(3, "unsupported", centered, "--inputs", "{}")
            self.assertIn("Cannot load import asset", report["analysis"]["reason"])

    def test_native_import_keeps_model_directory(self):
        (self.work / "footprint.svg").write_text(
            '<svg xmlns="http://www.w3.org/2000/svg" width="6mm" height="4mm" viewBox="0 0 6 4">'
            '<rect width="6" height="4"/></svg>')
        self.model.write_text('linear_extrude(2) import("footprint.svg");')
        query = {"kind": "volume", "min": 47.99, "max": 48.01}
        self.analyze(0, "no_violation", query)
        self.analyze(0, "no_violation", query, "--geometry-engine", "native")
        (self.work / "footprint.svg").unlink()
        self.analyze(3, "inconclusive", query, "--geometry-engine", "native")

    def test_render_mode_and_original_assertion(self):
        for source in ("assert($preview);\ncube(4);", "$preview=true;\nassert(!$preview);\ncube(4);"):
            with self.subTest(source=source):
                self.model.write_text(source)
                report = self.analyze(1, "confirmed", {"kind": "nonempty", "dimension": 3})
                self.assertEqual("assertion", report["replay"]["reason"])
