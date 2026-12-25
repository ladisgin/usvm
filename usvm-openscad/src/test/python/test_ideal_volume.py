"""Positive-volume certificates on the returned ideal CSG, without a native replay."""
import json
import math
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


NONEMPTY = {"kind": "nonempty", "dimension": 3}
CUT = "x=0; difference(){ cube(8); translate([x,0,0]) cube(10); }"


class IdealVolumeTests(unittest.TestCase):
    def analyze(self, source, expected, *, inputs=None, query=NONEMPTY, flags=()):
        with tempfile.TemporaryDirectory() as work:
            model = Path(work) / "part.scad"
            model.write_text(source)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", model,
                "--inputs", json.dumps(inputs or {}), "--geometry-engine", "ideal-csg",
                "--geometry", json.dumps(query), *flags,
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        self.assertEqual(expected, (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        if proc.returncode == 2:
            return
        self.assertEqual("ideal-csg", report["geometryEngine"])
        analysis = report["analysis"]
        self.assertEqual(report["status"], analysis["status"])
        self.assertEqual(0, analysis["metrics"]["geometryEvaluations"])
        if "continuousInputs" not in report:
            self.assertNotIn("idealCoverage", analysis)
            self.assertEqual(1, analysis["metrics"]["domainModels"])
            if proc.returncode != 3:
                self.assertEqual(1, analysis["metrics"]["completedModels"])
                self.assertEqual(query["kind"], analysis["idealCsg"]["kind"])
        return analysis

    def check_box(self, observation, upper, relation="satisfied"):
        self.assertEqual("ideal_csg_without_native_meshing", observation["semantics"])
        self.assertEqual(relation, observation["relation"])
        box = observation["witnessBox"]
        for lo, hi, limit in zip(box["min"], box["max"], upper, strict=True):
            self.assertTrue(math.isfinite(lo) and math.isfinite(hi))
            self.assertTrue(0 <= lo < hi <= limit, box)

    def test_offset_warns_once_per_analysis_and_only_for_selected_geometry(self):
        ignored = "offset(-3) sphere(10);"
        yes = (0, "ideal_satisfied")
        offset_warning = "WARNING: Ignoring 3D child object for 2D operation"
        mirror_warning = "WARNING: Unable to convert mirror(undef) parameter to a vec3 or vec2 of numbers"
        model = "t=2; cube(t);" + ignored + ignored
        result = self.analyze(model, yes)
        self.assertEqual([offset_warning], result["idealWarnings"])
        probe = dict(kind="contains_box", min=[.25, .25, .25], max=[.75, .75, .75])
        result = self.analyze(model + "mirror() cube(1);", yes, query=probe, inputs={"t": {"real": [2, 3]}},
                              flags=("--ideal-default-mirror", "--trig-mode", "interval", "--interval-max-boxes", "1"))
        self.assertEqual([mirror_warning, offset_warning], result["idealWarnings"])
        self.assertEqual(0, result["metrics"]["pointsChecked"])
        for source in (ignored + "!cube(2);", "%" + ignored + "cube(2);", "if(false)" + ignored + "cube(2);"):
            with self.subTest(source=source):
                self.assertNotIn("idealWarnings", self.analyze(source, yes))
        for absent in ("rotate_extrude(){}", "translate([1,0,0]) linear_extrude(1){}", "rotate_extrude() square(0);"):
            with self.subTest(absent=absent):
                source = "union(){offset(1)" + absent + "cube(2);}"
                self.assertNotIn("idealWarnings", self.analyze(source, (3, "inconclusive")))

    def test_ignored_offset_is_an_empty_operand_in_either_order(self):
        cube = "cube(2);"
        ignored = "offset(-3) sphere(10);"
        for op in ("union", "difference", "intersection"):
            for first, second in ((cube, ignored), (ignored, cube)):
                present = op == "union" or (op == "difference" and first == cube)
                with self.subTest(op=op, first=first):
                    expected = (0, "ideal_satisfied") if present else (1, "ideal_violated")
                    result = self.analyze(op + "(){" + first + second + "}", expected)
                    self.assertEqual(["WARNING: Ignoring 3D child object for 2D operation"], result["idealWarnings"])
                    if present:
                        self.check_box(result["idealCsg"], (2, 2, 2))
                    else:
                        self.assertEqual("empty_operands", result["idealCsg"]["emptyProof"])
        self.analyze("intersection(){ cube(2); if(false) sphere(10); }", (0, "ideal_satisfied"))
        # In 2021.01 multiple ignored children can establish a 2D result.
        for other in ("sphere(10);", "union(){}"):
            self.analyze("union(){offset(-3){cube(2);" + other + "} cube(2);}", (3, "inconclusive"))

    def test_only_direct_spatial_children_are_ignored_by_a_planar_offset(self):
        for parts in ("square(10); sphere(10);", "sphere(10); square(10);"):
            body = "linear_extrude(1) offset(-3) {" + parts + "}"
            result = self.analyze(body, (0, "ideal_satisfied"))
            self.assertEqual(["WARNING: Ignoring 3D child object for 2D operation"], result["idealWarnings"])
            self.check_box(result["idealCsg"], (7, 7, 1))
            self.assertTrue(all(x > 3 for x in result["idealCsg"]["witnessBox"]["min"][:2]))
            grouped = "linear_extrude(1) offset(-3) union() {" + parts + "}"
            self.analyze(grouped, (3, "inconclusive"))

    def test_scaled_inset_hull_and_expanded_handle_leave_a_common_layer(self):
        body = """w=1;
            intersection() {
                difference() {
                    linear_extrude(8,scale=[.5,1.5]) offset(delta=-1) hull() {
                        for(x=[-4,8],y=[1,9]) translate([x,y]) circle(.2);
                    }
                    linear_extrude(8,scale=[1.1,.8]) offset(delta=1) hull() {
                        translate([18,2]) square([4,6], center=true);
                        translate([20,8]) circle(1);
                    }
                }
                translate([0,5,4]) cube([w,1,1],center=true);
            }"""
        flags = ("--trig-mode", "interval", "--interval-max-boxes", "1")
        result = self.analyze(body, (0, "ideal_satisfied"), inputs={"w": {"real": [.8, 1.2]}}, flags=flags)
        self.assertEqual(0, result["metrics"]["pointsChecked"])
        leaf, = result["idealCoverage"]["leaves"]
        box = leaf["idealCsg"]["witnessBox"]
        for lo, hi, center, margin in zip(box["min"], box["max"], (0, 5, 4), (.4, .5, .5), strict=True):
            self.assertTrue(center - margin < lo < hi < center + margin, box)
        # With the handle in the middle, even the narrow cube is cut away.
        covered = body.replace("[18,2]", "[0,5]").replace("[20,8]", "[2,8]")
        blocked = self.analyze(covered, (3, "inconclusive"), inputs={"w": {"real": [.8, 1.2]}},
                               flags=(*flags, "--ideal-resolution", ".5"))
        self.assertEqual([], blocked["idealCoverage"]["leaves"])

    def test_default_input_and_opposite_query(self):
        for kind, expected, relation in [
            ("nonempty", (0, "ideal_satisfied"), "satisfied"),
            ("empty", (1, "ideal_violated"), "violated"),
        ]:
            with self.subTest(kind=kind):
                analysis = self.analyze("cube([2,3,4]);", expected, query=dict(NONEMPTY, kind=kind))
                self.check_box(analysis["idealCsg"], (2, 3, 4), relation)

    def test_singleton_override_and_call_reclamation(self):
        analysis = self.analyze(CUT, (0, "ideal_satisfied"), inputs={"x": [6]},
                                flags=("--trig-mode", "point", "--reclaim-call-nodes"))
        self.check_box(analysis["idealCsg"], (6, 8, 8))
        self.assertIn("peakDiagramNodes", analysis["metrics"])

    def test_selected_root_uses_local_coordinates(self):
        analysis = self.analyze("translate([20,0,0]) !cube(3);", (0, "ideal_satisfied"))
        self.check_box(analysis["idealCsg"], (3, 3, 3))

    def test_absent_extrusion_profile_preserves_independent_material(self):
        for profile in ("{}", "if(false) square(3);"):
            body = "linear_extrude(height=1) " + profile
            with self.subTest(profile=profile):
                analysis = self.analyze("cube(2); " + body, (0, "ideal_satisfied"))
                self.check_box(analysis["idealCsg"], (2, 2, 2))
                self.analyze("difference(){cube(2);" + body + "}", (3, "inconclusive"))

    def test_no_box_for_total_removal_contact_or_unselected_material(self):
        for body in (CUT, "cube(8); !difference(){cube(4); cube(4);}"):
            with self.subTest(body=body):
                obs = self.analyze(body, (1, "ideal_violated"))["idealCsg"]
                self.assertEqual("empty_operands", obs["emptyProof"])
                self.assertNotIn("witnessBox", obs)
        contact = "intersection(){cube(4); translate([4,0,0]) cube(4);}"
        analysis = self.analyze(contact, (3, "inconclusive"))
        self.assertNotIn("witnessBox", analysis.get("idealCsg", {}))

    def test_interrupted_execution_never_replays_or_certifies(self):
        analysis = self.analyze("cube(4); assert(false);", (3, "inconclusive"),
                                flags=("--assertion-coverage",))
        self.assertEqual("assertion", analysis["reason"])
        self.assertFalse(analysis["assertionCoverage"]["complete"])
        self.assertNotIn("idealCsg", analysis)
        exhausted = self.analyze("cube(4);", (3, "budget_exhausted"), flags=("--max-steps", "1"))
        self.assertNotIn("idealCsg", exhausted)

    def test_continuous_cut_certificate_covers_every_position(self):
        analysis = self.analyze(CUT, (0, "ideal_satisfied"), inputs={"x": {"real": [6, 7]}},
                                flags=("--trig-mode", "interval", "--interval-max-boxes", "1"))
        self.assertEqual(0, analysis["metrics"]["pointsChecked"])
        cover = analysis["idealCoverage"]
        self.assertTrue(cover["complete"])
        self.assertEqual([], cover["unresolved"])
        leaf, = cover["leaves"]
        self.assertEqual({"x": [6, 7]}, leaf["inputs"])
        self.check_box(leaf["idealCsg"], (6, 8, 8))

    def test_a_tapered_triangle_proves_volume_for_the_whole_height_range(self):
        source = """h=9;
            linear_extrude(height=h,scale=0)
                polygon([[-h,-h],[h,-h],[0,h]]);"""
        analysis = self.analyze(source, (0, "ideal_satisfied"), inputs={"h": {"real": [8, 10]}},
                                flags=("--trig-mode", "interval", "--interval-max-boxes", "1"))
        leaf, = analysis["idealCoverage"]["leaves"]
        self.assertEqual([8, 10], leaf["inputs"]["h"])
        box = leaf["idealCsg"]["witnessBox"]
        # At height z the triangle has vertices (+/- (h-z), -(h-z)), (0, h-z).
        for lo, hi in zip(box["min"], box["max"], strict=True):
            self.assertLess(lo, hi)
        x, y, z = (max(abs(lo), abs(hi)) for lo, hi in zip(box["min"], box["max"], strict=True))
        self.assertGreater(box["min"][2], 0)
        self.assertLess(2 * x + y + z, 8)

    def test_a_distant_pyramid_preserves_the_eight_face_seed_search(self):
        source = """difference() {
            cube(2);
            translate([-1,0,0]) cube(2);
            translate([1.00001,0,0]) cube(2);
            for(i=[1:5]) translate([10*i,0,0]) cube(2);
            translate([100,0,0]) linear_extrude(height=2,scale=0) polygon([[0,0],[2,0],[0,2]]);
        }"""
        analysis = self.analyze(source, (0, "ideal_satisfied"))
        self.check_box(analysis["idealCsg"], (1.00001, 2, 2))
        self.assertGreater(analysis["idealCsg"]["witnessBox"]["min"][0], 1)

    def test_sum_faces_guide_a_witness_below_the_cut_in_the_complete_tree(self):
        source = """r=15;
            difference() {
                minkowski() {
                    difference() {
                        cylinder(h=10,r1=r,r2=r-2,$fn=40);
                        translate([0,0,2]) cylinder(h=10,r1=r-2,r2=r-4,$fn=40);
                    }
                    translate([40,0,0]) sphere(1,$fn=10);
                }
                translate([20,-20,-10]) cube([40,40,10]);
            }"""
        for kind, expected in [("nonempty", (0, "ideal_satisfied")), ("empty", (1, "ideal_violated"))]:
            analysis = self.analyze(source, expected, inputs={"r": {"real": [13.5, 16.5]}},
                                    query=dict(NONEMPTY, kind=kind),
                                    flags=("--trig-mode", "interval", "--interval-max-boxes", "1"))
            leaf, = analysis["idealCoverage"]["leaves"]
            self.assertEqual([13.5, 16.5], leaf["inputs"]["r"])
            box = leaf["idealCsg"]["witnessBox"]
            self.assertGreater(box["min"][2], 0)
            self.assertLess(box["max"][2], 2)
            for lo, hi in zip(box["min"], box["max"], strict=True):
                self.assertLess(lo, hi)
            dx = max(abs(box[end][0] - 40) for end in ("min", "max"))
            dy = max(abs(box[end][1]) for end in ("min", "max"))
            self.assertLess(math.hypot(dx, dy), 11)

    def test_sum_candidates_require_the_whole_tree_and_valid_summands(self):
        # A contained cube cancels completely. The sphere alone remains.
        source = "minkowski(){difference(){cube(4); cube(8);} sphere(1);}"
        box = self.analyze(source, (0, "ideal_satisfied"))["idealCsg"]["witnessBox"]
        self.assertTrue(all(-1 < lo < hi < 1 for lo, hi in zip(box["min"], box["max"], strict=True)))
        # The outer cut removes everything in the first model. In the
        # second containment by a translated cutter is unproved.
        for body in (
            "difference(){minkowski(){cube(6); sphere(1);} translate([-2,-2,-2]) cube(10);}",
            "minkowski(){difference(){cube(4); translate([-1,-1,-1]) cube(8);} sphere(1);}",
        ):
            analysis = self.analyze(body, (3, "inconclusive"))
            self.assertNotIn("witnessBox", analysis.get("idealCsg", {}))

    def test_the_last_float_before_a_change_in_loop_count_is_covered(self):
        source = """w=110;
            n = floor((w-6)/15);
            for(i=[0:n-1]) translate([i,0,0]) cube(1);"""
        probe = dict(kind="disjoint_box", min=[6.25, .25, .25], max=[6.75, .75, .75])
        analysis = self.analyze(source, (1, "ideal_mixed"), inputs={"w": {"real": [99, 121]}}, query=probe,
                                flags=("--trig-mode", "interval", "--interval-max-boxes", "3"))
        leaves = analysis["idealCoverage"]["leaves"]
        self.assertEqual([([99, math.nextafter(111, -math.inf)], "satisfied"), ([111, 121], "violated")],
                         sorted((leaf["inputs"]["w"], leaf["idealCsg"]["relation"]) for leaf in leaves))
        self.assertEqual(0, analysis["metrics"]["pointsChecked"])

    def test_finite_cli_rejects_incompatible_requests(self):
        for options in ({"inputs": {"x": [0, 6]}}, {"flags": ("--ideal-resolution", "1")},
                        {"query": dict(NONEMPTY, dimension=1)}, {"query": {"kind": "genus", "value": 0}}):
            with self.subTest(options=options):
                self.analyze(CUT, (2, "error"), **options)

    def test_direct_ir_preserves_the_possible_triangular_cone(self):
        def node(op, args, *children):
            body = ["op", "flatten1", ["vec", *children]] if children else ["lit", []]
            return ["op", "geom_node", ["lit", op], ["lit", list(args)],
                    ["vec", *[["lit", x] for x in args.values()]], body]

        # A cone with three sides never reaches x < -1. The box there
        # intersects the cone if the child explicitly selects eight sides.
        probe = node("translate", {"v": [-1.25, 0, .1]}, node("cube", {"size": .1}))
        requests = []
        for settings in ({}, {"$fn": 3}, {"$fn": 8}):
            cone = node("cylinder", {"h": 4, "r1": 2, "r2": 0, **settings})
            root = node("intersection", {}, node("render", {"$fn": 3}, cone), probe)
            requests.append(json.dumps(dict(inputs={}, idealCsgContract=NONEMPTY, goal=root)))
        proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "machine-series"],
                              input="\n".join(requests) + "\n", capture_output=True, text=True, timeout=60, check=True)
        self.assertEqual(["inconclusive", "inconclusive", "ideal_satisfied"],
                         [json.loads(line)["status"] for line in proc.stdout.splitlines()])

    def test_direct_ir_checks_the_same_singleton_restrictions(self):
        program = {"inputs": {}, "idealCsgContract": NONEMPTY, "goal": ["lit", []]}
        invalid = [
            {"inputs": {"x": [0, 6]}}, {"idealResolution": 1}, {"hybridGeometry": True},
            {"idealCsgContract": dict(NONEMPTY, dimension=4)},
            {"idealCsgContract": {"kind": "genus", "value": 0}},
            {"goal": ["op", "geom_check", ["lit", "{}"], ["lit", []]]},
        ]
        requests = "".join(json.dumps(program | overrides) + "\n" for overrides in invalid)
        proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "machine-series"],
                              input=requests, capture_output=True, text=True, timeout=60, check=True)
        self.assertEqual(["error"] * len(invalid), [json.loads(line)["status"] for line in proc.stdout.splitlines()])
