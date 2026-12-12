"""Font dependencies are binary resources owned by one compilation."""
import base64
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from peg_machine import compile_source, discover


class FontUseTest(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.root = Path(workspace.name).resolve()
        self.source = self.root / "main.scad"
        self.lib = self.root / "lib"
        self.lib.mkdir()
        self.source.write_text("use <lib/shared.scad> check();\n")
        self.library = self.lib / "shared.scad"
        self.library.write_text("use <local.TTF> module check() { assert(true); }\n")

    def test_missing_font(self):
        with self.assertRaisesRegex(ValueError, "Cannot resolve font"):
            discover(self.source)

    @patch("peg_machine.validate_sources", return_value=set())
    def test_binary_snapshots_and_isolation(self, _):
        resources = {"local.TTF": b"\xff123", "alt.otf": b"\x80abc"}
        self.library.write_text("use <local.TTF> use <alt.otf> module check() { assert(true); }\n")
        for name, data in resources.items():
            (self.lib / name).write_bytes(data)
        info = discover(self.source)
        self.assertEqual([str(self.lib / name) for name in resources], info["fonts"])
        self.assertEqual([str(self.source), str(self.library)], info["files"])
        program = compile_source(self.source, {})
        self.assertEqual({hashlib.sha256(data).hexdigest() + Path(name).suffix.lower():
                          base64.b64encode(data).decode() for name, data in resources.items()}, program["dxfAssets"])
        self.source.write_text("assert(true);\n")
        self.assertNotIn("dxfAssets", compile_source(self.source, {}))
        self.assertNotIn("fonts", discover(self.source))

    @unittest.skipUnless(os.environ.get("USVM_TEST_OPENSCAD_FONT"), "Set USVM_TEST_OPENSCAD_FONT to a TTF")
    def test_render_embedded_font(self):
        shutil.copyfile(os.environ["USVM_TEST_OPENSCAD_FONT"], self.lib / "local.ttf")
        family = os.environ.get("USVM_TEST_OPENSCAD_FAMILY", "MarVoSym")
        self.library.write_text(f'use <local.ttf> module check() {{ text("A", font="{family}"); }}\n')
        command = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.source,
                   "--geometry", '{"kind":"bounds","min":[0,0],"max":[0,0],"tolerance":0.01}']
        result = subprocess.run(command, capture_output=True, text=True, timeout=90)
        self.assertEqual(1, result.returncode, (result.stdout, result.stderr))
        report = json.loads(result.stdout)
        self.assertEqual("confirmed", report["status"])
        observation = report["replay"]["observation"]
        # If registration was lost in the geometry subprocess, a fallback face
        # can still be nonempty. Require the bounds of the native source replay.
        command[-1] = json.dumps({"kind": "bounds", "min": observation["min"],
                                  "max": observation["max"], "tolerance": 0.001})
        result = subprocess.run(command, capture_output=True, text=True, timeout=90)
        self.assertEqual(0, result.returncode, (result.stdout, result.stderr))
        self.assertEqual("no_violation", json.loads(result.stdout)["status"])
