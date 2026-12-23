"""An installed legacy source analysis must confirm its default face."""
from hashlib import sha256
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

import ideal_font


LABEL = 'text("PIKA V0.03", size=4, halign="center", valign="center", $fn=16);'
BODY = "translate([0,0,-.3]) linear_extrude(.6) " + LABEL
VOLUME = dict(kind="nonempty", dimension=3)
YES, NO, UNKNOWN = (0, "ideal_satisfied"), (1, "ideal_violated"), (3, "inconclusive")


@unittest.skipUnless(sys.platform == "darwin", "Measured Darwin OpenSCAD 2021.01")
class IdealTextTest(unittest.TestCase):
    def setUp(self):
        exe = shutil.which("openscad")
        if not exe or sha256(Path(exe).read_bytes()).hexdigest() != ideal_font.LAUNCHER:
            self.skipTest("Requires the measured OpenSCAD launcher")
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.font = (Path(exe).resolve().parent.parent / "Applications/OpenSCAD.app/Contents/Resources"
                     / "fonts/Liberation-2.00.1/ttf/LiberationSans-Regular.ttf")
        self.env = {k: v for k, v in os.environ.items() if not k.startswith(ideal_font.OVERRIDES)}
        self.env["HOME"] = tmp.name

    def check(self, expected, body=BODY, prop=VOLUME, *, domain=None, **env):
        src = self.root / "label.scad"
        src.write_text("t=4;\n" + body)
        inputs = {"t": {"real": domain}} if domain else {}
        flags = ["--trig-mode", "interval", "--interval-max-boxes", "1", "--ideal-resolution", "2"] if domain else []
        cmd = [self.env["USVM_OPENSCAD_TEST_CLI"], "analyze", src, "--standard", "2021.01",
               "--geometry-engine", "ideal-csg", "--geometry", json.dumps(prop), "--inputs", json.dumps(inputs), *flags]
        process = subprocess.run(cmd, capture_output=True, text=True, timeout=60, env=dict(self.env, **env))
        report = json.loads(process.stdout)
        self.assertEqual(expected, (process.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        self.assertEqual(0, analysis["metrics"]["geometryEvaluations"])
        if domain:
            self.assertEqual(0, analysis["metrics"]["pointsChecked"])
            self.assertTrue(analysis["idealCoverage"]["complete"])
            leaf, = analysis["idealCoverage"]["leaves"]
            self.assertEqual(domain, leaf["inputs"]["t"])
            return leaf["idealCsg"]
        return analysis["idealCsg"]

    def test_default_face_and_both_polarities(self):
        first = self.check(YES)
        second = self.check(NO, prop=dict(VOLUME, kind="empty"))
        self.assertEqual(ideal_font.FACE, first["fontSha256"])
        self.assertEqual(first["witnessBox"], second["witnessBox"])
        for a, b, lo, hi in zip(first["witnessBox"]["min"], first["witnessBox"]["max"],
                               [-9.7432965625, -1.8675, -.3], [-9.2252165625, 1.95442, .3]):
            self.assertTrue(lo < a < b < hi)

    def test_source_font_bindings_and_overrides_disable_the_certificate(self):
        shutil.copyfile(self.font, self.root / "other.ttf")
        for body in ('use <other.ttf>\n' + BODY, BODY.replace("size=4", 'font="Arial",size=4')):
            self.assertNotIn("witnessBox", self.check(UNKNOWN, body))
        self.assertNotIn("fontSha256", self.check(UNKNOWN, OPENSCAD_FONT_PATH=str(self.root)))

    def test_sweep_boolean_and_variable_size(self):
        prop = dict(kind="contains_box", min=[.75, .8, .2], max=[.90, 1.2, .6])
        body = 'linear_extrude(1) text("I",size=t);'
        self.assertEqual(ideal_font.FACE, self.check(YES, body, prop, domain=[4, 5])["fontSha256"])
        self.check(NO, 'difference() { cube(10); ' + body + ' }', dict(prop, kind="intersects_box"))
        self.check(YES, 'intersection() { cube(10); ' + body + ' }', prop)
        for attr in ("twist=45", "scale=.5"):
            self.check(UNKNOWN, body.replace("(1)", "(height=1," + attr + ")"))
