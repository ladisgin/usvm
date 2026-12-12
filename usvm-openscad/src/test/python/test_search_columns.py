"""Exercise the full set of possible search columns on each target profile."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class SearchColumnsTest(unittest.TestCase):
    def exercise(self, standard, exe):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "table.scad"
            legacy = standard == "2021.01"
            expressions = (
                ("search([5],[[5,5],[6,6]],1,x)==[0]", [-0.9, 1.5], False),
                ("search([5],[[5,0,5]],1,x)==[0]", [0, 2.5], True),
                ("search([x],[[x,x]],1,x)==[0]", [0, 1.5], False),
                ("search([5],[[5,5],[0,5]],0,x)==[[0]]", [0, 1.5], True),
                ('search("5tu[",[[5,5],[true,true],[undef,undef],[[1],[1]]],1,x)==[]', [0, 1.5], legacy),
                ('search("5",[[5,5]],1,x)==[0]', [0, 1.5], not legacy),
            )
            for expr, span, failure in expressions:
                source.write_text("function check(x)=" + expr + ";\n", encoding="utf-8")
                for theory in ("interval", "taylor"):
                    with self.subTest(standard=standard, theory=theory, expr=expr):
                        cmd = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", source,
                               "--standard", standard, "--openscad", exe, "--contract", "check",
                               "--trig-mode", theory, "--interval-max-boxes", "1",
                               "--inputs", json.dumps({"x": {"real": span}})]
                        result = subprocess.run(cmd, capture_output=True, text=True, timeout=90)
                        self.assertEqual(int(failure), result.returncode, (result.stdout, result.stderr))
                        row = json.loads(result.stdout)
                        self.assertEqual("confirmed" if failure else "no_violation", row["status"], row)
                        metrics = row["analysis"]["metrics"]
                        self.assertEqual(1, metrics["boxesChecked"])
                        if failure:
                            self.assertEqual("confirmed", row["replay"]["status"])
                        else:
                            self.assertEqual(0, metrics["pointsChecked"])

    def test_legacy(self):
        self.exercise("2021.01", "openscad")

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_RC1"), "requires OpenSCAD release candidate")
    def test_rc1(self):
        self.exercise("2026.11-RC1", os.environ["USVM_TEST_OPENSCAD_RC1"])

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_DEV"), "requires OpenSCAD development build")
    def test_dev(self):
        self.exercise("2026-dev", os.environ["USVM_TEST_OPENSCAD_DEV"])
