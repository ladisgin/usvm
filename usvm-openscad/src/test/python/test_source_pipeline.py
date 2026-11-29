"""End-to-end tests of the installed usvm-openscad application."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class InstalledPipelineTest(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory(prefix="CAD project ")
        self.addCleanup(workspace.cleanup)
        self.root = Path(workspace.name).resolve()
        self.cwd = self.root / "working directory"
        self.cwd.mkdir()
        self.cli = os.environ["USVM_OPENSCAD_TEST_CLI"]

    def write(self, relative, contents):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(contents, encoding="utf-8")
        return path

    def run_cli(self, exit_code, status, *args):
        proc = subprocess.run(
            [self.cli, *args], cwd=self.cwd, capture_output=True, text=True, timeout=90,
            env={**os.environ, "OPENSCADPATH": "", "PYTHONPATH": str(self.cwd)},
        )
        self.assertEqual(exit_code, proc.returncode, (proc.stdout, proc.stderr))
        report = json.loads(proc.stdout)
        self.assertEqual(status, report["status"], report)
        return report

    def test_project_inspection_and_imports(self):
        source = self.write("project/main.scad", "include <settings.scad>\nuse <sizing.scad>\n")
        settings = self.write("project/settings.scad", "wall=3;\n")
        sizing = self.write("CAD library/sizing.scad", "function diameter(radius=2)=2*radius;\n")
        self.write("working directory/openscad_parser.py", "raise RuntimeError('unbundled parser')\n")

        listing = self.run_cli(0, "inspected", "inspect", source.parent)
        self.assertEqual(["main.scad", "settings.scad"], listing["files"])
        report = self.run_cli(0, "inspected", "inspect", source.parent, "--entry", source.name, "-I", sizing.parent)
        self.assertEqual({str(p) for p in (source, settings, sizing)}, set(report["files"]))
        wall, = report["parameters"]
        self.assertEqual(("wall", "3"), (wall["name"], wall["default"]))
        diameter, = report["functions"]
        self.assertEqual(("diameter", str(sizing)), (diameter["name"], diameter["source"]["origin"]))
        self.assertEqual([{"name": "radius", "default": "2"}], diameter["parameters"])

    def test_library_entry_modes_and_native_witness(self):
        source = self.write("model/entry.scad", "use <dimensions.scad>\n")
        library = self.write(
            "external/dimensions.scad",
            "function checked(x) = assert(x>0) x;\n"
            "module fitting(x) { assert(x>0); }\n"
            "function positive(x) = x>0;\n",
        )
        for mode, name, line in (("function", "checked", 1), ("module", "fitting", 2), ("contract", "positive", 3)):
            with self.subTest(mode=mode):
                report = self.run_cli(1, "confirmed", "analyze", source, "-I", library.parent,
                                      "--" + mode, name, "--inputs", '{"x":[1,0]}')
                self.assertEqual((mode, name), (report["mode"], report["entry"]))
                self.assertEqual({"x": 0}, report["analysis"]["inputs"])
                self.assertEqual(line, report["analysis"]["source"]["line"])
                self.assertEqual(str(library), report["analysis"]["source"]["origin"])
                self.assertEqual("confirmed", report["replay"]["status"])

    def test_customizer_and_relative_json_file(self):
        source = self.write("model.scad", "r=2; // [0:2:4]\nassert(r>0);\n")
        auto = self.run_cli(1, "confirmed", "analyze", source)
        self.assertEqual("customizer", auto["domainSource"])
        self.assertEqual({"r": {"min": 0, "step": 2, "max": 4}}, auto["inputDomains"])
        self.assertEqual({"r": 0}, auto["analysis"]["inputs"])

        domains = {"r": {"min": 1, "max": 5, "step": 2}}
        self.write("working directory/choices.json", json.dumps(domains))
        explicit = self.run_cli(0, "no_violation", "analyze", source, "--inputs", "@choices.json")
        self.assertEqual(domains, explicit["inputDomains"])
        self.assertEqual("explicit", explicit["domainSource"])
        defaults = self.run_cli(0, "no_violation", "analyze", source, "--inputs", "{}")
        self.assertEqual({}, defaults["inputDomains"])

    def test_limits_and_unchecked_inputs(self):
        source = self.write("model.scad", "r=2;\nassert(r>0);\n")
        self.run_cli(3, "budget_exhausted", "analyze", source, "--max-steps", "1")
        oversized = self.run_cli(2, "error", "analyze", source, "--max-nodes", "2",
                                 "--inputs", '{"r":{"min":1,"max":3}}')
        self.assertIn("--max-nodes", oversized["reason"])
        self.run_cli(2, "error", "analyze", source, "--inputs", '{"r":[1],"r":[2]}')
        unchecked = self.write("lib.scad", "function square(x=2) = x*x;\n")
        self.run_cli(3, "no_assertions_reached", "analyze", unchecked, "--function", "square")
        self.run_cli(3, "unsupported", "analyze", unchecked, "--contract", "square")
        self.run_cli(2, "error", "analyze", unchecked, "--function", "square", "--inputs", '{"other":[2]}')

    def test_unresolved_file_and_ambiguous_project(self):
        source = self.write("project/main.scad", "use <missing.scad>\n")
        self.write("project/extra.scad", "extra=1;\n")
        ambiguous = self.run_cli(2, "error", "analyze", source.parent)
        self.assertIn("--entry", ambiguous["reason"])
        missing = self.run_cli(2, "error", "inspect", source)
        self.assertIn("missing.scad", missing["reason"])


if __name__ == "__main__":
    unittest.main()
