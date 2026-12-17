"""Translation-unit parsing, physical locations and native confirmation."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from peg_machine import SourceProject, compile_source, discover


class IncludeFragmentsTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="SCAD fragment ")
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()

    def write(self, path, text):
        file = self.root / path
        file.parent.mkdir(exist_ok=True, parents=True)
        file.write_text(text, encoding="utf-8")
        return file

    def analyze(self, source, *options, status="confirmed"):
        run = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", source, *options],
                             cwd=self.root, text=True, capture_output=True, timeout=90)
        self.assertEqual({"confirmed": 1, "no_assertions_reached": 3, "unconfirmed": 3}.get(status, 0), run.returncode, (run.stdout, run.stderr))
        report = json.loads(run.stdout)
        self.assertEqual(status, report["status"], report)
        if status == "confirmed":
            self.assertEqual("confirmed", report["replay"]["status"])
        return report

    def test_prefix_binds_to_caller_geometry(self):
        self.write("prefix.scad", "translate([1,0,0])// no final LF")
        root = self.write("root.scad", "include <prefix.scad>\nassert(true) cube();")
        bounds = {"kind": "bounds", "min": [1,0,0], "max": [2,1,1], "tolerance": 0.0001}
        self.analyze(root, "--geometry", json.dumps(bounds), status="no_violation")
        self.analyze(root, "--diagnose-use-errors", status="no_violation")
        bounds["min"][0] = 0
        self.analyze(root, "--geometry", json.dumps(bounds))

    def test_guard_and_modifiers_reach_physical_assertion(self):
        root = self.write("root.scad", 'p=0; include <pre.scad>\n  assert(false, str("value=",p));')
        for prefix in ("*", "if(false)"):
            self.write("pre.scad", prefix)
            self.analyze(root, status="no_assertions_reached")
        self.write("pre.scad", "if(p>0)")
        result = self.analyze(root, "--inputs", '{"p":[0,2]}')
        self.assertEqual({"p": 2}, result["analysis"]["inputs"])
        pos = result["analysis"]["source"]
        self.assertEqual((str(root), 2, 3), (pos["origin"], pos["line"], pos["column"]))
        self.assertEqual(root.read_text().index("assert"), pos["startOffset"])
        self.assertEqual('str("value=",p)', pos["messageExpression"])

    def test_nested_files_inside_body_and_relative_use(self):
        self.write("sub/helper.scad", "function check(x)=x!=2;")
        self.write("sub/prefix.scad", "use <helper.scad>\nmodule m(x){include <middle.scad>\n")
        middle = self.write("sub/middle.scad", '\n// include <ghost>\n  assert(check(x), "include <missing>");')
        root = self.write("root.scad", "include <sub/prefix.scad>\n}\nm(2);")
        result = self.analyze(root)
        pos = result["analysis"]["source"]
        self.assertEqual((str(middle), 3, 3), (pos["origin"], pos["line"], pos["column"]))
        self.assertEqual(3, result["replay"]["source"]["line"])
        self.assertTrue(middle.read_text()[pos["startOffset"]:pos["endOffset"]].startswith("assert"))

    def test_same_prefix_different_units_and_isolated_use(self):
        self.write("start.scad", "function f(x=")
        self.write("a.scad", "include <start.scad>1)=x;\nfunction a()=f();")
        self.write("b.scad", "include <start.scad>2)=x;\nfunction b()=f();")
        root = self.write("root.scad", "use <a.scad>\nuse <b.scad>\nassert(a()==1 && b()==2);")
        self.analyze(root, status="no_violation")
        info = discover(self.root / "a.scad")
        self.assertEqual("1", next(fn for fn in info["functions"] if fn["name"] == "f")["parameters"][0]["default"])

    def test_arguments_from_file_and_repeated_inclusion(self):
        self.write("args.scad", "2,3")
        self.write("echo.scad", "echo([include <args.scad>]);")
        root = self.write("root.scad", "include <echo.scad> include <echo.scad>")
        result = self.analyze(root, "--observe-echo", status="observed")
        events = result["analysis"]["echoEvents"]
        self.assertEqual([[2,3], [2,3]], [item["arguments"][0]["value"] for item in events])

    def test_significant_spaces_in_directive_paths(self):
        self.write("lib.scad", "function check()=true;")
        self.write(" lib.scad ", "function check()=false;")
        for directive in ("include", "use"):
            with self.subTest(directive=directive):
                root = self.write("root.scad", f"{directive} < lib.scad >\nassert(check());")
                self.analyze(root)
                self.write("root.scad", f"{directive} < lib.scad>\nassert(check());")
                with self.assertRaisesRegex(ValueError, "Cannot resolve"):
                    SourceProject(root, [])

    @unittest.skipUnless(os.environ.get("USVM_TEST_OPENSCAD_FONT"), "Set USVM_TEST_OPENSCAD_FONT to a TTF")
    def test_font_manifest_does_not_force_standalone_fragment_validation(self):
        shutil.copyfile(os.environ["USVM_TEST_OPENSCAD_FONT"], self.root / "font.ttf")
        self.write("pre.scad", "translate([0,0,1])")
        root = self.write("root.scad", "use <font.ttf>\ninclude <pre.scad> assert(true);")
        report = self.analyze(root, status="no_violation")
        self.assertEqual(1, report["analysis"]["metrics"]["assertionChecks"])

    def test_cross_file_assertion_with_different_native_location_is_unconfirmed(self):
        self.write("pre.scad", "assert(")
        root = self.write("root.scad", "include <pre.scad> false);")
        result = self.analyze(root, status="unconfirmed")
        self.assertEqual("candidate", result["analysis"]["status"])
        self.assertIn("location", result["replay"]["reason"])

    def test_invalid_combination_and_cycle_are_rejected(self):
        root = self.write("root.scad", "include <pre.scad> cube();")
        self.write("pre.scad", "translate([1,0,0]")
        with self.assertRaisesRegex(ValueError, "validation failed"):
            compile_source(root, {})
        self.write("pre.scad", "if(false) include <root.scad>")
        with self.assertRaisesRegex(ValueError, "Cyclic OpenSCAD include"):
            SourceProject(root, [])
