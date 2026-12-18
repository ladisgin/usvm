"""Installed CLI tests for dialect detection and native executable routing."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch


# The project shell supplies 2021.01. Simulate only the identification probes of
# the two newer binaries. All other requests go to the actual installed CLI.
WRAPPER = r'''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path

args = sys.argv[1:]
with open(os.environ["SCAD_CALLS"], "a", encoding="utf-8") as stream:
    print(json.dumps(args), file=stream)
dialect = os.environ.get("SCAD_PROBE")
if dialect and args == ["--version"]:
    print("OpenSCAD version " + os.environ["SCAD_BANNER"], file=sys.stderr)
    sys.exit(0)
if dialect and "-o" in args:
    output = Path(args[args.index("-o")+1])
    if output.name == "profile.csg":
        feature = "false" if dialect == "incomplete" else "true"
        print(f'ECHO: "USVM_PROFILE", true, {feature}, true, true', file=sys.stderr)
        version = "[2026, 11, 2]" if dialect == "bad-date" else os.environ["SCAD_VECTOR"]
        print("ECHO: " + version, file=sys.stderr)
        name = "legacy.stl" if dialect == "2026.11-RC1" else ""
        output.write_text(f'import(file = "{name}");\n')
        sys.exit(0)
real = os.environ["SCAD_REAL"]
os.execv(real, [real, *args])
'''


@unittest.skipUnless(os.name == "posix", "Test wrappers require executable scripts")
class ProfileTest(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory(prefix="OpenSCAD profile ")
        self.addCleanup(workspace.cleanup)
        self.root = Path(workspace.name).resolve()
        self.source = self.root / "case.scad"
        self.source.write_text("assert(true);")
        self.calls = self.root / "calls.jsonl"
        self.selected = self.root / "selected CLI"
        self.selected.write_text(WRAPPER)
        self.selected.chmod(0o755)
        # A hardcoded 'openscad' invocation in any child process must fail.
        decoy = self.root / "openscad"
        decoy.write_text("#!/bin/sh\nexit 99\n")
        decoy.chmod(0o755)

    def run_cli(self, command, status, code, *options, probe=None, explicit=True,
                banner="2026.11.01", vector="[2026, 11, 1]"):
        env = dict(os.environ, OPENSCADPATH="", SCAD_CALLS=str(self.calls),
                   SCAD_REAL=shutil.which("openscad"))
        for key in ("USVM_OPENSCAD_STANDARD", "USVM_OPENSCAD_EXECUTABLE", "USVM_OPENSCAD_ENABLE",
                    "USVM_OPENSCAD_BACKEND", "USVM_OPENSCAD_PROFILE_ID", "SCAD_PROBE"):
            env.pop(key, None)
        if probe:
            env.update(SCAD_PROBE=probe, SCAD_BANNER=banner, SCAD_VECTOR=vector)
        if explicit:
            # Exercise a relative path containing spaces. Replay changes cwd.
            env["PATH"] = str(self.root) + os.pathsep + env["PATH"]
            options = (*options, "--openscad", "./" + self.selected.name)
        proc = subprocess.run([env["USVM_OPENSCAD_TEST_CLI"], command, self.source, *options],
                              cwd=self.root, env=env, capture_output=True, text=True, timeout=90)
        self.assertEqual(code, proc.returncode, (proc.stdout, proc.stderr))
        report = json.loads(proc.stdout)
        self.assertEqual(status, report["status"], report)
        if explicit and status != "error":
            profile = report["profile"]
            self.assertEqual(probe or "2021.01", profile["standard"])
            self.assertEqual(str(self.selected), profile["executable"])
            self.assertTrue(profile["version"])
            caps = profile["capabilities"]
            self.assertEqual(probe is not None, caps["descendingRangeEmpty"])
            self.assertEqual(probe != "2026-dev", caps["legacyImportFilename"])
        return report

    def test_implicit_profile_rejects_modern_binary_on_path(self):
        decoy = self.root / "openscad"
        decoy.write_text("#!/bin/sh\necho 'OpenSCAD version 2026.12.12' >&2\n")
        env = {k: v for k, v in os.environ.items() if not k.startswith("USVM_OPENSCAD_")}
        env["PATH"] = str(self.root) + os.pathsep + env["PATH"]
        result = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.source],
                                env=env, capture_output=True, text=True, timeout=30)
        self.assertEqual(2, result.returncode, result)
        self.assertIn("incompatible", json.loads(result.stdout)["reason"])

    def test_legacy_and_explicit_defaults(self):
        self.source.write_text("assert([each [3:1]]==[1,2,3]);")
        report = self.run_cli("analyze", "no_violation", 0, explicit=False)
        self.assertNotIn("profile", report)
        self.run_cli("inspect", "inspected", 0, "--standard", "2021.01")
        self.run_cli("analyze", "no_violation", 0)

    def test_random_length_is_independent_of_draws(self):
        self.source.write_text("n=2;\nassert(len(rands(0,1,n))==2);")
        report = self.run_cli("analyze", "confirmed", 1, "--inputs", '{"n":[-2.9,3]}')
        self.assertEqual(3, report["analysis"]["inputs"]["n"])
        self.assertEqual(2, report["analysis"]["source"]["line"])
        self.source.write_text('assert(is_list(rands(0,1,2))); assert(is_undef(rands(0,1,"two")));')
        self.run_cli("analyze", "no_violation", 0)
        self.source.write_text("assert(len(rands(0,1,\nassert(false) 2))==2);")
        self.run_cli("analyze", "confirmed", 1)
        self.source.write_text("assert(rands(0,1,2)[0] >= 0);")
        self.run_cli("analyze", "unsupported", 3)

    def test_validation_rounding_and_both_replays_use_selected_binary(self):
        # A minor with unequal fused and unfused results triggers the JVM
        # calibration probe. Both possible values satisfy the first bound.
        self.source.write_text("x=1; assert(version()[0]==2021);\n"
                               "assert(abs(cross([1+2^-27,1],[1,1-2^-27]))<0.001);\n"
                               "assert(x<2);")
        report = self.run_cli("analyze", "confirmed", 1, "--standard", "2021.01", "--inputs", '{"x":[1,2]}')
        self.assertEqual({"x": 2}, report["analysis"]["inputs"])
        calls = [json.loads(line) for line in self.calls.read_text().splitlines()]
        self.assertIn(["--version"], calls)
        self.assertTrue(any(call[-1].endswith("syntax.scad") for call in calls), calls)
        self.assertTrue(any(call[-1].endswith("check.scad") for call in calls), calls)
        replays = [call for call in calls if call[-1] == str(self.source) and "-D" in call]
        self.assertEqual([False, True], ["--quiet" in call for call in replays], calls)

    def test_geometry_and_its_replay_use_selected_binary(self):
        self.source.write_text("cube();")
        query = '{"kind":"empty","dimension":3}'
        report = self.run_cli("analyze", "confirmed", 1, "--geometry", query)
        self.assertFalse(report["replay"]["observation"]["empty"])
        self.run_cli("analyze", "confirmed", 1, "--geometry", query, "--geometry-engine", "native")

    def test_new_profiles_use_empty_descending_range_and_keep_explicit_steps(self):
        # Only the symbolic machine evaluates the assertions. The real 2021
        # parser checks syntax and no witness replay is needed for a pass.
        self.source.write_text("assert([each [3:1]]==[]); assert([each [3:-1:1]]==[3,2,1]);")
        for standard in ("2026.11-RC1", "2026-dev"):
            with self.subTest(standard=standard):
                self.run_cli("inspect", "inspected", 0, "--standard", standard, probe=standard)
                report = self.run_cli("analyze", "no_violation", 0, "--standard", standard, probe=standard)
                self.assertEqual(2, report["analysis"]["metrics"]["assertionChecks"])

    def test_version_vector_and_version_number_follow_selected_build(self):
        for standard, banner, vector, number in (
            ("2026.11-RC1", "2026.11-RC1", "[2026, 11]", 20261100),
            ("2026-dev", "2026.12.01", "[2026, 12, 1]", 20261201),
        ):
            with self.subTest(standard=standard):
                self.source.write_text(f"assert(version()=={vector}); assert(version_num()=={number});")
                report = self.run_cli("analyze", "no_violation", 0, "--standard", standard,
                                      probe=standard, banner=banner, vector=vector)
                self.assertEqual(banner, report["profile"]["version"])

    def test_reject_mismatched_versions_before_model_analysis(self):
        for standard, probe in (("2026-dev", None), ("2026.11-RC1", "2026-dev"),
                                ("2026-dev", "2026.11-RC1"), ("2021.01", "2026-dev"),
                                ("2026-dev", "incomplete"), ("2026-dev", "bad-date")):
            with self.subTest(standard=standard, probe=probe):
                report = self.run_cli("analyze", "error", 2, "--standard", standard, probe=probe)
                self.assertNotIn("analysis", report)
                self.assertTrue(report["reason"])

    def test_backend_and_executable_identity(self):
        self.run_cli("inspect", "error", 2, "--backend", "Manifold")
        first = self.run_cli("inspect", "inspected", 0, "--backend", "CGAL")["profile"]
        self.assertEqual("CGAL", first["backend"])
        self.selected.write_text(WRAPPER + "\n# Different build with the same banner\n")
        second = self.run_cli("inspect", "inspected", 0, "--backend", "CGAL")["profile"]
        self.assertEqual(first["version"], second["version"])
        self.assertNotEqual(first["sha256"], second["sha256"])
        self.assertNotEqual(first["id"], second["id"])

    def test_experiments_require_a_supported_build(self):
        for standard, probe in (("2021.01", None), ("2026.11-RC1", "2026.11-RC1")):
            report = self.run_cli("inspect", "error", 2, "--standard", standard, "--enable", "roof", probe=probe)
            self.assertIn("--enable", report["reason"])

    def test_missing_explicit_executable_does_not_fall_back_to_path(self):
        report = self.run_cli("inspect", "error", 2, "--openscad", str(self.root / "absent"), explicit=False)
        self.assertTrue(report["reason"])


class NativeProfileTest(unittest.TestCase):
    """Opt in with absolute paths to actual OpenSCAD builds, without the test wrapper."""

    def check_build(self, standard, executable):
        with tempfile.TemporaryDirectory(prefix="native profile ") as tmp:
            source = Path(tmp) / "ranges.scad"
            source.write_text("x=1;\n"
                              "assert(version()[0]==2026);\n"
                              "assert(version_num()==version_num(version()));\n"
                              "assert([each [3:1]]==[]);\n"
                              "assert([each [3:-1:1]]==[3,2,1]);\n"
                              "assert(x==1);\n")
            command = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", source,
                       "--standard", standard, "--openscad", executable]
            for domain, status, code in (("[1]", "no_violation", 0), ("[1,2]", "confirmed", 1)):
                with self.subTest(domain=domain):
                    proc = subprocess.run([*command, "--inputs", '{"x":' + domain + '}'],
                                          capture_output=True, text=True, timeout=90)
                    self.assertEqual(code, proc.returncode, (proc.stdout, proc.stderr))
                    report = json.loads(proc.stdout)
                    self.assertEqual(status, report["status"], report)
                    self.assertEqual(standard, report["profile"]["standard"])
                    if status == "confirmed":
                        self.assertEqual({"x": 2}, report["analysis"]["inputs"])
                        self.assertEqual(6, report["analysis"]["source"]["line"])
                        self.assertEqual("confirmed", report["replay"]["status"])

            # The million-draw boundary changed after RC1. Compare metadata
            # without materializing the vector in the symbolic machine.
            source.write_text("assert(len(rands(0,1,999999,42))==999999);\n"
                              "assert(is_undef(rands(0,1,1000000,42))==" +
                              ("true" if standard == "2026-dev" else "false") + ");")
            proc = subprocess.run(command, capture_output=True, text=True, timeout=90)
            self.assertEqual(0, proc.returncode, (proc.stdout, proc.stderr))

    def check_backends(self, standard, executable):
        from geometry_kernel import observe
        from scad_profile import select_profile

        with tempfile.TemporaryDirectory(prefix="native backends ") as tmp:
            source = Path(tmp) / "test.scad"
            ids, csg = set(), []
            for backend in ("CGAL", "Manifold"):
                with self.subTest(standard=standard, backend=backend), patch.dict(os.environ):
                    profile = select_profile(standard, executable, selected_backend=backend)
                    ids.add(profile["id"])
                    source.write_text("difference(){cube();translate([0.5,0,0])cube();}")
                    csg.append(observe(source, dict(kind="csg_complexity", maxLiterals=2)))
                    checks = [dict(kind="bounds", min=[0, 0, 0], max=[0.5, 1, 1]),
                              dict(kind="contains_box", min=[0.1]*3, max=[0.25]*3),
                              dict(kind="disjoint_box", min=[0.5]*3, max=[0.9]*3),
                              dict(kind="intersects_box", min=[0.4]*3, max=[0.9]*3),
                              dict(kind="volume", min=0.5, max=0.5)]
                    self.assertTrue(observe(source, dict(kind="all", checks=checks))["passed"])
                    self.assertFalse(observe(source, dict(checks[2], kind="intersects_box"))["passed"])
                    source.write_text("intersection(){cube();translate([1,0,0])cube();}")
                    self.assertTrue(observe(source, dict(kind="empty", dimension=3))["passed"])
                    source.write_text("intersection(){cube();translate([0.5,0,0])cube();}")
                    self.assertTrue(observe(source, checks[-1])["passed"])
                    source.write_text("difference(){cube();translate([0.00001,0,0])cube();}")
                    thin = observe(source, dict(kind="volume", min=9.8e-6, max=1.1e-5))
                    self.assertEqual(backend == "Manifold", thin["passed"], thin)
                    if backend == "Manifold":
                        command = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", source,
                                   "--standard", standard, "--openscad", executable, "--backend", backend,
                                   "--geometry-engine", "hybrid", "--geometry", json.dumps(checks[0])]
                        proc = subprocess.run(command, capture_output=True, text=True, timeout=90)
                        self.assertEqual(1, proc.returncode, (proc.stdout, proc.stderr))
                        report = json.loads(proc.stdout)
                        self.assertEqual("confirmed", report["status"])
                        self.assertEqual(profile["id"], report["geometryProfile"])
                        self.assertEqual(profile["id"], report["replay"]["profileId"])
                        metrics = report["analysis"]["metrics"]
                        self.assertEqual(0, metrics["analyticalDecisions"])
                        self.assertEqual(1, metrics["geometryFallbacks"])
            self.assertEqual(2, len(ids))
            self.assertEqual(csg[0], csg[1])

    @unittest.skipUnless(os.environ.get("USVM_TEST_OPENSCAD_RC1"), "Set USVM_TEST_OPENSCAD_RC1")
    def test_native_rc1(self):
        self.check_build("2026.11-RC1", os.environ["USVM_TEST_OPENSCAD_RC1"])
        self.check_backends("2026.11-RC1", os.environ["USVM_TEST_OPENSCAD_RC1"])

    @unittest.skipUnless(os.environ.get("USVM_TEST_OPENSCAD_DEV"), "Set USVM_TEST_OPENSCAD_DEV")
    def test_native_dev(self):
        self.check_build("2026-dev", os.environ["USVM_TEST_OPENSCAD_DEV"])
        self.check_backends("2026-dev", os.environ["USVM_TEST_OPENSCAD_DEV"])

    @unittest.skipUnless(os.environ.get("USVM_TEST_OPENSCAD_DEV"), "Set USVM_TEST_OPENSCAD_DEV")
    def test_native_experimental_features(self):
        with tempfile.TemporaryDirectory(prefix="native experiments ") as tmp:
            source = Path(tmp) / "experiment.scad"
            command = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", source,
                       "--standard", "2026-dev", "--openscad", os.environ["USVM_TEST_OPENSCAD_DEV"]]

            def run(text, *args):
                source.write_text(text)
                proc = subprocess.run([*command, *args], capture_output=True, text=True, timeout=90)
                self.assertEqual(1, proc.returncode, (proc.stdout, proc.stderr))
                report = json.loads(proc.stdout)
                self.assertEqual("confirmed", report["status"], report)
                return report

            report = run('v=[1,2]; $fe=0.1; assert(v.yx != [2,1] || fragments(10)!=24);',
                         "--enable", "vector-swizzle", "--enable", "discretization-by-error")
            self.assertEqual(["vector-swizzle", "discretization-by-error"], report["profile"]["enabled"])
            query = '{"kind":"empty","dimension":3}'
            run('roof(method="straight") square(2);', "--enable", "roof", "--geometry", query)
            lazy = run('cube();', "--enable", "lazy-union", "--geometry", query)
            self.assertEqual("native", lazy["geometryEngine"])
