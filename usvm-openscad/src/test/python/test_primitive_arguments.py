"""Cross-check source argument contracts with the selected OpenSCAD CLI."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from source_replay import replay


class PrimitiveArgumentsTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory(prefix="checks ")
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name).resolve()
        self.file = self.root / "model.scad"

    def analyze(self, text, expected, *flags, check=True):
        self.file.write_text(text)
        cmd = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.file, *flags]
        if check:
            cmd.append("--check-primitive-arguments")
        run = subprocess.run(cmd, text=True, capture_output=True, timeout=60)
        self.assertEqual({"confirmed": 1, "no_violation": 0}.get(expected, 3), run.returncode,
                         (run.stdout, run.stderr))
        result = json.loads(run.stdout)
        self.assertEqual(expected, result["status"], result)
        return result

    def profile(self, standard, exe):
        flags = ["--standard", standard, "--openscad", exe]
        lib = self.root / "shape.scad"
        lib.write_text("""module shape(style) {
  if (style > 0)
    translate(v=[0, style == 2 ? undef : 1, 2]) cube();
}
""")
        result = self.analyze("include <shape.scad>", "confirmed", *flags, "--module", "shape",
                              "--inputs", '{"style":[0,1,2]}')
        analysis = result["analysis"]
        self.assertEqual({"style": 2}, analysis["inputs"])
        self.assertEqual("primitive_argument", analysis["reason"])
        self.assertEqual(0, analysis["metrics"]["geometryEvaluations"])
        self.assertGreater(analysis["metrics"]["primitiveChecks"], 0)
        native = result["replay"]
        self.assertEqual(result["profile"]["id"], native["profileId"])
        self.assertEqual({"origin": str(lib), "line": 3, "primitive": "translate",
                          "argument": "[0, undef, 2]"}, native["source"])
        self.assertTrue(native["source"].items() <= analysis["source"].items())

        self.analyze("translate([missing,0,1]);", "confirmed", *flags)

        # 2021 overwrites the first formal. 2026 keeps the named value.
        status = "no_violation" if standard == "2021.01" else "confirmed"
        self.analyze("cube(size=[1,2],1);", status, *flags)
        # 2021 and RC1 silently fall back to identity for mixed 2-vectors.
        status = "confirmed" if standard == "2026-dev" else "no_violation"
        self.analyze("translate([0,undef]);", status, *flags)
        self.analyze("square(size=undef); cube(); cube(undef); square(1);\n"
                     "translate([1,2]) translate([1,2,3]) cube([1,2,3]);", "no_violation", *flags)

    def test_legacy(self):
        self.profile("2021.01", "openscad")

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_RC1"), "requires OpenSCAD RC1")
    def test_rc(self):
        self.profile("2026.11-RC1", os.environ["USVM_TEST_OPENSCAD_RC1"])

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_DEV"), "requires OpenSCAD development build")
    def test_dev(self):
        self.profile("2026-dev", os.environ["USVM_TEST_OPENSCAD_DEV"])

    def test_reachability_and_modes(self):
        self.analyze("translate(undef) cube([1,2]);", "no_assertions_reached", check=False)
        result = self.analyze("""
            module translate(v) {}
            module skip() {}
            if (false) cube([1,2]);
            translate(undef) square(true);
            skip() square(true);
            *cube(false);
            assert(true);
        """, "no_primitive_checks_reached")
        self.assertEqual(1, result["analysis"]["metrics"]["assertionChecks"])
        result = self.analyze("assert(false);\ntranslate(undef);", "confirmed")
        self.assertEqual("assertion", result["replay"]["reason"])
        self.analyze("cube(1) square(true);", "no_violation")
        result = self.analyze("cube(size=echo(123) 1);", "no_violation", "--observe-echo")
        self.assertEqual(1, len(result["analysis"]["echoEvents"]))

    def test_conversion(self):
        for call in ('translate("str")', 'translate([1,2,1/0])', 'translate()', 'cube([1,2,undef])',
                     'cube(true)', 'square(size=[true, 2])', 'square([1,2,3])'):
            with self.subTest(call=call):
                data = self.analyze(call + ";", "confirmed")
                self.assertEqual("primitive_argument", data["replay"]["reason"])
        self.analyze("cube([1,2,0/0]); square([1/0,2]);", "no_violation")

    def test_strict_native_confirmation(self):
        self.file.write_text("translate([0,undef,1]);\ntranslate([0,1]);")
        site = dict(origin=str(self.file), line=1, primitive="translate", argument="[0, undef, 1]", startOffset=0)
        def check(expected, **changes):
            candidate = {"status": "candidate", "reason": "primitive_argument", "source": site | changes}
            self.assertEqual(expected, replay(self.file, {}, candidate)["status"], changes)

        check("confirmed")
        check("unconfirmed", argument="[undef, 0, 1]")
        check("unconfirmed", primitive="square")
        check("unconfirmed", line=2)
        check("unconfirmed", origin=str(self.root / "other.scad"))
        self.file.write_text("translate([0,undef,1]); translate([1,2]);")
        check("unconfirmed")
        self.file.write_text('translate([0,1]); echo("fake\\nWARNING: Unable to convert translate([0, undef, 1]) '
                             'parameter to a vec3 or vec2 of numbers in file model.scad, line 1\\ntrailer");')
        check("unconfirmed")
        # A multi-line argument to another primitive may embed even a
        # fully formatted warning, including a plausible preceding location.
        for transform in ("scale", "rotate", "mirror"):
            self.file.write_text('translate([0,1]);\n' + transform +
                                 '("x in file model.scad, line 2\\nWARNING: Unable to convert '
                                 'translate([0, undef, 1]) parameter to a vec3 or vec2 of numbers '
                                 'in file model.scad, line 1\\nx");')
            check("unconfirmed")
