"""Singleton call reclamation must preserve the observation and live closure handles."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class CallReclaimTest(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory(prefix="call reclaim ")
        self.addCleanup(workspace.cleanup)
        self.source = Path(workspace.name) / "probe.scad"

    def analyze(self, code, status, *flags, inputs='{"base":[7]}'):
        proc = subprocess.run(
            [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.source,
             "--inputs", inputs, "--observe-echo", *flags],
            capture_output=True, text=True, timeout=90,
        )
        self.assertEqual(proc.returncode, code, (proc.stdout, proc.stderr))
        report = json.loads(proc.stdout)
        self.assertEqual(report["status"], status, report)
        return report

    def test_reclaims_numeric_and_boolean_call_temporaries(self):
        self.source.write_text("""
base=0;
function top(n)=max([for(i=[0:511]) n*1000+i]);
function valid(n)=min([for(i=[0:511]) n*1000-i])==n*1000-511;
echo([for(j=[0:15]) [top(base+j), valid(base+j)]]);
""")
        tight = ("--max-nodes", "3000")
        exhausted = self.analyze(3, "budget_exhausted", *tight)
        self.assertIn("3000 nodes", exhausted["analysis"]["reason"])
        reference = self.analyze(0, "observed", "--max-nodes", "100000")["analysis"]
        actual = self.analyze(0, "observed", *tight, "--reclaim-call-nodes")["analysis"]
        self.assertEqual(actual["echoEvents"], reference["echoEvents"])
        self.assertEqual(actual["echoEvents"][0]["arguments"][0]["value"],
                         [[n * 1000 + 511, True] for n in range(7, 23)])
        metrics = actual["metrics"]
        self.assertEqual(metrics["steps"], reference["metrics"]["steps"])
        self.assertGreater(metrics["reclaimedNodes"], 3000)
        self.assertLessEqual(metrics["peakDiagramNodes"], 3000)
        self.assertGreaterEqual(metrics["peakDiagramNodes"], metrics["diagramNodes"])

    def test_returned_closures_keep_their_own_captured_values(self):
        self.source.write_text("""
base=0;
function make(n)=let(v=max([for(i=[0:511]) n*1000+i])) function(x) v+x;
function noise(n)=min([for(i=[0:511]) n*2000-i]);
function exercise(n)=let(a=make(n), b=[make(n+1)], z=noise(n)) [a(1),b[0](2),z,a(3)];
echo(exercise(base));
""")
        actual = self.analyze(0, "observed", "--reclaim-call-nodes")["analysis"]
        self.assertEqual(actual["echoEvents"][0]["arguments"][0]["value"], [7512, 8513, 13489, 7514])
        self.assertGreater(actual["metrics"]["reclaimedNodes"], 0)

    def test_rejects_multiple_configurations(self):
        self.source.write_text("base=0; echo(base);")
        report = self.analyze(2, "error", "--reclaim-call-nodes", inputs='{"base":[7,8]}')
        self.assertIn("--reclaim-call-nodes", report["reason"])
