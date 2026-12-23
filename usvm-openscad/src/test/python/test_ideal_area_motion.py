"""Planar probe boundaries after rounded sizing, placement and subtraction."""
from math import inf, nextafter

from test_ideal_area import AreaCli, EXHAUSTED, NO, UNKNOWN, YES


PROBE = dict(kind="contains_box", min=[80, -2], max=[81, 2])
WIDTH = "w=(73+t)*2/2; "
SIZE = "translate([0,-4]) square([w,8]);"
STOCK = "translate([80,0]) circle(r=10,$fn=16);"
CUT = "difference(){" + STOCK + "translate([w,-4]) square([w,8]);}"


def spans():
    # Grow each equality plateau one representable input at a time.
    # The grid spacing changes at 8, so the second one is asymmetric.
    def plateau(t, target, count):
        lo = hi = t
        size = 1
        while (73 + nextafter(lo, -inf)) * 2 / 2 == target:
            lo = nextafter(lo, -inf)
            size += 1
        while (73 + nextafter(hi, inf)) * 2 / 2 == target:
            hi = nextafter(hi, inf)
            size += 1
        if size != count:
            raise AssertionError((target, count, lo, hi))
        return lo, hi

    a, b = plateau(7., 80., 17)
    c, d = plateau(8., 81., 13)
    return [[6., nextafter(a, -inf)], [a, b], [nextafter(b, inf), nextafter(c, -inf)],
            [c, d], [nextafter(d, inf), 12.]]


class IdealAreaMotionTest(AreaCli):
    def test_rounded_size_and_moving_mask(self):
        # The last shape has both a moving centre and a moving half-width.
        # Its right edge is -w + (4*w)/2 and shares the rounded prefix w.
        for body in (SIZE, CUT, "translate([-w,0]) square([w*4,8],center=true);"):
            for kind, expected in (("contains_box", (NO, NO, NO, YES, YES)),
                                   ("intersects_box", (NO, NO, YES, YES, YES)),
                                   ("disjoint_box", (YES, YES, NO, NO, NO))):
                with self.subTest(body=body, kind=kind):
                    self.check_partition(WIDTH + body, dict(PROBE, kind=kind), spans(), expected)

    def test_unvisited_plateau_and_tail_are_still_pending(self):
        result = self.check(WIDTH + CUT, PROBE, EXHAUSTED, domain=[6, 12], budget=4)
        cover = result["idealCoverage"]
        self.assertEqual(spans()[:3], [leaf["inputs"]["t"] for leaf in cover["leaves"]])
        self.assertEqual(["violated"] * 3, [leaf["idealCsg"]["relation"] for leaf in cover["leaves"]])
        self.assertEqual([{"t": span} for span in spans()[3:]], cover["unresolved"])

    def test_other_branches_and_axis_direction_matter(self):
        full = spans()[3]
        self.check(WIDTH + "scale([-1,1]) rotate(90) translate([-4,0]) square([8,w]);",
                   PROBE, YES, domain=full, budget=1)
        self.check(WIDTH + "rotate(90) translate([-4,0]) square([8,w]);",
                   dict(PROBE, kind="intersects_box"), NO, domain=full, budget=1)
        self.check(WIDTH + CUT + STOCK, PROBE, YES, domain=[6, 12], budget=1)
        self.check(WIDTH + "intersection(){" + SIZE + "square([200,3],center=true);}",
                   PROBE, NO, domain=full, budget=1)
        self.check(WIDTH + "difference(){" + SIZE + "projection(cut=true) cube(400,center=true);}",
                   PROBE, UNKNOWN, domain=full, budget=1)

    def test_equal_outer_edges_are_only_sufficient_for_the_original_planar_probe(self):
        joined = "union(){square(1);translate([1,0]) square(1);}"
        self.check(joined, dict(kind="contains_box", min=[0, 0], max=[2, 1]), YES)
        # The same outer edges cannot certify a strict XY neighbourhood
        # for an auxiliary profile check in a straight extrusion.
        self.check("linear_extrude(1)" + joined,
                   dict(kind="contains_box", min=[0, 0, .25], max=[2, 1, .75]), UNKNOWN)
