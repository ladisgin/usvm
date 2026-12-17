"""Selected operations must be reached symbolically and witnessed natively."""
import json
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest

from source_replay import replay


class OperandTests(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.source = Path(tmp.name).resolve() / "example.scad"

    def analyze(self, program, category, status, *extra):
        self.source.write_text(program)
        cmd = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.source, *extra]
        if category:
            cmd.extend(["--check-operands", category])
        proc = subprocess.run(cmd, text=True, capture_output=True, timeout=90)
        self.assertEqual({"confirmed": 1, "no_violation": 0}.get(status, 3),
                         proc.returncode, (proc.stdout, proc.stderr))
        result = json.loads(proc.stdout)
        self.assertEqual(status, result["status"], result)
        return result

    def check_profile(self, *profile):
        data = self.analyze('p=1;\ns=len(p==2 ? undef : [p]);', "len", "confirmed",
                            "--inputs", '{"p":[1,2]}', *profile)
        a, native = data["analysis"], data["replay"]
        self.assertEqual("operand_warning", a["reason"])
        self.assertEqual({"p": 2}, a["inputs"])
        self.assertEqual("line", native["precision"])
        self.assertEqual((2, "len"), (native["source"]["line"], native["source"]["operator"]))
        self.assertEqual(["undefined"], a["source"]["operandTypes"])
        self.assertEqual(0, a["metrics"]["geometryEvaluations"])
        data = self.analyze("function f(x) = 1 / (x ? undef : 1);", "arithmetic", "confirmed",
                            "--function", "f", "--inputs", '{"x":[false,true]}', *profile)
        self.assertEqual(["number", "undefined"], data["replay"]["source"]["operandTypes"])
        self.assertIs(data["analysis"]["inputs"]["x"], True)

    def test_legacy(self):
        self.check_profile()

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_RC1"), "requires RC1")
    def test_rc(self):
        self.check_profile("--standard", "2026.11-RC1", "--openscad", os.environ["USVM_TEST_OPENSCAD_RC1"])

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_DEV"), "requires 2026-dev")
    def test_dev(self):
        self.check_profile("--standard", "2026-dev", "--openscad", os.environ["USVM_TEST_OPENSCAD_DEV"])

    def test_reachability(self):
        self.analyze("x=len(undef);", None, "no_assertions_reached")
        self.analyze("function len(a)=5; x=len(2);", "len", "no_operand_checks_reached")
        self.analyze("a=false && len(undef); b=undef==undef;", "all", "no_operand_checks_reached")
        self.analyze("if (false) cube(undef+3);", "all", "no_operand_checks_reached")
        data = self.analyze("a=1+2; b=len([3]); c=0<2; assert(b==1);", "all", "no_violation")
        self.assertEqual(3, data["analysis"]["metrics"]["operandChecks"])
        self.assertEqual(1, data["analysis"]["metrics"]["assertionChecks"])
        self.analyze("x=undef>2;", "ordering", "confirmed")
        self.analyze("x=len(0);", "len", "confirmed")
        data = self.analyze("module t(a){} t(b=3); cube(len(undef));", "len", "confirmed")
        self.assertEqual(1, data["replay"]["source"]["line"])

    def test_preserves_operand_effects_and_assertions(self):
        data = self.analyze("x=len(echo(2) [1,2]); y=x+3;", "all", "no_violation", "--observe-echo")
        self.assertEqual(1, len(data["analysis"]["echoEvents"]))
        data = self.analyze("x=len(assert(false) 1);", "all", "confirmed")
        self.assertEqual("assertion", data["analysis"]["reason"])
        self.assertNotIn("operandChecks", data["analysis"]["metrics"])
        self.analyze('a=undef+2; b=len([]);', "len", "no_violation")

    def test_shape_only_length(self):
        prefix = "x=len(rands(0,1,2)); y=len([for (i=[1:200000]) i]); assert(x==2 && y==200000);"
        data = self.analyze(prefix, "len", "no_violation")
        self.assertEqual(2, data["analysis"]["metrics"]["operandChecks"])
        data = self.analyze(prefix + "\nz=len(undef);", "len", "confirmed")
        self.assertEqual(2, data["replay"]["source"]["line"])

    def test_native_warning_scope(self):
        self.source.write_text("x=undef+2;\ny=len(2);")
        site = dict(origin=str(self.source), line=1, operator="+", operandTypes=["undefined", "number"])

        def check(status, **fields):
            a = dict(status="candidate", reason="operand_warning", source=site | fields)
            self.assertEqual(status, replay(self.source, {}, a)["status"], fields)

        check("confirmed")
        check("unconfirmed", line=2)
        check("unconfirmed", operator="-")
        check("unconfirmed", operandTypes=["number", "undefined"])
        self.source.write_text('x=1+2; rotate("text in file example.scad, line 1\\nWARNING: undefined '
                               'operation (undefined + number) in file example.scad, line 1\\nend");')
        check("unconfirmed")
