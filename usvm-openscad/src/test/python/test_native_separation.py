import math
import os
from pathlib import Path
import shutil
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main/python"))
import geometry_kernel as kernel


class SeparationTests(unittest.TestCase):
    def test_outward_rounding_on_both_faces_of_each_gap(self):
        bounds = ((-1.0, 1.0),) * 3
        for axis in range(3):
            for sign in (-1, 1):
                edge = 1.0
                for steps in range(4):
                    with self.subTest(axis=axis, sign=sign, steps=steps):
                        check = dict(kind="disjoint_box", min=[-0.5] * 3, max=[0.5] * 3)
                        check["min"][axis], check["max"][axis] = (
                            (edge, 2.0) if sign > 0 else (-2.0, -edge))
                        # With one outward step on each solid, two steps still touch.
                        self.assertEqual(steps > 2, kernel._separated(bounds, check))
                    edge = math.nextafter(edge, math.inf)


@unittest.skipUnless(shutil.which(os.environ.get("USVM_OPENSCAD_EXECUTABLE", "openscad")),
                     "native OpenSCAD required")
class NativeSeparationTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.source = Path(directory.name) / "model.scad"
        self.source.write_text("difference(){ cube(6); translate([2,2,2]) cube(2); }")
        env = patch.dict(os.environ, USVM_OPENSCAD_BACKEND="CGAL", USVM_OPENSCAD_PROBE_CACHE="")
        env.start()
        self.addCleanup(env.stop)
        spy = patch.object(kernel, "_render", wraps=kernel._render)
        self.render = spy.start()
        self.addCleanup(spy.stop)

    def renders(self, pattern):
        return sum(call.args[0].match(pattern) for call in self.render.call_args_list)

    def test_separated_probes_still_validate_boxes_and_preserve_all_fields(self):
        checks = [
            dict(kind="disjoint_box", min=[7, 1, 1], max=[8, 2, 2]),
            dict(kind="intersects_box", min=[1, -2, 1], max=[2, -1, 2]),
            dict(kind="contains_box", min=[1, 1, 7], max=[2, 2, 8]),
        ]
        result = kernel.observe(self.source, dict(kind="all", checks=checks))
        self.assertEqual(dict(kind="all", passed=False, checks=[
            dict(kind="disjoint_box", passed=True, residual_has_interior=False),
            dict(kind="intersects_box", passed=False, intersection_has_interior=False),
            dict(kind="contains_box", passed=False, residual_has_interior=True),
        ]), result)
        self.assertEqual(3, self.renders("box-*.scad"))
        self.assertEqual(0, self.renders("probe-*.scad"))

    def test_face_contact_cavity_and_material_still_run_booleans(self):
        checks = [
            dict(kind="disjoint_box", min=[6, 1, 1], max=[7, 2, 2]),
            dict(kind="intersects_box", min=[2.5] * 3, max=[3.5] * 3),
            dict(kind="intersects_box", min=[1, 1, 1], max=[3, 3, 3]),
            dict(kind="contains_box", min=[0.5] * 3, max=[1.5] * 3),
        ]
        result = kernel.observe(self.source, dict(kind="all", checks=checks))
        self.assertEqual([True, False, True, True], [c["passed"] for c in result["checks"]])
        self.assertEqual(4, self.renders("probe-*.scad"))

    def test_separation_cannot_hide_unrepresentable_probe(self):
        # OpenSCAD rounds the first endpoint to binary64 before building the box.
        check = dict(kind="disjoint_box", min=[2**53 + 1, 1, 1], max=[2**53 + 8, 2, 2])
        with self.assertRaisesRegex(ValueError, "probe box extents"):
            kernel.observe(self.source, check)
        self.assertEqual(1, self.renders("box-*.scad"))
        self.assertEqual(0, self.renders("probe-*.scad"))


if __name__ == "__main__":
    unittest.main()
