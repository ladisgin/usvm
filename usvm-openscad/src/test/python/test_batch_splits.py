"""Check batched loop range refinements through the installed CLI."""
import json
import math
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class BatchSplitsTest(unittest.TestCase):
    def analyze(self, *options, engine="ideal-csg-z"):
        with tempfile.TemporaryDirectory() as work:
            model = Path(work) / "model.scad"
            model.write_text("r=1;\nfor (k=[1:floor(r)]) cube([1,1,k]);")
            proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", str(model),
                                   "--geometry-engine", engine, "--geometry",
                                   '{"kind":"bounds","min":[null,null,0],"max":[null,null,3],"tolerance":0.001}',
                                   "--inputs", '{"r":{"real":[1,5]}}', "--trig-mode", "interval",
                                   "--interval-trace", "16", *options], text=True, capture_output=True, timeout=60)
            return proc.returncode, json.loads(proc.stdout)

    def test_every_plateau_is_rechecked_and_the_complete_cover_is_identical(self):
        code, original = self.analyze()
        self.assertEqual((code, original["status"]), (1, "ideal_mixed"), original)
        self.assertNotIn("batchSplits", original)
        self.assertEqual(original["analysis"]["metrics"]["boxesChecked"], 9)
        code, result = self.analyze("--batch-splits", "--interval-max-boxes", "6")
        self.assertEqual((code, result["status"]), (1, "ideal_mixed"), result)
        self.assertTrue(result["batchSplits"])
        analysis = result["analysis"]
        self.assertEqual(analysis["idealCoverage"], original["analysis"]["idealCoverage"])
        self.assertEqual(analysis["metrics"]["boxesChecked"], 6)
        self.assertEqual(analysis["metrics"]["pointsChecked"], 0)
        self.assertEqual(analysis["metrics"]["geometryEvaluations"], 0)
        transition = analysis["intervalTrace"][0]["intervalSplit"]
        self.assertEqual([transition["leftUpper"], *transition["additionalLeftUppers"]],
                         [math.nextafter(i, 0.) for i in range(2, 6)])

    def test_partial_cover_never_proves_a_result(self):
        code, report = self.analyze("--batch-splits", "--interval-max-boxes", "5")
        self.assertEqual((code, report["status"]), (3, "budget_exhausted"), report)
        cover = report["analysis"]["idealCoverage"]
        self.assertFalse(cover["complete"])
        self.assertTrue(cover["unresolved"])

    def test_cli_rejects_nonideal_execution(self):
        code, report = self.analyze("--batch-splits", engine="symbolic")
        self.assertEqual((code, report["status"]), (2, "error"), report)
