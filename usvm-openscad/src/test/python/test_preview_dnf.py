import shutil
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main/python"))
from geometry_kernel import _preview_dnf, observe, validate_query


class PreviewDnfTest(unittest.TestCase):
    def test_query(self):
        q = {"kind": "csg_complexity", "maxLiterals": 2**53-1}
        self.assertEqual(q, validate_query(q))
        for invalid in [True, -1, 1.5, 2**53, None]:
            with self.assertRaises(ValueError):
                validate_query(dict(q, maxLiterals=invalid))
        with self.assertRaises(ValueError):
            validate_query({"kind": "all", "checks": [q]})

    def test_first_nonempty_operand_and_nested_difference(self):
        source = """difference() {
%   group() {
        cube();
    }
    union();
    #cube();
    difference() {
        sphere();
        intersection() {
            cylinder();
            cube();
        }
    }
}
"""
        # A - (B - C*D) = A*!B + A*C*D
        self.assertEqual((2, 5), _preview_dnf(source.splitlines()))
        self.assertEqual((0, 0), _preview_dnf(["%sphere();", "group();", ""]))

    def test_budget_and_opaque_operations(self):
        huge = ["intersection() {"] + ["union() {", "cube();", "sphere();", "}"] * 1024 + ["}"]
        with self.assertRaisesRegex(ValueError, "1024 bits"):
            _preview_dnf(huge)
        self.assertEqual((1, 1), _preview_dnf(["hull() {", *huge, "}"]))
        self.assertEqual((1, 1), _preview_dnf(['text(text = "x); { }");']))

    def test_reject_unrecognized_structure(self):
        for lines in [["cube(); sphere();"], ["group() {"], ["}"], ["unknown();"],
                      ["%unknown();"], ["cube() {", "}"]]:
            with self.subTest(lines=lines), self.assertRaises(ValueError):
                _preview_dnf(lines)

    @unittest.skipUnless(shutil.which("openscad"), "OpenSCAD unavailable")
    def test_native_root_and_diagnostics(self):
        with tempfile.TemporaryDirectory() as folder:
            source = Path(folder) / "test.scad"
            query = {"kind": "csg_complexity", "maxLiterals": 1}
            source.write_text("cube(); if($preview && is_undef(ord(undef))) !union(){cube(); sphere();}")
            result = observe(source, query)
            self.assertEqual((2, 2, False), (result["products"], result["literals"], result["passed"]))
            self.assertIn("ord() argument undef", result["warnings"][0])
            source.write_text("missing_module(); cube();")
            with self.assertRaises(ValueError):
                observe(source, query)
