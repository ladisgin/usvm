"""Exact shared faces of axis-aligned solids through the installed ideal CSG CLI."""
import json
from math import inf, nextafter
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


YES, NO, UNKNOWN = (0, "ideal_satisfied"), (1, "ideal_violated"), (3, "inconclusive")
MIXED = (1, "ideal_mixed")
SEAM = dict(kind="contains_box", min=[.75, .25, .25], max=[1.25, .75, .75])


def pair(x):
    return f"cube(1); translate([{x},0,0]) cube(1);"


CONTROLS = {
    "join": (pair(1), SEAM),
    "gap": (pair(nextafter(1., inf)), SEAM),
    "overlap": (pair(nextafter(1., 0.)), SEAM),
    "corner": ("cube(1); translate([1,1,1]) cube(1);",
               dict(kind="contains_box", min=[.75] * 3, max=[1.25] * 3)),
    "cut": ("difference(){union(){" + pair(1) + "} translate([.95,-1,-1]) cube([.1,3,3]);}", SEAM),
    # The second cube lies in x <= 1. Ignoring its rotation would fill the probe.
    "rotation": ("cube(1); translate([1,0,0]) rotate(135) cube(1);", SEAM),
}


def analyze(body, query, domain=None):
    inputs = {} if domain is None else {"w": {"real": domain}}
    flags = (["--reclaim-call-nodes"] if domain is None else
             ["--trig-mode", "interval", "--interval-max-boxes", "511", "--ideal-resolution", "0.01"])
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "seam.scad"
        path.write_text(body)
        proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path,
                               "--geometry-engine", "ideal-csg", "--inputs", json.dumps(inputs),
                               "--geometry", json.dumps(query), *flags],
                              capture_output=True, text=True, timeout=60)
    report = json.loads(proc.stdout)
    status = proc.returncode, report["status"]
    if status not in (YES, NO, UNKNOWN, MIXED) or "replay" in report:
        raise AssertionError(report)
    analysis = report["analysis"]
    metrics = analysis["metrics"]
    if (analysis["status"] != status[1] or metrics["geometryEvaluations"] or
            domain is not None and metrics["pointsChecked"]):
        raise AssertionError(report)
    return status, analysis


def control_statuses():
    """Run the same six controls on a baseline CLI that may miss the two positive proofs."""
    statuses = {name: analyze(*case)[0] for name, case in CONTROLS.items()}
    for name, status in statuses.items():
        if status == (NO if name in ("join", "overlap") else YES):
            raise AssertionError((name, status))
    return statuses


class SeamControls(unittest.TestCase):
    def test_join(self):
        self.assertEqual(YES, analyze(*CONTROLS["join"])[0])

    def test_gap(self):
        self.assertEqual(NO, analyze(*CONTROLS["gap"])[0])

    def test_overlap(self):
        self.assertEqual(YES, analyze(*CONTROLS["overlap"])[0])

    def test_corner(self):
        self.assertEqual(NO, analyze(*CONTROLS["corner"])[0])

    def test_cut(self):
        self.assertEqual(NO, analyze(*CONTROLS["cut"])[0])

    def test_rotation(self):
        self.assertIn(analyze(*CONTROLS["rotation"])[0], (NO, UNKNOWN))


MOVING = "w=.75; cube(1); translate([1,0,0]) cube([1,w,1]);"
RIGHT = dict(SEAM, min=[1.125, .25, .25])


class SeamCoverage(unittest.TestCase):
    def check(self, body, query, expected, domain=None):
        status, analysis = analyze(body, query, domain)
        self.assertEqual(expected, status, analysis)
        if domain is None:
            observations = [analysis["idealCsg"]] if expected != UNKNOWN else []
        else:
            cover = analysis["idealCoverage"]
            self.assertEqual(expected != UNKNOWN, cover["complete"])
            self.assertEqual(cover["complete"], not cover["unresolved"])
            observations = [leaf["idealCsg"] for leaf in cover["leaves"]]
        if expected != UNKNOWN:
            self.assertTrue(observations)
        for obs in observations:
            self.assertEqual(query["kind"], obs["kind"])
            self.assertEqual(len(query["min"]), obs.get("dimension", 3))
            self.assertEqual("ideal_csg_without_native_meshing", obs["semantics"])
            if expected in (YES, NO):
                self.assertEqual("satisfied" if expected == YES else "violated", obs["relation"])
        return analysis

    def test_nested_unions_and_translations_in_both_dimensions(self):
        chain = """translate([4,0,0]) union() {
            translate([1,0,0]) union() { translate([1,0,0]) cube(1); cube(1); }
            cube(1);
        }"""
        self.check(chain, dict(SEAM, min=[4.25, .25, .25], max=[6.75, .75, .75]), YES)
        planar = "w=1; union(){translate([0,1]) square([w,1]); square(1);}"
        box = dict(kind="contains_box", min=[.25, .75], max=[.75, 1.25])
        self.check(planar, box, YES)
        self.check(planar, box, YES, [.875, 1.25])

    def test_a_possible_gap_cannot_be_closed_by_the_outer_envelopes(self):
        body = "w=1; cube(1); translate([w,0,0]) cube(1);"
        domain = [1., nextafter(1., inf)]
        result = self.check(body, SEAM, UNKNOWN, domain)
        self.assertEqual([{"w": domain}], result["idealCoverage"]["unresolved"])

    def test_external_contact_and_partial_coverage(self):
        self.check(MOVING, SEAM, YES)
        self.check(MOVING, SEAM, YES, [.875, 1.])
        self.check(MOVING, SEAM, NO, [.4, .6])
        for kind, across, right in (("intersects_box", YES, NO), ("disjoint_box", NO, YES)):
            with self.subTest(kind=kind):
                self.check(MOVING, dict(SEAM, kind=kind), across, [.1, 1.])
                self.check(MOVING, dict(RIGHT, kind=kind), right, [.1, .2])

    def test_the_moving_edge_crosses_each_threshold(self):
        for probe, kind, threshold in ((SEAM, "contains_box", .75), (RIGHT, "intersects_box", .25),
                                       (RIGHT, "disjoint_box", .25)):
            with self.subTest(kind=kind):
                result = self.check(MOVING, dict(probe, kind=kind), MIXED, [.1, 1.])
                cover = result["idealCoverage"]
                spans = [leaf["inputs"]["w"] for leaf in cover["leaves"]]
                self.assertIn([threshold, threshold], spans)
                self.assertEqual((.1, 1.), (spans[0][0], spans[-1][1]))
                self.assertTrue(all(nextafter(a[1], inf) == b[0] for a, b in zip(spans, spans[1:])))
                self.assertEqual({"satisfied", "violated"}, {l["idealCsg"]["relation"] for l in cover["leaves"]})
                for leaf in cover["leaves"]:
                    lo, hi = leaf["inputs"]["w"]
                    if kind == "contains_box":
                        self.assertTrue(hi < threshold or lo >= threshold)
                        passed = lo >= threshold
                    else:
                        self.assertTrue(hi <= threshold or lo > threshold)
                        passed = hi <= threshold if kind == "disjoint_box" else lo > threshold
                    self.assertEqual("satisfied" if passed else "violated", leaf["idealCsg"]["relation"])
