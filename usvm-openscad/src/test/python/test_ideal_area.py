"""Planar area, cuts and partial coverage through the installed ideal CSG CLI."""
import json
from math import inf, nextafter
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


YES, NO, UNKNOWN, ERROR = (0, "ideal_satisfied"), (1, "ideal_violated"), (3, "inconclusive"), (2, "error")
MIXED, EXHAUSTED = (1, "ideal_mixed"), (3, "budget_exhausted")
AREA = dict(kind="nonempty", dimension=2)
PROBE = dict(kind="contains_box", min=[1, -.5], max=[2, .5])
EDGE = "difference(){circle(r=6,$fn=16); translate([t,-5]) square([6,10]);}"


class AreaCli(unittest.TestCase):
    def check(self, body, query, expected, *, domain=None, engine="ideal-csg", budget=127):
        inputs = {} if domain is None else {"t": {"real": domain}}
        flags = []
        if domain is not None:
            flags += ["--trig-mode", "interval", "--interval-max-boxes", str(budget)]
            if engine == "ideal-csg":
                flags += ["--ideal-resolution", "0.01"]
        elif engine == "ideal-csg":
            flags.append("--reclaim-call-nodes")
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "plate.scad"
            path.write_text("t=5;\n" + body)
            proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path,
                                   "--geometry-engine", engine, "--inputs", json.dumps(inputs),
                                   "--geometry", json.dumps(query), *flags],
                                  capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        self.assertEqual(expected, (proc.returncode, report["status"]), report)
        if expected == ERROR:
            return
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        self.assertEqual(report["status"], analysis["status"])
        self.assertEqual(0, analysis["metrics"]["geometryEvaluations"])
        if domain is not None:
            self.assertEqual(0, analysis["metrics"]["pointsChecked"])
            self.assertEqual(0, analysis["metrics"]["geometryPointDecisions"])
            cover = analysis["idealCoverage"]
            self.assertEqual(expected in (YES, NO, MIXED), cover["complete"])
            self.assertEqual(cover["complete"], not cover["unresolved"])
            observations = [leaf["idealCsg"] for leaf in cover["leaves"]]
        else:
            observations = [analysis["idealCsg"]] if "idealCsg" in analysis else []
        if expected in (YES, NO, MIXED):
            self.assertTrue(observations)
        for obs in observations:
            self.assertEqual(len(query["min"]) if "min" in query else query["dimension"], obs.get("dimension", 3))
            self.assertEqual(query["kind"], obs["kind"])
            self.assertEqual("ideal_csg_without_native_meshing", obs["semantics"])
            if expected in (YES, NO):
                self.assertEqual("satisfied" if expected == YES else "violated", obs["relation"])
        return analysis

    def check_partition(self, body, query, spans, expected):
        domain = [spans[0][0], spans[-1][1]]
        budget = 1 + len(spans)
        result = self.check(body, query, MIXED, domain=domain, budget=budget)
        metrics = result["metrics"]
        self.assertEqual((budget, budget), (metrics["boxesChecked"], metrics["geometryBoxChecks"]))
        leaves = result["idealCoverage"]["leaves"]
        self.assertEqual(spans, [leaf["inputs"]["t"] for leaf in leaves])
        self.assertEqual([status[1] for status in expected],
                         ["ideal_" + leaf["idealCsg"]["relation"] for leaf in leaves])


class IdealAreaTest(AreaCli):
    def test_area_witness_after_axis_reversal_on_fixed_and_real_inputs(self):
        body = "scale([1,-1,1]) translate([1,2]) square([t,4]);"
        for domain in (None, [4, 6]):
            with self.subTest(domain=domain):
                boxes = []
                for kind, expected in (("nonempty", YES), ("empty", NO)):
                    result = self.check(body, dict(AREA, kind=kind), expected, domain=domain)
                    if domain is None:
                        obs = result["idealCsg"]
                    else:
                        leaf, = result["idealCoverage"]["leaves"]
                        self.assertEqual({"t": domain}, leaf["inputs"])
                        obs = leaf["idealCsg"]
                    box = obs["witnessBox"]
                    boxes.append(box)
                    xmin, ymin = box["min"]
                    xmax, ymax = box["max"]
                    self.assertTrue(1 < xmin < xmax < (6 if domain is None else 5), box)
                    self.assertTrue(-6 < ymin < ymax < -2, box)
                self.assertEqual(*boxes)

    def test_planar_cut_and_material_have_opposite_relations(self):
        plate = "scale([1,-1,1]) difference(){square([8,6]); translate([2,2]) square(2);}"
        for kind in ("contains_box", "intersects_box", "disjoint_box"):
            with self.subTest(kind=kind):
                clear = kind == "disjoint_box"
                self.check(plate, dict(kind=kind, min=[2.5, -3.5], max=[3.5, -2.5]), YES if clear else NO)
                self.check(plate, dict(kind=kind, min=[5, -3.5], max=[6, -2.5]), NO if clear else YES)

    def test_no_area_certificate_from_contact_removal_or_an_opaque_mask(self):
        for body in ("intersection(){square(2); translate([2,0]) square(2);}",
                     "difference(){square(2); square(3);}",
                     "difference(){square(2); projection(cut=true) cube(8,center=true);}"):
            with self.subTest(body=body):
                result = self.check(body, AREA, UNKNOWN)
                self.assertNotIn("witnessBox", result.get("idealCsg", {}))

    def test_touching_the_probe_is_not_a_positive_area_intersection(self):
        # At t=1 the cut covers the open probe. At t=2 it misses the open probe.
        for kind, at_one, at_two in (("contains_box", NO, YES), ("intersects_box", NO, YES),
                                     ("disjoint_box", YES, NO)):
            with self.subTest(kind=kind):
                self.check(EDGE, dict(PROBE, kind=kind), at_one, domain=[1, 1])
                self.check(EDGE, dict(PROBE, kind=kind), at_two, domain=[2, 2])

    def test_an_interior_strip_and_a_clear_strip_on_the_same_interval(self):
        for kind, expected in (("contains_box", NO), ("intersects_box", YES), ("disjoint_box", NO)):
            with self.subTest(kind=kind):
                result = self.check(EDGE, dict(PROBE, kind=kind), expected, domain=[1.3, 1.7])
                self.assertEqual(1, result["metrics"]["boxesChecked"])

    def test_moving_cut_distinguishes_both_contacts_and_their_neighbours(self):
        spans = [[0, nextafter(1., -inf)], [1, 1], [nextafter(1., inf), nextafter(2., -inf)],
                 [2, 2], [nextafter(2., inf), 3]]
        for kind, expected in (("contains_box", (NO, NO, NO, YES, YES)),
                               ("intersects_box", (NO, NO, YES, YES, YES)),
                               ("disjoint_box", (YES, YES, NO, NO, NO))):
            with self.subTest(kind=kind):
                self.check_partition(EDGE, dict(PROBE, kind=kind), spans, expected)

    def test_dimension_mismatch_and_invalid_boxes(self):
        self.check("cube(2);", AREA, UNKNOWN)
        self.check("cube(2);", PROBE, UNKNOWN)
        self.check("square(2);", dict(AREA, dimension=3), UNKNOWN)
        self.check("square(2);", dict(PROBE, min=[1, -.5, 0]), ERROR)
        self.check("square(2);", dict(PROBE, min=[2, -.5]), ERROR)
        for engine in ("symbolic", "native", "hybrid", "ideal-csg-z"):
            with self.subTest(engine=engine):
                self.check("square(2);", PROBE, ERROR, engine=engine,
                           domain=[1, 2] if engine == "ideal-csg-z" else None)
