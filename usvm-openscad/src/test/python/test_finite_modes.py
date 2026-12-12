"""Check finite search options through source compilation and native replay."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class FiniteModesTest(unittest.TestCase):
    def analyze(self, source, *flags):
        with tempfile.TemporaryDirectory() as work:
            model = Path(work) / "test.scad"
            model.write_text(source)
            proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", model,
                                   "--inputs", '{"x":[0,1,2]}', *flags],
                                  text=True, capture_output=True, timeout=60)
            return proc.returncode, json.loads(proc.stdout)

    def test_literal_selection_and_closure(self):
        code, result = self.analyze(
            "x=1; f=function(n) n ? 5 : 2; assert(f(x) == 5);",
            "--share-bindings", "--merge-literal-if")
        self.assertEqual((1, "confirmed"), (code, result["status"]), result)
        self.assertEqual(0, result["analysis"]["metrics"]["forks"])
        self.assertEqual({"x": 0}, result["analysis"]["inputs"])

    def test_smaller_branch_is_checked_before_other_failures(self):
        source = "x=1; if(x==0) assert(false);\nelse assert(false);"
        for flags, witness in [([], 1), (["--small-branch-first"], 0)]:
            code, result = self.analyze(source, *flags)
            self.assertEqual((1, "confirmed"), (code, result["status"]), result)
            self.assertEqual({"x": witness}, result["analysis"]["inputs"])

    def test_ambiguous_assertion_line_stays_unconfirmed(self):
        source = "x=1; if(x==0) assert(false); else assert(false);"
        code, result = self.analyze(source, "--small-branch-first")
        self.assertEqual((3, "unconfirmed"), (code, result["status"]), result)
        self.assertEqual({"x": 0}, result["analysis"]["inputs"])
        self.assertEqual("unconfirmed", result["replay"]["status"])

    def test_only_failing_site_on_line(self):
        code, result = self.analyze("x=1; assert(true); assert(x<2); assert(/*always*/true);")
        self.assertEqual((1, "confirmed"), (code, result["status"]), result)
        self.assertEqual({"x": 2}, result["analysis"]["inputs"])
        code, result = self.analyze("x=1; assert(true && x<2); assert(x>0);")
        self.assertEqual((3, "unconfirmed"), (code, result["status"]), result)

    def test_modes_reject_echo_observation(self):
        for flag in ("--merge-literal-if", "--small-branch-first"):
            code, result = self.analyze("x=1; echo(x);", flag, "--observe-echo")
            self.assertEqual((2, "error"), (code, result["status"]))
            self.assertIn(flag, result["reason"])
