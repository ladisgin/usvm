"""Type-only observations must preserve evaluation and reject mixed results."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class IntervalTypeProbeTest(unittest.TestCase):
    def check(self, expression, status):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "test.scad"
            source.write_text("x=1;\n" + expression)
            proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", source,
                                   "--trig-mode", "interval", "--interval-max-boxes", "1",
                                   "--inputs", '{"x":{"real":[0.5,1]}}'],
                                  capture_output=True, text=True, timeout=60)
            self.assertEqual(status, json.loads(proc.stdout)["status"], (proc.stdout, proc.stderr))

    def test_local_lambda_reads_later_sibling(self):
        self.check("""
            module m(){
                f=function()g();
                g=function()assert(false)0;
                assert(is_undef(f()));
            }
            m();
        """, "confirmed")
        self.check("module m(x){f=function()g();g=function()x;assert(f()==x);} m(2);m(3);", "no_violation")

    def test_local_lambda_captures_an_activation(self):
        self.check("""
            a=42;
            module m(){
                f=let(t=1)function()a+t;
                before=f();
                a=2;
                $fn=3;
                function after()=f();
                assert(before==43 && after()==3);
            }
            m();
        """, "no_violation")
        self.check("""
            module m(a){f=function()a;before=f();a=2;assert(is_undef(before));}
            m(1);
        """, "confirmed")

    def test_uniform_types(self):
        self.check("""
            assert(is_string(str(x)) && is_string(chr(x)));
            assert(!is_list([0:x:2]) && !is_undef([0:x:2]));
            assert(is_num([x,2][x]) && !is_bool([1,2][x]));
            assert(is_undef([1,2][x+10]));
            assert(is_undef(missing(assert(false)1)));
        """, "no_violation")

    def test_nonuniform_types_and_side_effects(self):
        self.check("assert(is_num([1,undef][x]));", "confirmed")
        self.check("assert(!is_undef([1][x]));", "confirmed")
        self.check("a=is_string(str(assert(x<1) x));\nassert(a);", "confirmed")
