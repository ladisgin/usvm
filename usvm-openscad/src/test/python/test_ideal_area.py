"""Planar area, cuts and partial coverage through the installed ideal CSG CLI."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


YES, NO, UNKNOWN, ERROR = (0, "ideal_satisfied"), (1, "ideal_violated"), (3, "inconclusive"), (2, "error")
AREA = dict(kind="nonempty", dimension=2)
PROBE = dict(kind="contains_box", min=[1, -.5], max=[2, .5])
EDGE = "difference(){circle(r=6,$fn=16); translate([t,-5]) square([6,10]);}"


class IdealAreaTest(unittest.TestCase):
    def check(self, body, query, expected, *, domain=None, engine="ideal-csg"):
        inputs = {} if domain is None else {"t": {"real": domain}}
        flags = []
        if domain is not None:
            flags += ["--trig-mode", "interval", "--interval-max-boxes", "127"]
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
            cover = analysis["idealCoverage"]
            self.assertEqual(expected != UNKNOWN, cover["complete"])
            self.assertEqual(cover["complete"], not cover["unresolved"])
            observations = [leaf["idealCsg"] for leaf in cover["leaves"]]
        else:
            observations = [analysis["idealCsg"]] if "idealCsg" in analysis else []
        if expected in (YES, NO):
            self.assertTrue(observations)
        for obs in observations:
            self.assertEqual(2, obs["dimension"])
            self.assertEqual(query["kind"], obs["kind"])
            self.assertEqual("ideal_csg_without_native_meshing", obs["semantics"])
            if expected in (YES, NO):
                self.assertEqual("satisfied" if expected == YES else "violated", obs["relation"])
        return analysis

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
        # At t=1 the only possible intersection is on the edge of the probe.
        self.check(EDGE, dict(PROBE, kind="intersects_box"), UNKNOWN, domain=[1, 1])

    def test_an_interior_strip_and_a_clear_strip_on_the_same_interval(self):
        for kind, expected in (("contains_box", NO), ("intersects_box", YES), ("disjoint_box", NO)):
            with self.subTest(kind=kind):
                result = self.check(EDGE, dict(PROBE, kind=kind), expected, domain=[1.3, 1.7])
                self.assertEqual(1, result["metrics"]["boxesChecked"])

    def test_moving_boundary_retains_the_undecided_contact(self):
        for kind, threshold in (("contains_box", 2), ("intersects_box", 1), ("disjoint_box", 1)):
            with self.subTest(kind=kind):
                result = self.check(EDGE, dict(PROBE, kind=kind), UNKNOWN, domain=[0, 3])
                cover = result["idealCoverage"]
                self.assertTrue(any(a <= threshold <= b for a, b in (u["t"] for u in cover["unresolved"])))
                self.assertEqual({"satisfied", "violated"}, {l["idealCsg"]["relation"] for l in cover["leaves"]})
                for leaf in cover["leaves"]:
                    lo, hi = leaf["inputs"]["t"]
                    self.assertTrue(hi < threshold or lo > threshold)
                    satisfied = hi < threshold if kind == "disjoint_box" else lo > threshold
                    self.assertEqual("satisfied" if satisfied else "violated", leaf["idealCsg"]["relation"])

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
