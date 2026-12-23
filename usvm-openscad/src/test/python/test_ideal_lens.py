"""Rectangles joined inside a straight extrusion and used as a moving cut."""
from math import inf, nextafter
import unittest

from test_ideal_seam import analyze, NO, UNKNOWN, YES


PROBE = dict(kind="contains_box", min=[3.75, 1.25, .25], max=[4.25, 1.75, .75])


def strips(start=1):
    return f"square(1); translate([{start},0]) square(1);"


def extrusion(profile, args="height=1"):
    return f"linear_extrude({args}) translate([3,1]) {{ {profile} }}"


JOIN = "union() {" + strips() + "}"
CAP = "translate([2,.5]) circle(r=.5,$fn=16);"
ROUNDED = "union() {" + strips() + CAP + "}"
HOLE = "translate([1,.5]) circle(r=.3,$fn=16);"
CONTROLS = {
    "join": extrusion(strips()),
    "gap": extrusion(strips(nextafter(1., inf))),
    "rounded": extrusion(ROUNDED),
    "cut": extrusion("difference() {" + JOIN + HOLE + "}"),
    "intersection": extrusion("intersection() {" + JOIN + CAP + "}"),
    # Rotation moves the whole profile away from the probe near the upper cap.
    "twist": extrusion(strips(), "height=1,twist=180,slices=16"),
}


def control_statuses():
    """The baseline can miss a proof but must not certify the opposite."""
    statuses = {name: analyze(source, PROBE)[0] for name, source in CONTROLS.items()}
    for name, status in statuses.items():
        if status == (NO if name in ("join", "rounded") else YES):
            raise AssertionError((name, status))
    return statuses


class LensControls(unittest.TestCase):
    def test_join_after_common_translation(self):
        self.assertEqual(YES, analyze(CONTROLS["join"], PROBE)[0])

    def test_one_ulp_gap(self):
        self.assertIn(analyze(CONTROLS["gap"], PROBE)[0], (NO, UNKNOWN))

    def test_rounded_end_is_an_extra_union_member(self):
        self.assertEqual(YES, analyze(CONTROLS["rounded"], PROBE)[0])

    def test_circular_mask_removes_material_on_the_seam(self):
        self.assertIn(analyze(CONTROLS["cut"], PROBE)[0], (NO, UNKNOWN))

    def test_circular_intersection_is_required(self):
        self.assertIn(analyze(CONTROLS["intersection"], PROBE)[0], (NO, UNKNOWN))

    def test_twisted_sweep_cannot_reuse_the_base(self):
        self.assertIn(analyze(CONTROLS["twist"], PROBE)[0], (NO, UNKNOWN))


STOCK = "cube([6,3,2]);"
MOVING = "w=.5; difference() {" + STOCK + extrusion(ROUNDED, "height=w") + "}"


class LensCoverage(unittest.TestCase):
    def test_circular_end_is_material_beyond_both_rectangles(self):
        # The cap is centered at (5,1.5), while both strips end at X <= 5.
        cap = dict(PROBE, min=[5.05, 1.45, .25], max=[5.15, 1.55, .75])
        prop = dict(cap, kind="disjoint_box")
        self.assertEqual(YES, analyze(CONTROLS["rounded"], cap)[0])
        self.assertEqual(NO, analyze(CONTROLS["rounded"], prop)[0])
        cut = "difference() {" + STOCK + CONTROLS["rounded"] + "}"
        self.assertEqual(NO, analyze(cut, cap)[0])
        self.assertEqual(YES, analyze(cut, prop)[0])

    def test_moving_cut_leaves_a_partial_probe(self):
        for kind, expected in (("contains_box", NO), ("intersects_box", YES), ("disjoint_box", NO)):
            with self.subTest(kind=kind):
                status, analysis = analyze(MOVING, dict(PROBE, kind=kind), [.45, .55])
                self.assertEqual(expected, status, analysis)
                self.assertEqual(1, analysis["metrics"]["boxesChecked"])
                cover = analysis["idealCoverage"]
                self.assertTrue(cover["complete"])
                self.assertEqual([], cover["unresolved"])
                leaf, = cover["leaves"]
                self.assertEqual({"w": [.45, .55]}, leaf["inputs"])
                self.assertEqual(kind, leaf["idealCsg"]["kind"])
                self.assertEqual("ideal_" + leaf["idealCsg"]["relation"], status[1])

    def test_contact_at_each_cap_remains_unresolved(self):
        # Material survives above w, so increasing w first breaks full
        # containment at .25 and then removes all positive overlap at .75.
        for kind, threshold in (("contains_box", .25), ("intersects_box", .75), ("disjoint_box", .75)):
            with self.subTest(kind=kind):
                status, analysis = analyze(MOVING, dict(PROBE, kind=kind), [.125, 1.125])
                self.assertEqual(UNKNOWN, status, analysis)
                cover = analysis["idealCoverage"]
                self.assertFalse(cover["complete"])
                self.assertTrue(any(a <= threshold <= b for a, b in (u["w"] for u in cover["unresolved"])))
                self.assertTrue(all(u["w"][1] - u["w"][0] <= .01 for u in cover["unresolved"]))
                self.assertEqual({"satisfied", "violated"}, {l["idealCsg"]["relation"] for l in cover["leaves"]})
                for leaf in cover["leaves"]:
                    lo, hi = leaf["inputs"]["w"]
                    self.assertTrue(hi < threshold or lo > threshold)
                    passed = lo > threshold if kind == "disjoint_box" else hi < threshold
                    self.assertEqual("satisfied" if passed else "violated", leaf["idealCsg"]["relation"])
