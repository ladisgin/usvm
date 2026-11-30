"""Geometry changes caused by grouping, child selection and dynamic fragment variables."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from peg_machine import compile_source
from source_pipeline import run_machine


class GeometryCompilerTest(unittest.TestCase):
    def run_model(self, source, query, *, module=None):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "model.scad"
            path.write_text(source, encoding="utf-8")
            program = compile_source(path, {}, module=module, geometry=query)
            with patch.dict(os.environ, {"USVM_OPENSCAD_MACHINE": os.environ["USVM_OPENSCAD_TEST_CLI"]}):
                return run_machine(program, 60)

    def test_dxf_asset_uses_declaring_library_and_survives_relocation(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            library = root / "assembly"
            library.mkdir()
            generator = library / "drawing.scad"
            generator.write_text("square([2, 4]);")
            asset = library / "part drawing.DXF"
            subprocess.run(["openscad", "--export-format", "dxf", "-o", asset, generator], check=True, capture_output=True)
            (library / "part.scad").write_text('module part(h) {linear_extrude(h) import(file="part drawing.DXF");}')
            model = root / "main.scad"
            model.write_text("use <assembly/part.scad>\npart(3);")
            (root / asset.name).write_bytes(b"unrelated drawing with the same name")
            program = compile_source(model, {}, geometry={"kind": "volume", "min": 23.99, "max": 24.01})
            self.assertEqual(1, len(program["dxfAssets"]))
            asset.unlink()
            with patch.dict(os.environ, {"USVM_OPENSCAD_MACHINE": os.environ["USVM_OPENSCAD_TEST_CLI"]}):
                report = run_machine(program, 45)
            self.assertEqual("no_violation", report["status"], report)

    def volume(self, source, lower, upper, *, module=None):
        result = self.run_model(source, {"kind": "volume", "min": lower, "max": upper}, module=module)
        self.assertEqual("no_violation", result["status"], result)

    def test_first_operand_of_difference_preserves_implicit_union(self):
        # The first operand consists of two disjoint unit cubes. Subtracting the
        # cube at the origin leaves the second cube in all four constructions.
        pieces = "{cube(); translate([2,0,0])cube();}"
        for operand in ["if(true)" + pieces, "let(x=1)" + pieces,
                        "for(x=[0,2])translate([x,0,0])cube();", "pair();", "childPair()" + pieces]:
            with self.subTest(operand=operand):
                self.volume("module pair()" + pieces + "module childPair(){children();}"
                            + "difference(){" + operand + "cube();}", 1, 1)

    def test_absent_operand_and_selected_empty_group_differ(self):
        self.volume("difference(){if(false)cube(); cube();}", 1, 1)
        result = self.run_model("difference(){if(true){} cube();}", {"kind": "empty", "dimension": 3})
        self.assertEqual("no_violation", result["status"], result)
        self.volume("module m(){difference(){children(9);cube();}} m(){cube();}", 1, 1)

    def test_intersection_for_and_background(self):
        self.volume("intersection_for(i=[0,1]){translate([i,0,0])cube(2);cube(2);}", 4, 4)
        self.volume("difference(){%cube(3);cube(2);}", 8, 8)

    def test_fragment_override_reaches_deferred_geometry(self):
        # An equilateral triangle of circumradius two has area 3*sqrt(3).
        self.volume("$fn=4; module pass(){children();} module tri(){"
                    "linear_extrude(1,$fn=3)pass()circle(r=2);}", 5.195, 5.197, module="tri")

    def test_fragment_variables_from_child_scope_and_explicit_actuals(self):
        bounds = {"kind": "bounds", "min": [-4, None, None], "max": [4, None, None], "tolerance": 0.0001}
        result = self.run_model("$fn=4;rotate_extrude(){$fn=3;translate([3,0])square(1);}", bounds)
        self.assertEqual("candidate", result["status"], result)
        self.assertEqual("postcondition", result["reason"], result)
        self.volume("$fn=16;linear_extrude(1)offset(r=5){$fn=4;square(10);}", 350, 350)
        self.volume("linear_extrude(1,$fn=6){$fn=3;circle(2);}", 10.39, 10.40)
        self.volume("$x=4;translate([0,0,0],$x=6){$x=3;cube($x);}", 216, 216)
        self.volume("$x=4;cube(size=$x,$x=3);", 27, 27)
        self.volume("$x=4;cube($x=3,size=$x);", 64, 64)

    def test_primitive_with_children_reports_unsupported_at_the_call(self):
        for source in ("cube()assert(false);", "cube(){s=3;}"):
            with self.subTest(source=source):
                result = self.run_model("\n" + source, {"kind": "nonempty", "dimension": 3})
                self.assertEqual("unsupported", result["status"], result)
                self.assertIn("does not support child modules", result["reason"])
                self.assertEqual(2, result["source"]["line"])
        self.volume("cube(){ /* comment */ }", 1, 1)

    def test_call_to_function_from_local_vector(self):
        self.volume("module part(){p=3; f=[function(x)p+x]; cube(f[0](1));}part();", 64, 64)

    def test_recursive_child_wrappers_preserve_geometry(self):
        source = """
        module move(n) {
            if (n > 0) move(n-1) translate([n,0,0]) children();
            else children();
        }
        union() {
            move(2) cube(2);
            translate([4.5,0,0]) cube(2);
        }
        """
        self.volume(source, 14, 14)

    def test_nested_module_forwards_child_through_a_sibling(self):
        source = """
        module part(width) {
            factor=2;
            module pass(width) { grow() children(1); }
            module grow(v=factor) { scale([v,1,1]) children(); }
            for(factor=[9]) pass(7) { assert(false); cube(width); }
        }
        part(3);
        """
        self.volume(source, 54, 54)
