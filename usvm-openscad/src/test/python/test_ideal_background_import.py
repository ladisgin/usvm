"""A missing import under % is deferred until the ideal CSG root is known."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from peg_machine import compile_source
from source_series import SourceSnapshot


VOLUME = dict(kind="nonempty", dimension=3)
BOX = dict(kind="contains_box", min=[.1, .1, 1.2], max=[.2, .2, 1.3])
IMPORT = 'import("missing.stl");'
YES, NO, UNKNOWN = (0, "ideal_satisfied"), (1, "ideal_violated"), (3, "inconclusive")


class IdealBackgroundImportTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path = Path(folder.name) / "body.scad"

    def analyze(self, body, expected, query=VOLUME, *, continuous=False, flags=()):
        self.path.write_text("t=1;\n" + body)
        inputs = {"t": {"real": [0, 3]}} if continuous else {}
        if continuous:
            flags = (*flags, "--trig-mode", "interval", "--interval-max-boxes", "3")
        result = subprocess.run([
            os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.path, "--standard", "2021.01",
            "--geometry-engine", "ideal-csg", "--inputs", json.dumps(inputs), "--geometry", json.dumps(query),
            *flags,
        ], capture_output=True, text=True, timeout=60)
        report = json.loads(result.stdout)
        self.assertEqual(expected, (result.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        self.assertEqual(0, analysis["metrics"]["geometryEvaluations"])
        if continuous:
            self.assertEqual(0, analysis["metrics"]["pointsChecked"])
        return analysis

    def test_background_can_neither_fill_nor_cut(self):
        body = "difference(){cube(2); %translate([1,0,0]) " + IMPORT + "}"
        for continuous in (False, True):
            result = self.analyze(body, YES, BOX, continuous=continuous)
            error, = result["deferredImports"]
            self.assertEqual(2, error["source"]["line"])
            self.assertIn("missing.stl", error["reason"])
        self.analyze("%" + IMPORT, UNKNOWN)
        self.analyze("difference(){%" + IMPORT + "cube(2);}", UNKNOWN)
        self.analyze("cube(1); %" + IMPORT, NO, BOX)

    def test_selected_root_can_escape_a_background_group(self):
        active = self.analyze(IMPORT, UNKNOWN)
        self.assertEqual(active["reason"], active["deferredImports"][0]["reason"])
        for wrapper in ("!translate([1,0,0])", "!", "!union()"):
            body = "cube(2); %translate([0,0,0]) " + wrapper + "\n" + IMPORT
            result = self.analyze(body, UNKNOWN)
            self.assertEqual(active["reason"], result["reason"])
            self.assertEqual(3, result["source"]["line"])
            self.assertNotIn("idealCsg", result)
        self.analyze("!cube(2); %translate([0,0,0]) !" + IMPORT, YES, BOX)

    def test_background_is_dynamic_and_does_not_hide_the_next_call(self):
        # This comprehension is large enough for finite module reuse.
        module = "module part() { cube(max([for(i=[0:8191]) (i+1)*2/(i+1)])); " + IMPORT + " }\n"
        flags = ("--reclaim-call-nodes", "--max-nodes", "350000")
        result = self.analyze(module + "%part(); %part(); cube(1);", YES, flags=flags)
        self.assertGreater(result["metrics"]["reusedModuleCalls"], 0)
        self.assertEqual(1, len(result["deferredImports"]))
        # Only the active call contributes a known cube covering BOX.
        result = self.analyze(module + "%part(); part(); cube(1);", YES, BOX, flags=flags)
        self.assertEqual(2, result["deferredImports"][0]["source"]["line"])
        self.analyze(module + "%part(); %part(); cube(1);", NO, BOX, flags=flags)
        fail = self.analyze("%cube(); color([1,1,1,0]) " + IMPORT, UNKNOWN)
        self.assertIn("missing.stl", fail["reason"])
        self.assertEqual(fail["source"], fail["deferredImports"][0]["source"])

    def test_conditions_echo_and_assertions_are_still_evaluated(self):
        body = 'cube(2); %translate([1,0,0]) { ' + IMPORT + ' echo(123); assert(false); }'
        result = self.analyze(body, UNKNOWN, flags=("--observe-echo",))
        self.assertEqual("assertion", result["reason"])
        self.assertEqual(1, result["metrics"]["assertionChecks"])
        self.assertEqual(1, len(result["echoEvents"]))
        self.assertIn("missing.stl", result["deferredImports"][0]["reason"])
        for source in ("if(false) %" + IMPORT, '%if(false) ' + IMPORT):
            self.assertNotIn("deferredImports", self.analyze(source + " cube();", YES))
        (self.path.parent / "part.stl").write_bytes(b"solid test\nendsolid test\n")
        body = '%import(t==1 ? "part.stl" : "missing.stl"); cube();'
        self.assertNotIn("deferredImports", self.analyze(body, YES))
        self.assertIn("deferredImports", self.analyze(body.replace("t==1", "t==2"), YES))

    def test_only_missing_imports_in_ideal_geometry_can_be_deferred(self):
        for source in ('%import("no.bad");', '%surface("no.dat");', '%import("empty.stl");'):
            self.path.with_name("empty.stl").touch()
            result = self.analyze("cube(2);" + source, UNKNOWN)
            self.assertNotIn("deferredImports", result)
        self.path.write_text("cube(2); %" + IMPORT)
        ordinary = compile_source(self.path, {}, geometry=VOLUME)
        self.assertNotIn("missing_import", json.dumps(ordinary))
        snap = SourceSnapshot()
        compile_source(self.path, {}, geometry=VOLUME, ideal_csg=True, snapshot=snap)
        snap.check()
        self.path.with_name("missing.stl").write_bytes(b"new")
        with self.assertRaisesRegex(ValueError, "resolution changed"):
            snap.check()

    def test_an_independent_moving_body_can_need_different_witnesses(self):
        hidden = "mirror([0,0,0]) cube(1);"
        result = self.analyze(hidden + "translate([t,0,0]) cube(2);", YES, continuous=True)
        self.assertEqual(3, result["metrics"]["boxesChecked"])
        left, right = result["idealCoverage"]["leaves"]
        for leaf in (left, right):
            lo, hi = leaf["inputs"]["t"]
            box = leaf["idealCsg"]["witnessBox"]
            self.assertTrue(hi < box["min"][0] < box["max"][0] < lo + 2)
        for opaque in ("mirror([0,0,0]) cube(t+1);", "translate([t,0,0]) " + hidden,
                       "translate([t,0,0]) union() {" + hidden * 2 + "}"):
            unknown = self.analyze(opaque, UNKNOWN, continuous=True)
            self.assertEqual("Ideal volume: possibly zero mirror normal", unknown["reason"])
            self.assertEqual(1, unknown["metrics"]["boxesChecked"])

    def test_active_missing_operand_does_not_stop_a_moving_sibling(self):
        body = IMPORT + "translate([t,0,0]) cube(2);"
        result = self.analyze(body, YES, continuous=True)
        self.assertEqual(3, result["metrics"]["boxesChecked"])
        self.assertEqual(1, len(result["deferredImports"]))
        for leaf in result["idealCoverage"]["leaves"]:
            lo, hi = leaf["inputs"]["t"]
            box = leaf["idealCsg"]["witnessBox"]
            self.assertTrue(hi < box["min"][0] < box["max"][0] < lo + 2)

    def test_moving_only_an_opaque_operand_does_not_spend_the_split_budget(self):
        for body in ("translate([t,0,0]) " + IMPORT,
                     "translate([t,0,0]) union(){" + IMPORT * 2 + "}",
                     "scale([0,1,1]) union(){ cube(t+1);" + IMPORT + "}",
                     "difference(){cube(t+1);" + IMPORT + "}"):
            with self.subTest(body=body):
                result = self.analyze(body, UNKNOWN, continuous=True)
                self.assertIn("missing.stl", result["reason"])
                self.assertEqual(1, result["metrics"]["boxesChecked"])

    def test_explicit_zero_mirror_and_mixed_cylinder_arguments(self):
        hidden = "mirror([0,0,0]) cube(2);"
        self.analyze(hidden, UNKNOWN)
        self.analyze("difference(){cube(2);" + hidden + "}", UNKNOWN, BOX)
        self.analyze(hidden + "cube(2);", YES, BOX)
        self.analyze("cylinder(d=7/cos(30), 1.5, $fn=6);", YES, BOX)
        self.analyze("cylinder(d=7/cos(30), 1, $fn=6);", NO, BOX)
        self.analyze("cylinder(center=true, 4, r=2);", YES, BOX)
        for args in ("h=1,2,d=4", "d=2,1,h=4", "d=4,1,2"):
            self.analyze("cylinder(" + args + ");", UNKNOWN, BOX)
