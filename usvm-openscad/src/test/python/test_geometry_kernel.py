import math
from pathlib import Path
import shutil
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main/python"))
from geometry_kernel import _ascii_triangles, observe, validate_query


class GeometryQueryTests(unittest.TestCase):
    def test_ascii_exact_decimals_and_truncated_records(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "model.stl"
            template = """solid sample
 facet normal 0 0 1
 outer loop
 vertex 0 0 0
 vertex 1e-1 0.3 0
 vertex 0.3 {} 0
 endloop
 endfacet
endsolid sample
"""
            path.write_text(template.format("0.9"))
            self.assertEqual(1, _ascii_triangles(path)["degenerateTriangles"])
            path.write_text(template.format("0.90000000000000001"))
            self.assertTrue(_ascii_triangles(path)["passed"])
            for invalid in (template.format("inf"), template.format("0.9")[:-9],
                            "solid s\nendsolid s\n", template.format("1") + "junk"):
                path.write_text(invalid)
                with self.assertRaises(ValueError):
                    _ascii_triangles(path)

    def test_reject_malformed_queries(self):
        for query in [
            {"kind": "ascii_stl_nondegenerate", "threshold": 1},
            {"kind": "all", "checks": [{"kind": "ascii_stl_nondegenerate"}]},
            {"kind": "volume", "min": 0, "max": math.inf},
            {"kind": "volume", "min": 0, "max": 10**400},
            {"kind": "bounds", "min": [None, None], "max": [None, None]},
            {"kind": "empty", "dimension": True},
            {"kind": "nonempty", "dimension": 2, "extra": 1},
            {"kind": "contains_box", "min": [0, 0, 1], "max": [1, 1, 1]},
            {"kind": "all", "checks": [{"kind": "empty", "dimension": 2}, {"kind": "empty", "dimension": 3}]},
        ]:
            with self.subTest(query=query), self.assertRaises(ValueError):
                validate_query(query)


@unittest.skipUnless(shutil.which("openscad"), "native OpenSCAD required")
class NativeGeometryTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / "model source.scad"

    def check(self, code, query, **kwargs):
        self.path.write_text(code)
        return observe(self.path, query, **kwargs)

    def test_unlisted_named_argument_preserves_native_geometry(self):
        self.assertTrue(self.check(
            "linear_extrude(2) polygon([[0,0],[3,0],[0,4]],path=[[0,2]]);",
            {"kind": "volume", "min": 11.99, "max": 12.01})["passed"])
        self.assertTrue(self.check(
            "circle(r=2,center=false,$fn=4);",
            {"kind": "bounds", "min": [-2, -2], "max": [2, 2]})["passed"])
        with self.assertRaisesRegex(ValueError, "Unable to convert"):
            self.check("cube(size=[1,undef,2],unlisted=1);", {"kind": "nonempty", "dimension": 3})

    def test_zero_width_2d_projection_contributes_no_area(self):
        self.assertTrue(self.check(
            "linear_extrude(1) union(){ rotate([90,0,0]) square(8); square(2); }",
            {"kind": "volume", "min": 4, "max": 4})["passed"])

    def test_regularized_bushing_queries(self):
        self.path.write_text("difference(){ cylinder(r=5,h=4,$fn=64); translate([0,0,-1]) cylinder(r=2,h=6,$fn=64); }")
        checks = [
            {"kind": "nonempty", "dimension": 3},
            {"kind": "disjoint_box", "min": [-1, -1, -1], "max": [1, 1, 5]},
            {"kind": "contains_box", "min": [3, -0.5, 0], "max": [4, 0.5, 4]},
            {"kind": "bounds", "min": [-5, None, 0], "max": [5, None, 4]},
            {"kind": "volume", "min": 263, "max": 264},
            {"kind": "disjoint_box", "min": [3, -0.5, 0], "max": [4, 0.5, 4]},
            {"kind": "contains_box", "min": [-3, -0.5, 1], "max": [3, 0.5, 2]},
        ]
        result = observe(self.path, {"kind": "all", "checks": checks})
        self.assertEqual([c["passed"] for c in result["checks"]], [True]*5 + [False]*2)
        self.assertFalse(result["passed"])

    def test_final_render_overrides_library_and_touching_boxes(self):
        root = self.path.parent / "library with space"
        root.mkdir()
        (root / "shape.scad").write_text("module shape(n){ cube(n); }")
        self.path.write_text("use <shape.scad>\nn=1; if (!$preview) shape(n);")
        result = observe(self.path, {"kind": "all", "checks": [
            {"kind": "disjoint_box", "min": [2, 0, 0], "max": [3, 1, 1]},
            {"kind": "volume", "min": 8, "max": 8}]}, libraries=[root], definitions=["n=2"])
        self.assertTrue(result["passed"], result)

    def test_box_preserves_independent_decimal_endpoints(self):
        q = {"kind": "contains_box", "min": [-0.1, -1, -1], "max": [0.2, 1, 1]}
        self.assertTrue(self.check("cube(10,center=true);", q)["passed"])

    def test_narrow_boxes_have_interior(self):
        for kind, x in (("disjoint_box", 0.25), ("contains_box", 1.25)):
            with self.subTest(kind=kind):
                result = self.check("cube();", {"kind": kind, "min": [x, 0.25, 0.25],
                                                "max": [x + 1e-7, 0.75, 0.75]})
                self.assertFalse(result["passed"], result)

    def test_2d_and_empty(self):
        result = self.check("translate([-3,2]) square([5,7]);", {"kind": "bounds", "min": [-3, 2], "max": [2, 9]})
        self.assertTrue(result["passed"])
        for dim, primitive in ((2, "square"), (3, "cube")):
            result = self.check(f"difference(){{ {primitive}(2); {primitive}(2); }}",
                                {"kind": "empty", "dimension": dim})
            self.assertTrue(result["passed"])
        with self.assertRaises(ValueError):
            self.check("cube(1);", {"kind": "empty", "dimension": 2})
        with self.assertRaises(ValueError):
            self.check("square(1);", {"kind": "empty", "dimension": 3})

    def test_invalid_source_never_certifies_empty(self):
        for code in ('include <missing library.scad>\ncube(1);', 'assert(false);', 'unknown_shape();',
                     'union(){sphere(1);square(1);}'):
            with self.subTest(code=code), self.assertRaises(ValueError):
                self.check(code, {"kind": "empty", "dimension": 3})

    def test_volume_of_enclosed_cavity(self):
        q = {"kind": "volume", "min": 56, "max": 56}
        self.assertTrue(self.check("difference(){ cube(4); translate([1,1,1]) cube(2); }", q)["passed"])


if __name__ == "__main__":
    unittest.main()
