"""Check complete and deliberately partial ideal CSG certificates through the CLI."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

BOX = {"kind": "contains_box", "min": [-.1, -.1, 1], "max": [.1, .1, 1.2]}
EMPTY = {"kind": "empty", "dimension": 3}
PRISM = "linear_extrude(height=1) polygon([[0,0],[2,0],[2,2],[0,2]]);"


class IdealSpatialTests(unittest.TestCase):
    def run_model(self, source, query, expected, *, domain=(-.01, .01), args=(), engine="ideal-csg"):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / 'model.scad'
            path.write_text("x=0;\n" + source)
            proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", str(path),
                                   "--inputs", json.dumps({"x": {"real": domain}}),
                                   "--geometry-engine", engine, "--geometry", json.dumps(query),
                                   "--trig-mode", "interval", "--interval-max-boxes", "32", *args],
                                  capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        self.assertEqual(expected, (proc.returncode, report["status"]), report)
        if proc.returncode == 2:
            return
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        metrics = analysis["metrics"]
        self.assertEqual((0, 0), (metrics["pointsChecked"], metrics["geometryEvaluations"]))
        cover = analysis["idealCoverage"]
        self.assertEqual(cover["complete"], not cover["unresolved"])
        self.assertEqual(cover["complete"], proc.returncode != 3)
        return cover

    def test_disappearing_cutter_only_proves_separation_from_its_envelope(self):
        plate = "difference(){cube(4,center=true); cylinder(h=x,r=2,$fn=16);}"
        cover = self.run_model(plate, BOX, (0, "ideal_satisfied"))
        self.assertEqual("satisfied", cover["leaves"][0]["idealCsg"]["relation"])
        self.run_model(plate, dict(BOX, kind="disjoint_box"), (1, "ideal_violated"))
        near = dict(BOX, min=[-.1, -.1, .001], max=[.1, .1, .002])
        self.run_model(plate, near, (3, "inconclusive"), domain=(.01, .01))
        self.run_model(plate.replace("r=2", "r=-2"), BOX, (3, "inconclusive"))
        self.run_model(plate + 'assert(false);', BOX, (3, "inconclusive"))

    def test_rounded_aperture_and_mixed_circle_arguments(self):
        plate = """difference() {
          cube([12,12,2],center=true);
          linear_extrude(4,center=true)
            offset(r=1,$fn=36) offset(delta=-1) square([8+x,8],center=true);
          translate([5,0,0]) linear_extrude(4,center=true)
            circle(d=1.5,$fn=36,false);
        }"""
        def probe(x):
            return dict(kind="disjoint_box", min=[x-.05,-.05,-.2], max=[x+.05,.05,.2])
        for x in (2.5, 5):
            self.run_model(plate, probe(x), (0, "ideal_satisfied"), domain=(0, .5))
        # Beyond even the conservative outer bound (4.25 + 1).
        self.run_model(plate, probe(-5.5), (1, "ideal_violated"), domain=(0, .5))

    def test_intersection_needs_only_one_interior_strip(self):
        body = "translate([x,0,0]) cube(2);"
        probe = dict(kind="intersects_box", min=[-1, .25, .25], max=[1, 1.75, 1.75])
        self.run_model(body, probe, (0, "ideal_satisfied"))
        self.run_model(body, probe, (1, "ideal_violated"), domain=(3, 4))
        layer = "cube([4,4,0.1],center=true);"
        self.run_model(layer, dict(probe, min=[-1]*3, max=[1]*3), (0, "ideal_satisfied"), domain=(0, 0))
        # The negative-X half of the probe is strictly outside the translated box.
        self.run_model(body, dict(probe, kind="contains_box"), (1, "ideal_violated"), domain=(0, 0))

    def test_cut_and_other_members_control_the_result_of_a_moving_prism(self):
        stock = "difference(){cube(4); translate([.5,.5,0]) cube(2);}"
        insert = "translate([x,0,0]) linear_extrude(2) polygon([[0,0],[2,0],[0,2]]);"
        probe = dict(kind="disjoint_box", min=[.9,.9,.5], max=[1.1,1.1,1.5])
        opts = ("--interval-max-boxes", "1", "--ideal-resolution", "2")
        body = stock + insert + "scale([1,0,1]) cube(4);"
        self.run_model(body, probe, (0, "ideal_satisfied"), domain=(-.4,-.3), args=opts)
        self.run_model(body, probe, (1, "ideal_violated"), domain=(-.19,-.18), args=opts)
        self.run_model(body, probe, (3, "inconclusive"), domain=(-.4,.4), args=opts)
        self.run_model(body + "cube(2);", probe, (1, "ideal_violated"), domain=(-.4,-.3), args=opts)
        on_plane = "translate([0,1,0]) scale([1,0,1]) cube(4);"
        self.run_model(on_plane, probe, (3, "inconclusive"), args=opts)

    def test_interior_web_is_common_to_the_entire_input_interval(self):
        probe = dict(kind="intersects_box", min=[-1]*3, max=[1]*3)
        web = """difference() {
            cube(4,center=true);
            translate([0,0,x+1.55]) cube([6,6,3],center=true);
            translate([0,0,x-1.55]) cube([6,6,3],center=true);
        }"""
        seam = """intersection() {
            translate([0,x+1.45,0]) cube([4,3,4],center=true);
            translate([0,x-1.45,0]) cube([4,3,4],center=true);
        }"""
        opts = ("--interval-max-boxes", "1", "--ideal-resolution", "1")
        for body in (web, seam):
            cover = self.run_model(body, probe, (0, "ideal_satisfied"), domain=(.14, .16), args=opts)
            self.assertEqual([{"x": [.14, .16]}], [leaf["inputs"] for leaf in cover["leaves"]])
        # Two tools of height 3 at fixed offsets <= 1.5 remove all stock,
        # including the case where their faces meet exactly. The moving
        # pair can leave a gap or overlap within the same input interval.
        for shift, expected in (("1.5", (1, "ideal_violated")), ("1.49", (1, "ideal_violated")),
                                ("1.5+x", (3, "inconclusive"))):
            body = web.replace("x+1.55", shift).replace("x-1.55", "-(" + shift + ")")
            self.run_model(body, probe, expected, args=opts)

    def test_moving_web_between_six_empty_face_strips(self):
        # X and Y stay in [-0.46,0.46], Z in [0.09,0.21]. Each face strip
        # starts at least 0.5 from the origin along one of its axes.
        body = """difference() {
            translate([x,-x,0]) cube(0.6,center=true);
            translate([0,0,x+(3+t)/2]) cube([6,6,3],center=true);
            translate([0,0,x-(3+t)/2]) cube([6,6,3],center=true);
        }"""
        probe = dict(kind="intersects_box", min=[-1]*3, max=[1]*3)
        opts = ("--interval-max-boxes", "1", "--ideal-resolution", "0.03")
        # At -0.04 the guaranteed portions of the tools still overlap
        # across the .02 travel. At zero there is no such common overlap.
        for t, expected in ((.1, (0, "ideal_satisfied")), (0, (3, "inconclusive")), (-.04, (1, "ideal_violated"))):
            with self.subTest(thickness=t):
                cover = self.run_model(f"t={t};" + body, probe, expected, domain=(.14, .16), args=opts)
                domain = [{"x": [.14, .16]}]
                self.assertEqual(domain if t else [], [leaf["inputs"] for leaf in cover["leaves"]])
                self.assertEqual([] if t else domain, cover["unresolved"])

    def test_genus_of_a_plate_with_two_separated_cuts(self):
        body = """linear_extrude(height=1) difference() {
            square([20,10]);
            translate([x,5]) square([2,2], center=true);
            translate([15,5]) circle(r=1, $fn=16);
        }"""
        query = dict(kind="genus", value=2)
        result = self.run_model(body, query, (0, "ideal_satisfied"), domain=(3, 7))
        self.assertEqual([2], [leaf["idealCsg"]["genus"] for leaf in result["leaves"]])
        self.run_model(body, dict(query, value=1), (1, "ideal_violated"), domain=(3, 7))
        self.run_model(body, query, (3, "inconclusive"), domain=(1, 1))
        self.run_model(body, query, (3, "inconclusive"), domain=(15, 15))

    def test_moving_prisms_both_windings_and_reversed_query(self):
        source = "intersection(){" + PRISM + """
            translate([x,.25,0]) rotate(x) linear_extrude(height=2) polygon([[0,0],[0,.5],[.5,0]]);
        }"""
        self.run_model(source, EMPTY, (0, "ideal_satisfied"), domain=(3, 4))
        cover = self.run_model(source, EMPTY, (1, "ideal_violated"), domain=(.2, .3))
        self.assertEqual([0, 0], cover["leaves"][0]["idealCsg"]["firstPenetration"])
        self.run_model(source, dict(EMPTY, kind="nonempty"), (0, "ideal_satisfied"), domain=(.2, .3))

    def test_unknown_contact_is_retained_without_stopping_on_the_first_side(self):
        source = "intersection(){" + PRISM + "translate([x,.5,0])" + PRISM + "}"
        cover = self.run_model(source, EMPTY, (3, "inconclusive"), domain=(1.5, 2.5),
                               args=("--ideal-resolution", "0.01"))
        self.assertTrue(any(a <= 2 <= b for a, b in (v["x"] for v in cover["unresolved"])))
        self.assertTrue(all(b-a <= .01 for a, b in (v["x"] for v in cover["unresolved"])))
        self.assertEqual({"violated", "satisfied"}, {v["idealCsg"]["relation"] for v in cover["leaves"]})
        self.run_model(source, EMPTY, (3, "budget_exhausted"), domain=(1.5, 2.5),
                       args=("--interval-max-boxes", "1", "--ideal-resolution", "0.01"))

    def test_unsupported_profiles_and_incompatible_contracts(self):
        bad = "linear_extrude(height=1) polygon([[0,0],[1,1],[1,0],[0,1]]);"
        self.run_model("intersection(){" + PRISM + bad + "}", EMPTY, (3, "inconclusive"))
        self.run_model(PRISM, dict(EMPTY, dimension=2), (3, "inconclusive"))
        self.run_model(PRISM, dict(EMPTY, dimension=4), (2, "error"))
        self.run_model(PRISM, EMPTY, (2, "error"), args=("--ideal-resolution", "nan"))
        self.run_model(PRISM, EMPTY, (2, "error"), engine="ideal-csg-z")
        self.run_model(PRISM, BOX, (2, "error"), engine="symbolic", args=("--ideal-resolution", "1"))

    def test_exact_resolution_does_not_spend_an_extra_box(self):
        body = "cylinder(h=.01,r=2,$fn=16);"
        near = dict(BOX, min=[-.1, -.1, .001], max=[.1, .1, .002])
        args = ("--ideal-resolution", "1", "--interval-max-boxes", "1")
        cover = self.run_model(body, near, (3, "inconclusive"), domain=(0, 1), args=args)
        self.assertEqual([{"x": [0, 1]}], cover["unresolved"])
        # The rounded width is also 1, but the exact difference exceeds 1.
        self.run_model(body, near, (3, "budget_exhausted"), domain=(-2**-54, 1), args=args)
