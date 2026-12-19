"""Fast paths must preserve the original model, parser checks and native evidence."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import geometry_kernel
import peg_machine
from source_pipeline import execute, make_parser


class AnalysisCostsTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="query with spaces ")
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.main = self.root / "main.scad"
        self.lib = self.root / "lib.scad"
        self.main.write_text("use <lib.scad>\n")
        self.lib.write_text("include <part.scad>\nlength=2;\n")
        self.part = self.root / "part.scad"
        self.part.write_text("module part() cube(length);\nfunction ok()=length==1;\n")
        self.env = patch.dict(os.environ, OPENSCADPATH="", USVM_OPENSCAD_MACHINE=os.environ["USVM_OPENSCAD_TEST_CLI"])
        self.env.start()
        self.addCleanup(self.env.stop)

    def analyze(self, *flags):
        args = make_parser().parse_args(["analyze", str(self.main), *flags])
        args.profile = None
        return execute(args)

    def test_single_index_even_with_native_replay(self):
        query = {"kind":"bounds", "min":[0,0,0], "max":[1,1,1], "tolerance":0.001}
        for flags in (["--module", "part", "--geometry", json.dumps(query)], ["--contract", "ok"]):
            with self.subTest(flags=flags), patch("peg_machine.validate_sources",
                    wraps=peg_machine.validate_sources) as validate:
                report, code = self.analyze(*flags, "--series", "[{},{}]", "--reuse-ir")
                self.assertEqual(1, code, report)
                self.assertEqual(1, validate.call_count)
                self.assertEqual(["confirmed"] * 2, [r["replay"]["status"] for r in report["results"]])

    def test_changed_library_does_not_reuse_owner(self):
        def change(*_):
            self.part.write_text("function ok()=true;")
            return dict(status="candidate", reason="postcondition", inputs={}, metrics={"steps":1})

        with patch("source_pipeline.run_machine", side_effect=change), self.assertRaisesRegex(ValueError, "Source changed"):
            self.analyze("--contract", "ok")

    def test_native_validation_failure_wins_over_lowering(self):
        with patch("peg_machine.validate_sources", side_effect=ValueError("bad native syntax")):
            with self.assertRaisesRegex(ValueError, "bad native syntax"):
                peg_machine.compile_source(self.main, {}, function="unknown")

    def test_unused_invalid_dependency_still_rejected(self):
        self.lib.write_text("function unused() = ;")
        with self.assertRaisesRegex(ValueError, "validation failed"):
            peg_machine.compile_source(self.main, {})

    def test_probe_cache_is_specific_to_box_and_profile(self):
        cache = self.root / "probes"
        cache.mkdir()
        query = dict(kind="disjoint_box", min=[1,1,1], max=[2,2,2])
        self.main.write_text("union(){cube(3);cube(3);}")
        with patch.dict(os.environ, USVM_OPENSCAD_PROBE_CACHE=str(cache), USVM_OPENSCAD_PROFILE_ID="first"), \
                patch("geometry_kernel._render", wraps=geometry_kernel._render) as render:
            self.assertFalse(geometry_kernel.observe(self.main, query)["passed"])
            self.main.write_text("union(){cube(0.5);cube(0.5);}")
            self.assertTrue(geometry_kernel.observe(self.main, query)["passed"])
            def counts():
                return tuple(sum(c.args[0].match(pattern) for c in render.call_args_list)
                             for pattern in ("main.scad", "box-*.scad", "probe-*.scad"))

            # Reuse the same probe, but only the first body needs an intersection.
            self.assertEqual((2, 1, 1), counts())
            geometry_kernel.observe(self.main, dict(query, max=[3,3,3]))
            os.environ["USVM_OPENSCAD_PROFILE_ID"] = "second"
            geometry_kernel.observe(self.main, query)
            self.assertEqual((4, 3, 1), counts())

    @unittest.skipUnless(os.name == "posix", "Unix launcher")
    def test_unavailable_python_reports_a_configuration_error(self):
        for path in (self.root, self.root / "absent", self.main):
            result = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "inspect", self.main],
                                    env=os.environ | {"USVM_OPENSCAD_PYTHON": str(path)},
                                    capture_output=True, text=True, timeout=30)
            self.assertEqual(2, result.returncode)
            self.assertIn("USVM_OPENSCAD_PYTHON", result.stderr)

    @unittest.skipUnless(os.name == "posix", "Unix launcher")
    def test_inspect_symlink_without_a_jvm(self):
        link = self.root / "tool"
        link.symlink_to(os.environ["USVM_OPENSCAD_TEST_CLI"])
        result = subprocess.run([link, "inspect", self.main], capture_output=True, text=True, timeout=30,
                                env=os.environ | {"JAVA_HOME":str(self.root / "absent")})
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("inspected", json.loads(result.stdout)["status"])
