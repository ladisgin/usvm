"""Source-level regression tests for platform math, unsigned search and preset replay."""
import json
import math
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class ScalarPrecisionTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.model = Path(tmp.name) / "case.scad"
        self.exe = "openscad"
        self.flags = []

    def analyze(self, source, status, *args):
        self.model.write_text(source)
        proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.model, *self.flags, *args],
                              timeout=90, capture_output=True, text=True)
        self.assertEqual({"confirmed": 1, "no_violation": 0, "unsupported": 3}[status],
                         proc.returncode, (proc.stdout, proc.stderr))
        report = json.loads(proc.stdout)
        self.assertEqual(status, report["status"], report)
        return report

    def native(self, expression, *args):
        self.model.write_text(f"echo({expression});")
        out = self.model.with_suffix(".echo")
        subprocess.run([self.exe, "-o", out, *args, self.model], check=True, timeout=30)
        return json.loads(out.read_text().strip().removeprefix("ECHO: "))

    def test_platform_math_and_special_cases(self):
        expr = ("[floor(log(3,3^5)), ceil(exp(ln(3))), floor(pow(5,1/3)^3), "
                "floor(tan(33)*tan(57)), floor(log(10^29)), round(log(3,3^5)), "
                "pow(-2,3), !is_num(pow(-2,0.5)), pow(1,0/0), pow(-1,1/0), "
                "1/pow(-0,3)<0, pow(-0,-3)<0, exp(1000)==1/0, ln(-0)==-1/0, "
                "!is_num(ln(-1)), tan(45), tan(90)==1/0, 1/tan(180)<0]")
        expected = json.dumps(self.native(expr))
        self.analyze(f"assert({expr}=={expected});", "no_violation")
        self.analyze(f"assert({expr}!={expected});", "confirmed")

    def test_native_sign_and_round_at_binary64_transitions(self):
        edges = [-1.5, -0.5, 0.5, 1.5, -2.0**52, 2.0**52]
        values = [value for x in edges for value in (math.nextafter(x, -math.inf), x, math.nextafter(x, math.inf))]
        # Echo prints only six significant digits. Compare to the input
        # inside OpenSCAD and expose the sign of zero through a reciprocal.
        data = json.dumps(values)[:-1] + ",-pow(2,-1074),-0.0,0.0,pow(2,-1074)]"
        expr = f"[for(x={data}) [sign(x),round(x)<x,round(x)==x,1/round(x)<0,1/sign(x)<0]]"
        expected = self.native(expr)
        self.assertEqual([[-1, True, True], [0, True, False], [0, False, False], [1, False, False]],
                         [[s, rneg, sneg] for s, _, _, rneg, sneg in expected[-4:]])
        self.analyze(f"assert({expr}=={json.dumps(expected)});", "no_violation")

    def test_search_column(self):
        probe = "search([5],[[5,1],[6,5]],1,i)"
        expr = f"[for(i=[-2,-1.5,-0.5,0,0.9,1,1.9,2,4294967295,4294967296,4294967297,1e100]) {probe}]"
        expected = self.native(expr)
        if expected[0] != [0] or expected[-2] != [[]]:
            self.analyze(f"assert({expr}=={json.dumps(expected)});", "unsupported")
            return
        self.analyze(f"assert({expr}=={json.dumps(expected)} && is_undef([1,2][-1]));", "no_violation")
        for mode in ("interval", "taylor"):
            args = ("--inputs", '{"i":{"real":[-2.1,0.9]}}', "--trig-mode", mode, "--interval-max-boxes", "1")
            report = self.analyze(f"i=0; assert({probe}==[0]);", "no_violation", *args)
            self.assertEqual(1, report["analysis"]["metrics"]["boxesChecked"])
            self.assertNotIn("replay", report)
            self.analyze(f"i=0; assert({probe}==[[]]);", "confirmed", *args)

    def test_fractional_angles_compare_before_echo_rounding(self):
        values = [-59.4411983064133] + [i / 10 for i in range(1, 900)]
        expr = (f"[for(x={json.dumps(values)}) [atan(tan(x))==x,atan2(tan(x),1)==x,"
                "asin(sin(x))==x,acos(cos(x))==x]]")
        expected = self.native(expr)
        self.analyze(f"assert({expr}=={json.dumps(expected)});", "no_violation", "--max-steps", "5000000")

    def preset(self, **values):
        file = self.model.with_suffix(".json")
        file.write_text(json.dumps({"fileFormatVersion": "1", "parameterSets": {"P": values}}))
        return "-p", file, "-P", "P"

    def test_legacy_preset_uses_empty_context_and_type(self):
        source = ('x=1+2;\ny=x+1;\ns=("3");\nv=[1,2,3,4,5];\nb=(1==2);\n'
                  'assert([x,y,s,v,b]!=[5,6,"4",[8,7,6,5,4],true]);')
        args = self.preset(x="5", y="10", s="4", v="[8,7,6,5,4]", b=1, missing="1")
        report = self.analyze(source, "confirmed", *args)
        self.assertEqual(["missing", "y"], report["customizer"]["ignored"])
        self.assertEqual({"x": [5], "s": ["4"], "v": [[8,7,6,5,4]], "b": [True]}, report["inputDomains"])

    def test_preset_and_explicit_overrides(self):
        args = self.preset(x="5", y="7", z="9")
        before = args[1].read_bytes()
        (self.model.parent / "lib.scad").write_text("x=9; function read()=[x,is_undef(y)];")
        source = "x=1+2;\ny=(3);\nz=/*comment*/2;\n"
        for standard, var in (("2021.01", None), ("2026.11-RC1", "USVM_TEST_OPENSCAD_RC1"),
                              ("2026-dev", "USVM_TEST_OPENSCAD_DEV")):
            if var and var not in os.environ:
                continue
            self.flags = ["--standard", standard, "--openscad", os.environ[var]] if var else []
            x = 3 if var else 5
            library = "use <lib.scad>\nx=1;\ny=1;\n"
            self.analyze(library + "assert(read()!=[9,true]);", "confirmed", *args)
            self.analyze(library + "assert(read()!=[4,true]);", "confirmed", *args, "--inputs", '{"x":[4]}')
            self.analyze(source + f"assert([x,y,z]==[{x},7,9]);", "no_violation", *args)
            self.analyze(source + f"assert([x,y,z]!=[{x},7,9]);", "confirmed", *args)
            overrides = (*args, "--inputs", '{"x":[4]}')
            report = self.analyze(source + "assert([x,y,z]!=[4,7,9]);", "confirmed", *overrides)
            self.assertEqual(["x"], report["customizer"]["overrides"])
            query = json.dumps({"kind": "bounds", "min": [0,0,0], "max": [5,7,9], "tolerance": 0.001})
            for engine in ("native", "symbolic", "hybrid"):
                report = self.analyze(source + "cube([x,y,z]);", "confirmed", *overrides,
                                      "--geometry", query, "--geometry-engine", engine)
                self.assertEqual([4,7,9], report.get("replay", report)["observation"]["max"])
            self.assertEqual(before, args[1].read_bytes())

    def test_numeric_negative_zero_in_preset(self):
        args = self.preset()
        args[1].write_text('{"fileFormatVersion":"1","parameterSets":{"P":{"x":-0,"y":1}}}')
        source = "x=1;\ny=1;\nassert(1/x>0);"
        for standard, var in (("2021.01", None), ("2026.11-RC1", "USVM_TEST_OPENSCAD_RC1"),
                              ("2026-dev", "USVM_TEST_OPENSCAD_DEV")):
            if var and var not in os.environ:
                continue
            self.flags = ["--standard", standard, "--openscad", os.environ[var]] if var else []
            self.analyze(source, "confirmed", *args)
            self.analyze(source, "confirmed", *args, "--inputs", '{"y":[2]}')

    def test_modern_preset_literal_expressions_and_vector_format(self):
        source = ("x=-(2);\ny=- -1;\nv=[(0x1),(-2)];\na=[1,2];\nb=[1,2];\nc=-(1+2);\n"
                  "assert([x,y,v,a,b,c]!=[6,6,[5,6],[1,2],[1,2],-3]);")
        args = self.preset(x="6", y="6", v="[5,6]", a=[5,6], b="[5,6,]", c="6")
        for standard, var in (("2026.11-RC1", "USVM_TEST_OPENSCAD_RC1"), ("2026-dev", "USVM_TEST_OPENSCAD_DEV")):
            if var in os.environ:
                self.flags = ["--standard", standard, "--openscad", os.environ[var]]
                report = self.analyze(source, "confirmed", *args)
                self.assertEqual({"x": [6], "y": [6], "v": [[5,6]]}, report["inputDomains"])
                self.assertEqual(["a", "b", "c"], report["customizer"]["ignored"])
