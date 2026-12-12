"""Visible control discovery, preset rows, and native confirmation."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class CustomizerTest(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.source = Path(workspace.name) / "model.scad"

    def cli(self, expected, *args, command="analyze"):
        cmd = [os.environ["USVM_OPENSCAD_TEST_CLI"], command, self.source, *args]
        result = subprocess.run(cmd, text=True, capture_output=True, timeout=60)
        self.assertEqual({"no_violation": 0, "inspected": 0, "confirmed": 1, "error": 2}[expected],
                         result.returncode, (result.stdout, result.stderr))
        report = json.loads(result.stdout)
        self.assertEqual(expected, report["status"], report)
        return report

    def test_visible_controls(self):
        self.source.write_text(
            '/* [Hidden] */\nhidden=true;\n/* [Body] */\n'
            'magnet_side_access=false;\n'
            'x=0.1; // [-0.1:0.1:0.35]\n'
            'mode="a"; // [a:First,b:First,c]\n'
            'size=2; // [1:Small,2:Medium]\n'
            'assert(!(magnet_side_access && x==0.3 && mode=="b" && size==1));\n'
            'module m() {}\nlate=true;\n')
        self.cli("no_violation")
        expected = {"magnet_side_access": [False, True], "x": [-0.1, 0, 0.1, 0.2, 0.3],
                    "mode": ["a", "b", "c"], "size": [1, 2]}
        inspect = self.cli("inspected", "--customizer", command="inspect")
        self.assertEqual(expected, inspect["inputDomains"])
        report = self.cli("confirmed", "--customizer")
        self.assertEqual(expected, report["inputDomains"])
        self.assertEqual({"magnet_side_access": True, "x": 0.3, "mode": "b", "size": 1},
                         report["analysis"]["inputs"])
        report = self.cli("no_violation", "--customizer", "--inputs", '{"magnet_side_access":[false]}')
        self.assertEqual(["magnet_side_access"], report["customizer"]["overrides"])

    def test_preset(self):
        self.source.write_text('x=1;\nv=[1,2];\ns="a";\nf=false;\nassert(x!=-3 || v!=[2,-1] || s!="b" || !f);')
        file = self.source.with_suffix(".json")
        file.write_text(json.dumps({"fileFormatVersion": "1", "parameterSets": {
            "A": {"x": "-3", "v": "[2,-1]", "s": "b", "f": "true"}, "B": {"x": "4"}}}))
        args = ["-p", file, "-P", "A"]
        report = self.cli("confirmed", *args)
        self.assertEqual({"x": [-3], "v": [[2, -1]], "s": ["b"], "f": [True]}, report["inputDomains"])
        self.assertEqual(report["inputDomains"], self.cli("inspected", *args, command="inspect")["inputDomains"])
        self.cli("no_violation", *args, "--inputs", '{"x":[0]}')
        self.cli("error", "-p", file)
        self.cli("error", "-p", file, "-P", "C")

    def test_param_import_and_budget(self):
        self.source.write_text('x=0;\ns="a";\nassert(x!=0.3 || s!="c");')
        file = self.source.with_suffix(".param")
        file.write_text(json.dumps({"parameters": [
            {"name": "x", "type": "number", "initial": 0, "min": 0, "step": 0.1, "max": 0.3},
            {"name": "s", "type": "string", "initial": "a",
             "options": [{"name": "First", "value": "a"}, {"name": "Last", "value": "c"}]}]}))
        self.cli("confirmed", "--param-file", file)
        report = self.cli("error", "--param-file", file, "--max-nodes", "3")
        self.assertIn("4 slider values", report["reason"])

    def test_overrides_and_declared_limits(self):
        self.source.write_text("x=2; // [0:4]\ny=1; // [0:0:2]\nassert(true);")
        self.cli("error", "--customizer")
        report = self.cli("no_violation", "--customizer", "--inputs", '{"y":[1]}')
        self.assertEqual(["x"], report["customizer"]["implicitStep"])
        self.assertEqual([0, 1, 2, 3, 4], report["inputDomains"]["x"])
        file = self.source.with_suffix(".param")
        file.write_text('{"parameters":[{"name":"other","initial":true}]}')
        self.cli("error", "--param-file", file)

    def test_profiles_and_native_preset_visibility(self):
        self.source.write_text("/* [Hidden] */\nh=true;\nmodule m() {}\nlate=true;\nassert(h && late);\n")
        preset = self.source.with_suffix(".json")
        preset.write_text('{"fileFormatVersion":"1","parameterSets":{"test":{"h":"false","late":"false"}}}')
        args = ["-p", preset, "-P", "test"]
        report = self.cli("confirmed", *args)
        self.assertEqual({"h": [False], "late": [False]}, report["inputDomains"])
        for standard, var in (("2026.11-RC1", "USVM_TEST_OPENSCAD_RC1"), ("2026-dev", "USVM_TEST_OPENSCAD_DEV")):
            if var in os.environ:
                modern = ["--standard", standard, "--openscad", os.environ[var]]
                report = self.cli("no_violation", *args, *modern)
                self.assertEqual(["h", "late"], report["customizer"]["ignored"])
                self.source.write_text('höhe="a"; // [a,b]\nassert(höhe!="b");\n')
                self.cli("confirmed", "--customizer", *modern)
                self.source.write_text("/* [Hidden] */\nh=true;\nmodule m() {}\nlate=true;\nassert(h && late);\n")
