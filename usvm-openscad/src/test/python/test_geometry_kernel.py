import json
import math
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main/python"))
from geometry_kernel import (_ascii_triangles, _exterior_genus, _mesh, _polyhedron_planar, _polyhedron_simple,
                             observe, validate_query)


class GeometryQueryTests(unittest.TestCase):
    @staticmethod
    def tetra(x, y, z, size, *, invert=False):
        a, b = (x, y, z), (x + size, y, z)
        c, d = (x, y + size, z), (x, y, z + size)
        triangles = [(a, c, b), (a, b, d), (b, c, d), (c, a, d)]
        return [t[::-1] for t in triangles] if invert else triangles

    def test_genus_ignores_disjoint_cavities_and_rejects_invalid_nesting(self):
        outer = self.tetra(0, 0, 0, 20)
        inner = self.tetra(1, 1, 1, 4, invert=True)
        second = self.tetra(8, 1, 1, 1, invert=True)
        result = _exterior_genus(second + outer + inner, math.inf)
        self.assertEqual(dict(genus=0, euler=2, vertices=4, edges=6, faces=4, cavities=2), result)
        for shell in (self.tetra(25, 1, 1, 1, invert=True), self.tetra(2, 2, 2, .5, invert=True)):
            with self.assertRaisesRegex(ValueError, "nesting"):
                _exterior_genus(outer + inner + shell, math.inf)
        with self.assertRaisesRegex(ValueError, "orientation|outward"):
            _exterior_genus(inner, math.inf)

    def test_genus_rejects_intersections_and_disconnected_vertex_links(self):
        first = self.tetra(0, 0, 0, 3)
        with self.assertRaisesRegex(ValueError, "intersection"):
            _exterior_genus(first + self.tetra(1, 1, 0.5, 2), math.inf)
        with self.assertRaisesRegex(ValueError, "nonmanifold vertex"):
            _exterior_genus(first + self.tetra(0, 0, 0, -3, invert=True), math.inf)
        with self.assertRaises(subprocess.TimeoutExpired):
            _exterior_genus(first, 0)

    def test_binary_stl_reports_first_collapsed_triangle_in_file_order(self):
        a, b, c, d = (0, 0, 0), (1, 0, 0), (0, 1, 0), (0, 0, 1)
        tetrahedron = [(a, b, c), (a, d, b), (a, c, d), (b, d, c)]
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "model.stl"

            def write(faces):
                records = (struct.pack("<12x9f2x", *x, *y, *z) for x, y, z in faces)
                path.write_bytes(struct.pack("<80xI", len(faces)) + b"".join(records))

            write(tetrahedron)
            self.assertEqual(tetrahedron, _mesh(path))
            for index in (0, 2, 3):
                with self.subTest(index=index):
                    write(tetrahedron[:index] + [(a, b, a)] * (4 - index))
                    with self.assertRaises(ValueError) as error:
                        _mesh(path)
                    self.assertEqual(f"Collapsed STL triangle at index {index} (zero-based)", str(error.exception))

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
            {"kind": "polyhedron_planar"},
            {"kind": "polyhedron_planar", "identity": "index"},
            {"kind": "polyhedron_planar", "identity": "csg6", "epsilon": 0},
            {"kind": "all", "checks": [{"kind": "polyhedron_planar", "identity": "csg6"}]},
            {"kind": "polyhedron_simple"},
            {"kind": "polyhedron_simple", "identity": "index"},
            {"kind": "polyhedron_simple", "identity": "csg6", "epsilon": 0},
            {"kind": "all", "checks": [{"kind": "polyhedron_simple", "identity": "csg6"}]},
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


class PlanarFaceTests(unittest.TestCase):
    query = {"kind": "polyhedron_planar", "identity": "csg6"}

    def measure(self, points, faces, deadline=math.inf):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "shape.csg"
            path.write_text(f"polyhedron(points = {json.dumps(points)}, faces = {json.dumps(faces)}, convexity = 1);")
            return _polyhedron_planar(path, self.query, deadline)

    def test_reports_every_nonplanar_face_after_coincident_and_collinear_vertices(self):
        points = [[0, 0, 0], [0, 0, 0], [1, 0, 1], [2, 0, 2], [0, 1, 1], [1, 1, 2], [1, 1, 3]]
        faces = [[0, 1, 2, 3], [0, 1, 2, 3, 4, 6], [3, 2, 4, 5], [6, 4, 2, 0]]
        self.assertEqual({**self.query, "passed": False, "vertices": 7, "faces": 4, "faceIndices": [1, 3]},
                         self.measure(points, faces))
        self.assertTrue(self.measure([[1, 1, 1]] * 4, [[0, 1, 2, 3]])["passed"])

    def test_exact_on_binary64_including_tiny_volume_and_rounded_integers(self):
        face = [[0, 1, 2, 3]]
        tiny = [[0, 0, 0], [1e-250, 0, 0], [0, 1e-250, 0], [0, 0, 1e-250]]
        self.assertFalse(self.measure(tiny, face)["passed"])
        points = [[2**53, 0, 0], [2**53, 1, 0], [2**53, 0, 1], [2**53 + 1, 1, 1]]
        self.assertEqual({**self.query, "passed": True, "vertices": 4, "faces": 1, "faceIndices": []},
                         self.measure(points, face))

    def test_rejects_malformed_faces_and_expired_deadline(self):
        points = [[0, 0, 0], [1, 0, 0], [0, 1, 0], [0, 0, 1]]
        for faces in ([], [[]], [[0, 1]], [[0, 1, 2, 3], [0, 1, 2, 0]], [[0, 1, -1]], [[0, 1, True]]):
            with self.subTest(faces=faces), self.assertRaises(ValueError):
                self.measure(points, faces)
        with self.assertRaises(subprocess.TimeoutExpired):
            self.measure(points, [[0, 1, 2]], deadline=-1)

    def test_limits_checked_before_integer_conversion(self):
        points = [[0, 0, 0]] * 65_537
        face = list(range(65_536))
        with patch("geometry_kernel._read_polyhedron", return_value=(points, [face])):
            self.assertTrue(_polyhedron_planar(None, self.query, math.inf)["passed"])
        for mesh in ((points, [face + [65_536]]), (points, [face] * 16), ([[0, 0, 0]] * 1_000_001, [face])):
            with patch("geometry_kernel._read_polyhedron", return_value=mesh):
                with self.assertRaisesRegex(ValueError, "limit"):
                    _polyhedron_planar(None, self.query, math.inf)


