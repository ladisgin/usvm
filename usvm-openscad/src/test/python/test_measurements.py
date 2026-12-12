"""Native function calls through the source compiler and the finite-value machine."""
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from peg_machine import compile_source
from source_pipeline import run_machine


DRAWING = """0
SECTION
2
ENTITIES
0
LINE
8
A
10
0
20
0
11
6
21
4
0
LINE
8
A
10
0
20
4
11
6
21
0
0
DIMENSION
8
A
1
width
70
1
13
0
23
0
14
3
24
4
0
ENDSEC
0
EOF
"""


class MeasurementTest(unittest.TestCase):
    def exercise(self, standard, executable):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(
            os.environ, USVM_OPENSCAD_STANDARD=standard, USVM_OPENSCAD_EXECUTABLE=executable,
            USVM_OPENSCAD_MACHINE=os.environ["USVM_OPENSCAD_TEST_CLI"],
        ):
            root = Path(tmp)
            drawing = root / "test.dxf"
            drawing.write_text(DRAWING)
            model = root / "model.scad"
            model.write_text("""
                assert(dxf_cross(file="test.dxf",layer="A")==[3,2]);
                assert(dxf_cross(file="test.dxf",origin=[1,1],scale=2)==[4,2]);
                assert(dxf_dim(file="test.dxf",name="width")==5);
                assert(is_undef(dxf_dim(file="test.dxf",name="missing")));
                assert(dxf_cross(file="test.dxf",layer="A")==[3,2]);
            """)
            program = compile_source(model, {})
            self.assertEqual(1, len(program["dxfAssets"]))
            drawing.unlink()
            result = run_machine(program, 60)
            self.assertEqual("no_violation", result["status"], result)
            self.assertEqual(4, result["metrics"]["geometryEvaluations"])
            if standard == "2021.01":
                return
            model.write_text(r"""
                t=textmetrics("AV",size=10);
                assert(t.advance.x>0 && t.size.y>0 && t.ascent>0 && t.descent<=0);
                assert(textmetrics("").size==[0,0]);
                assert(textmetrics("אב",direction="rtl").advance.x>0);
                assert(textmetrics("a\");echo(1);//").advance.x>0);
                f=fontmetrics(size=10);
                assert(f.nominal.ascent>0 && f.max.descent<0 && f.interline>0);
                assert(len(f.font.family)>0 && len(f.font.style)>0);
            """, encoding="utf-8")
            result = run_machine(compile_source(model, {}), 90)
            self.assertEqual("no_violation", result["status"], result)

    def test_legacy_drawing(self):
        self.exercise("2021.01", "openscad")

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_RC1"), "requires OpenSCAD RC1")
    def test_rc1(self):
        self.exercise("2026.11-RC1", os.environ["USVM_TEST_OPENSCAD_RC1"])

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_DEV"), "requires OpenSCAD development")
    def test_dev(self):
        self.exercise("2026-dev", os.environ["USVM_TEST_OPENSCAD_DEV"])
