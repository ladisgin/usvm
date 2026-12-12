"""Finite series preserve single-query semantics and isolate machine requests."""
import json
import math
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from source_pipeline import choose_source, make_parser, execute_series, read_json_argument
from source_series import InputSeries, MachineWorker, kill_machine


class SourceSeriesTest(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory(prefix="scad series ")
        self.addCleanup(root.cleanup)
        self.root = Path(root.name).resolve()
        self.model = self.root / "model.scad"
        self.model.write_text('x=1; assert(x > 0);\n')

    def cli(self, code, *args):
        result = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.model, *args],
                                capture_output=True, text=True, timeout=60)
        self.assertEqual(code, result.returncode, (result.stderr, result.stdout))
        return json.loads(result.stdout)

    def test_independent_switches_and_native_confirmation(self):
        a = self.cli(0, "--inputs", '{"x":[1]}')
        b = self.cli(1, "--inputs", '{"x":[0,2]}')
        self.assertEqual("confirmed", b["replay"]["status"])
        path = self.root / "domains.json"
        path.write_text('[{"x":[1]},{"x":[0,2]},{"x":[1]}]')
        for reuse_ir in (False, True):
            for reuse_jvm in (False, True):
                flags = (["--reuse-ir"] if reuse_ir else []) + (["--reuse-jvm"] if reuse_jvm else [])
                with self.subTest(flags=flags):
                    result = self.cli(1, "--series", "@" + str(path), *flags)
                    self.assertEqual("complete", result["status"])
                    self.assertEqual([a, b, a], result["results"])
                    self.assertEqual(1 if reuse_ir else 3, result["compilations"])
                    self.assertEqual(1 if reuse_jvm else 3, result["machineStarts"])

    def test_hybrid_and_budget(self):
        self.model.write_text("x=1; cube([x,1,1]);")
        args = ("--series", '[{"x":[1]},{"x":[2]},{"x":[1]}]', "--reuse-ir", "--reuse-jvm",
                "--geometry-engine", "hybrid", "--geometry",
                '{"kind":"bounds","min":[0,0,0],"max":[1,1,1],"tolerance":0.001}')
        a, b, third = self.cli(1, *args)["results"]
        self.assertEqual(a, third)
        self.assertEqual("no_violation", a["status"])
        self.assertEqual("confirmed", b["replay"]["status"])
        limited = self.cli(3, *args, "--max-steps", "1")
        self.assertEqual(["budget_exhausted"] * 3, [row["status"] for row in limited["results"]])

    def test_invalidate_changed_include_and_new_shadow(self):
        other = self.root / "lib"
        other.mkdir()
        lib = other / "lib.scad"
        lib.write_text("x=1;")
        self.model.write_text("include <lib.scad> assert(x>0);")
        series = InputSeries(True, None)
        series.compile(self.model, {}, libraries=[other])
        lib.write_text("x=0;")
        with self.assertRaisesRegex(ValueError, "Source changed"):
            series.compile(self.model, {}, libraries=[other])
        lib.write_text("x=1;")
        (self.root / "lib.scad").write_text("x=2;")
        with self.assertRaisesRegex(ValueError, "resolution changed"):
            series.compile(self.model, {}, libraries=[other])

    @unittest.skipUnless(os.name == "posix", "requires a symlink")
    def test_retargeted_only_project_file(self):
        project = self.root / "project"
        project.mkdir()
        link = project / "entry.scad"
        other = self.root / "other.scad"
        other.write_text("assert(false);")
        link.symlink_to(self.model)
        args = make_parser().parse_args(["analyze", str(project)])
        source, libraries = choose_source(args)
        series = InputSeries(True, None)
        series.compile(source, {}, libraries=libraries)
        link.unlink()
        link.symlink_to(other)
        with self.assertRaisesRegex(ValueError, "resolution changed"):
            series.snapshot.check()
        with self.assertRaisesRegex(ValueError, "resolution changed"):
            series.compile(source, {}, libraries=libraries)

    def test_invalidate_changed_dxf(self):
        self.model.write_text('linear_extrude(2) import("part.dxf");')
        asset = self.root / "part.dxf"
        asset.write_bytes(b"first")
        series = InputSeries(True, None)
        series.compile(self.model, {}, libraries=[], geometry={"kind": "nonempty"})
        asset.write_bytes(b"other")
        with self.assertRaisesRegex(ValueError, "Source changed"):
            series.snapshot.check()

    def test_invalid_inputs_and_signed_zero(self):
        for value in ('[]', '{}', '[{"x":[1]},{"y":[1]}]', '[{"x":{"real":[0,1]}}]', '[{"x":[1],"x":[2]}]'):
            args = make_parser().parse_args(["analyze", str(self.model), "--series", value])
            with self.assertRaises(ValueError):
                execute_series(args)
        domains = read_json_argument('[{"x":[-0]},{"x":{"min":-0,"max":1}}]', trig_mode="point")
        self.assertEqual(-1, math.copysign(1, domains[0]["x"][0]))
        self.assertIs(type(domains[1]["x"]["min"]), int)
        self.assertEqual("error", self.cli(2, "--reuse-jvm")["status"])

    def test_interrupt_stops_process_before_waiting_for_io_thread(self):
        worker = MachineWorker(os.environ | {"USVM_OPENSCAD_MACHINE": sys.executable})
        self.addCleanup(worker.close)
        worker.command = [sys.executable, "-c", "import time; time.sleep(5)"]
        with patch("concurrent.futures.Future.result", side_effect=KeyboardInterrupt), self.assertRaises(KeyboardInterrupt):
            worker.run({}, 20)
        self.assertIsNone(worker.process)

    @unittest.skipUnless(os.name == "posix", "requires an executable script")
    def test_failed_rounding_probe_restarts_worker_even_with_candidate(self):
        probe = self.root / "openscad"
        probe.write_text('#!/bin/sh\nif [ ! -e "$0.used" ]; then touch "$0.used"; exit 1; fi\n'
                         'echo "ECHO: true, false" > "$2"\n')
        probe.chmod(0o700)
        env = {k: v for k, v in os.environ.items() if not k.startswith("USVM_OPENSCAD_")}
        env["USVM_OPENSCAD_MACHINE"] = os.environ["USVM_OPENSCAD_TEST_CLI"]
        env["PATH"] = str(self.root) + os.pathsep + os.environ["PATH"]
        worker = MachineWorker(env)
        self.addCleanup(worker.close)
        dot = ["op", "*", ["lit", [-1, 1 + 2**-27]], ["lit", [1, 1 - 2**-27]]]
        query = {"inputs": {"x": [0, 1]}, "goal": ["if", ["var", "x"], ["lit", False],
                                                    ["op", "==", dot, ["lit", 0]]]}
        first = worker.run(query, 20)
        self.assertEqual("candidate", first["status"])
        self.assertNotIn("restartWorker", first)
        self.assertIsNone(worker.process)
        query["inputs"]["x"] = [0]
        self.assertEqual("no_violation", worker.run(query, 20)["status"])
        unsupported = {"inputs": {}, "goal": ["unsupported", "ordinary unsupported operation"]}
        self.assertEqual("unsupported", worker.run(unsupported, 20)["status"])
        self.assertEqual("no_violation", worker.run(query, 20)["status"])
        self.assertEqual(2, worker.starts)
        error = worker.run({"inputs": {}}, 20)
        self.assertEqual("error", error["status"])
        self.assertIn("Missing goal", error["reason"])

    @unittest.skipUnless(os.name == "posix", "requires process groups")
    def test_exiting_worker_can_be_reaped_when_group_disappears(self):
        with subprocess.Popen([sys.executable, "-c", "pass"], start_new_session=True) as process:
            with patch("os.killpg", side_effect=PermissionError):
                kill_machine(process)
            self.assertEqual(0, process.wait(timeout=5))

    def test_worker_restarts_after_timeout_and_broken_pipe(self):
        worker = MachineWorker(os.environ | {"USVM_OPENSCAD_MACHINE": sys.executable})
        self.addCleanup(worker.close)
        worker.command = [sys.executable, "-c", "import time; time.sleep(30)"]
        with self.assertRaises(subprocess.TimeoutExpired):
            worker.run({"long": "x" * 1_000_000}, 0.1)
        worker.command = [sys.executable, "-c", "pass"]
        self.assertEqual("error", worker.run({}, 5)["status"])
        worker.command = [sys.executable, "-u", "-c", 'import sys; [print(row.strip()) for row in sys.stdin]']
        self.assertEqual({"status": "ok"}, worker.run({"status": "ok"}, 5))
        self.assertEqual(3, worker.starts)