class TriangleMeshTests(unittest.TestCase):
    query = {"kind": "polyhedron_simple", "identity": "csg6"}
    base = [[0, 0, 0], [4, 0, 0], [0, 4, 0]]

    def measure(self, points, faces, deadline=math.inf):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "shape.csg"
            path.write_text(f"polyhedron(points = {json.dumps(points)}, faces = {json.dumps(faces)}, convexity = 1);")
            return _polyhedron_simple(path, self.query, deadline)

    def test_shared_geometry_uses_coordinates_not_indices(self):
        a, b, c = self.base
        for other, expected in [
            ([a, [-1, 0, 0], [0, -1, 0]], None),           # one common vertex
            ([a, b, [0, -1, 0]], None),                    # opposite half-planes
            ([b, a, [1, 1, 1]], None),                     # noncoplanar hinge
            ([a, b, [1, 1, 0]], "intersection"),           # overlap beyond common edge
            ([a, [1, 1, -1], [1, 1, 1]], "intersection"),  # crosses from shared vertex
            ([a, [1, 1, 0], [0, -1, 0]], "intersection"),
            ([b, a, c], "duplicate"),
        ]:
            with self.subTest(other=other):
                result = self.measure(self.base + other, [[0, 1, 2], [3, 4, 5]])
                self.assertEqual(expected, result["defect"])
                self.assertEqual(expected is None, result["passed"])
                self.assertEqual([] if expected is None else [0, 1], result["faceIndices"])

    def test_crossings_and_contacts_without_shared_vertices(self):
        for other, passed in [
            ([[1, 1, -1], [1, 1, 1], [5, 1, 0]], False),
            ([[1, 1, 0], [2, 1, 0], [1, 2, 0]], False),   # contained
            ([[2, 0, 0], [1, -1, 0], [3, -1, 0]], False), # T junction
            ([[2, 0, 0], [2, -1, 1], [2, -1, -1]], False),
            ([[3, 3, 0], [4, 3, 0], [3, 4, 0]], True),    # overlapping boxes only
            ([[3, 3, -1], [3, 3, 1], [5, 3, 0]], True),
        ]:
            with self.subTest(other=other):
                result = self.measure(self.base + other, [[0, 1, 2], [3, 4, 5]])
                self.assertEqual(passed, result["passed"])
                self.assertEqual(None if passed else "intersection", result["defect"])

    def test_exact_binary64_and_degenerate_faces(self):
        tiny = [[0, 0, 0], [1e-250, 0, 0], [0, 1e-250, 0]]
        self.assertTrue(self.measure(tiny, [[0, 1, 2]])["passed"])
        for points in ([[0, 0, 0], [1, 2, 3], [2, 4, 6]],
                       [[2**53, 0, 0], [2**53+1, 0, 0], [1, 1, 0]]):
            result = self.measure(points, [[0, 1, 2]])
            self.assertEqual("degenerate", result["defect"])
            self.assertEqual([0], result["faceIndices"])

    def test_first_pair_in_source_order(self):
        points = self.base + [[x-10, y, z] for x, y, z in self.base]
        result = self.measure(points, [[0, 1, 2], [3, 4, 5], [3, 4, 5], [0, 1, 2]])
        self.assertEqual([0, 3], result["faceIndices"])

    def test_unsupported_inputs_and_deadline(self):
        for faces in ([], [[]], [[0]], [[0, 1]], [[0, 1, 2, 0]], [[0, 1, 3]]):
            with self.subTest(faces=faces), self.assertRaises(ValueError):
                self.measure(self.base, faces)
        with self.assertRaises(subprocess.TimeoutExpired):
            self.measure(self.base, [[0, 1, 2]], deadline=-1)


@unittest.skipUnless(shutil.which("openscad"), "native OpenSCAD required")
class NativeGeometryTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / "model source.scad"

    def check(self, code, query, **kwargs):
        self.path.write_text(code)
        return observe(self.path, query, **kwargs)

    def test_polyhedron_planar_uses_final_csg_before_transforms(self):
        code = "scale([1,1,0]) polyhedron([[0,0,0],[1,0,0],[0,1,0],[1,1,1]],[[0,1,2,3]]);"
        report = self.check("if (!$preview) " + code, PlanarFaceTests.query)
        self.assertEqual([0], report["faceIndices"])
        with self.assertRaisesRegex(ValueError, "exactly one"):
            self.check(code + code, PlanarFaceTests.query)

    def test_polyhedron_simple_before_boolean_operations(self):
        code = "polyhedron([[0,0,0],[4,0,0],[0,4,0],[1,1,-1],[1,1,1],[5,1,0]],[[0,1,2],[3,4,5]]);"
        result = self.check("difference(){cube(); " + code + "}", TriangleMeshTests.query)
        self.assertEqual("intersection", result["defect"])
        self.assertEqual([0, 1], result["faceIndices"])
        with self.assertRaisesRegex(ValueError, "exactly one"):
            self.check(code + code, TriangleMeshTests.query)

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
