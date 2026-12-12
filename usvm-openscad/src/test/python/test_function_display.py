"""Compare source closures with the native AST printer, preserving typed echo values."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from peg_machine import compile_source
from source_pipeline import run_machine


class FunctionDisplayTest(unittest.TestCase):
    def exercise(self, standard, executable):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(
            os.environ, USVM_OPENSCAD_STANDARD=standard, USVM_OPENSCAD_EXECUTABLE=executable,
            USVM_OPENSCAD_MACHINE=os.environ["USVM_OPENSCAD_TEST_CLI"],
        ):
            model = Path(tmp) / "model.scad"
            output = model.with_suffix(".echo")
            model.write_text(r"""
                f=function(x,y=1.2345678,z="a\"bc") let(a=x,b=-2^3)
                    [a, x%2, x!=0, y^2^4, x.y, (x+y)[0], x ? true : undef, [1:2:4], [x:y]];
                g=function(x) assert(x>0, "x") echo(x, z=3) abs(x)+foo(v=0,1);
                h=function(x) [for(i=[1:x], j=[1:2]) let(y=i) if(y) each [y] else 2,for(k=0;k<3;k=k+1) k];
                j=function(a) function(b) a+b;
                k=function(t) (function(i) t+i)(3);
                m=function(t) [t(1), t.x(3), t[0](3), (t?x:y)(42),t(3)(9)];
                echo(f);echo(g);echo(h);echo(j);echo(k);echo(m);
                echo([f], str(f));
                assert(str(function(x)x)=="function(x) x");
            """, encoding="utf-8")
            subprocess.run([executable, "-o", output, model], check=True, capture_output=True, timeout=30)
            native = [line.removeprefix("ECHO: ") for line in output.read_text().splitlines() if line.startswith("ECHO: ")]
            self.assertEqual(7, len(native))
            result = run_machine(compile_source(model, {}, observe_echo=True), 30)
            self.assertEqual("no_violation", result["status"], result)
            events = [[a["value"] for a in event["arguments"]] for event in result["echoEvents"]]
            self.assertEqual([[{"function": text}] for text in native[:6]], events[:6])
            self.assertEqual([[{"function": native[0]}], native[0]], events[6])

    def test_legacy(self):
        self.exercise("2021.01", "openscad")

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_RC1"), "requires OpenSCAD RC1")
    def test_rc1(self):
        self.exercise("2026.11-RC1", os.environ["USVM_TEST_OPENSCAD_RC1"])

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_DEV"), "requires OpenSCAD development")
    def test_dev(self):
        self.exercise("2026-dev", os.environ["USVM_TEST_OPENSCAD_DEV"])
