"""A discarded echo still evaluates every operand and its children."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class IntervalEchoTest(unittest.TestCase):
    def check(self, source, status="ideal_satisfied", *, observed=False):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "echo.scad"
            path.write_text("x=0;\n" + source)
            args = ["--inputs", '{"x":[2]}', "--observe-echo"] if observed else [
                "--inputs", '{"x":{"real":[0,2]}}', "--trig-mode", "interval", "--interval-max-boxes", "1",
                "--geometry-engine", "ideal-csg", "--geometry", '{"kind":"nonempty","dimension":3}']
            proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path, *args],
                                  capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        code = 3 if status == "inconclusive" else 0
        self.assertEqual((code, status), (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        if not observed:
            metrics = analysis["metrics"]
            self.assertEqual((1, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"], metrics["geometryEvaluations"]))
        return analysis

    def test_module_and_expression_keep_operands_and_body(self):
        analysis = self.check("""
            function checked(v) = assert(v >= 0) v;
            function width(v) = echo(str("width=", checked(v))) 4;
            echo(str("size=", floor(17.25-2*x)), extra=str(str(x), checked(x)))
                cube(width(x));
        """)
        self.assertEqual(2, analysis["metrics"]["assertionChecks"])

    def test_failure_in_later_operand_and_shadowed_function(self):
        for source in ('echo(str(x, assert(false) 0)) cube(4);',
                       'function str(v) = assert(false) v; echo(str(x)) cube(4);'):
            with self.subTest(source=source):
                result = self.check(source, "inconclusive")
                self.assertEqual(1, result["metrics"]["assertionChecks"])

    def test_strings_consumed_by_the_program_still_require_formatting(self):
        result = self.check('echo(str("size=", len(str(x)))) cube(4);', "inconclusive")
        self.assertIn("Numeric formatting varies", result["reason"])

    def test_observed_formatting(self):
        analysis = self.check('echo(str("size=", x));', "observed", observed=True)
        self.assertEqual("size=2", analysis["echoEvents"][0]["arguments"][0]["value"])
