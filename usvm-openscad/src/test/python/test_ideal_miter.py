"""The unexpanded envelope only bounds a nonpositive miter offset."""
import unittest

from test_ideal_seam import analyze, UNKNOWN, YES


class MiterBounds(unittest.TestCase):
    def test_inward_mask_avoids_probe(self):
        body = "difference(){cube(4);linear_extrude(2) offset(delta=-.25) square(2);}"
        prop = dict(kind="contains_box", min=[2.1, .25, .5], max=[2.2, .75, 1.5])
        self.assertEqual(YES, analyze(body, prop)[0])
        # The original square envelope cannot certify the smaller profile.
        cut = "linear_extrude(2) offset(delta=-.25) square(2);"
        edge = dict(prop, min=[.1, .25, .5], max=[.2, .75, 1.5])
        self.assertEqual(UNKNOWN, analyze(cut, edge)[0])

    def test_miter_mask_has_no_outward_xy_limit(self):
        cut = "linear_extrude(2) offset(delta=.2) polygon([[0,0],[2,1],[0,2]]);"
        body = "difference(){cube(4);" + cut + "}"
        # The miter at (2,1) extends by more than .2 along X.
        edge = dict(kind="contains_box", min=[2.21, .99, .5], max=[2.24, 1.01, 1.5])
        self.assertEqual(UNKNOWN, analyze(body, edge)[0])
        high = dict(edge, min=[2.21, .99, 2.5], max=[2.24, 1.01, 3.5])
        self.assertEqual(YES, analyze(body, high)[0])

    def test_independent_material_survives_opaque_profile(self):
        body = "cube(1); linear_extrude(2) offset(delta=1) square(2);"
        prop = dict(kind="contains_box", min=[.2] * 3, max=[.8] * 3)
        self.assertEqual(YES, analyze(body, prop)[0])
