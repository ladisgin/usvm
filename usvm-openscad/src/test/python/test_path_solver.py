"""Check the opt-in path solver on source programs and machine IR."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock

from source_candidates import search_candidates


UNSAT_FIXTURE = r"""#!/bin/sh
set -eu
cat >> "$0.smt2"
printf '%s\n' unsat
"""

SAT_FIXTURE = r"""#!/bin/sh
set -eu
query=$(cat)
printf '%s\n' "$query" >> "$0.smt2"
printf '%s\n' sat
case "$query" in
    *"(get-value (v0))"*) printf '((v0 (/ 5 3)))\n' ;;
esac
"""


class PathSolverTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.fixture = self.root / "solver fixture"
        self.cli = os.environ["USVM_OPENSCAD_TEST_CLI"]

    def analyze(self, *flags, condition="sin(x) + cos(x) < 1.5", domain=None, mode="interval"):
        source = self.root / "path.scad"
        source.write_text("function ok(x) = " + condition + ";")
        env = dict(os.environ, USVM_CVC5=str(self.fixture))
        proc = subprocess.run([
            self.cli, "analyze", source, "--contract", "ok", "--inputs",
            json.dumps({"x": domain or {"real": [0, 90]}}), "--trig-mode", mode,
            *([] if mode == "point" else ["--interval-max-boxes", "1"]), *flags,
        ], env=env, text=True, capture_output=True, timeout=60)
        return proc.returncode, json.loads(proc.stdout)

    def test_path_solver_requires_interval_inputs(self):
        for mode, domain in (("point", [1]), ("interval", [1]), ("taylor", {"real": [0, 90]})):
            with self.subTest(mode=mode):
                code, report = self.analyze("--path-solver", "cvc5", mode=mode, domain=domain)
                self.assertEqual((2, "error"), (code, report["status"]), report)

    def test_path_solver_rejects_native_enumeration_and_finite_series(self):
        source = self.root / "part.scad"
        source.write_text("x=1; cube(x);")
        for flags in (["--geometry-engine", "native", "--geometry", '{"kind":"nonempty","dimension":3}',
                       "--inputs", '{"x":[1]}'],
                      ["--series", '[{"x":[1]}]']):
            with self.subTest(flags=flags):
                proc = subprocess.run([self.cli, "analyze", source, "--path-solver", "z3", *flags],
                                      text=True, capture_output=True, timeout=60)
                report = json.loads(proc.stdout)
                self.assertEqual((2, "error"), (proc.returncode, report["status"]), report)
                self.assertIn("--path-solver", report["reason"])

    def test_machine_validates_path_solver_independently_of_the_frontend(self):
        scalar = {"inputs": {"x": [1]}, "goal": ["op", ">", ["var", "x"], ["lit", 0]], "pathSolver": "z3"}
        interval = dict(scalar, continuousInputs={"x": [1, 2]})
        programs = [scalar, dict(interval, trigMode="taylor"), dict(interval, pathSolver="other"), interval]
        proc = subprocess.run([self.cli, "machine-series"], check=True, text=True, capture_output=True, timeout=60,
                              input="".join(json.dumps(p) + "\n" for p in programs))
        results = [json.loads(line) for line in proc.stdout.splitlines()]
        self.assertEqual(["error", "error", "error", "no_violation"], [r["status"] for r in results])
        self.assertEqual(0, results[-1]["pathSolver"]["checks"])

    def test_retries_only_get_the_unused_part_of_the_solver_budget(self):
        program = dict(inputs={"x": [1]}, continuousInputs={"x": [1, 2]}, limits={}, pathSolver="z3")
        first = dict(status="candidate", inputs={"x": 1.5}, metrics={"boxesChecked": 1},
                     pathSolver={"remainingChecks": 12, "remainingMillis": 17})
        run = Mock(side_effect=[first, {"status": "budget_exhausted"}])
        search_candidates(program, run, lambda *_: {"status": "unconfirmed", "checked": True}, 60)
        self.assertEqual({"maxPathChecks": 12, "maxPathMillis": 17}, run.call_args.args[0]["limits"])
        self.assertEqual({}, program["limits"])

    def test_exhausted_budget_keeps_the_box_open_without_another_check(self):
        p = dict(inputs={"x": [1]}, continuousInputs={"x": [1, 2]}, intervalMaxBoxes=1, pathSolver="z3",
                 goal=["op", "!=", ["op", "*", ["var", "x"], ["lit", 3]], ["lit", 5]])
        limits = [{"maxPathChecks": 0}, {"maxPathMillis": 0}, {"maxPathChecks": 65}, {"maxPathMillis": -1}]
        proc = subprocess.run([self.cli, "machine-series"], check=True, text=True, capture_output=True, timeout=60,
                              input="".join(json.dumps(dict(p, limits=item)) + "\n" for item in limits))
        reports = [json.loads(line) for line in proc.stdout.splitlines()]
        self.assertEqual(["budget_exhausted"] * 2 + ["error"] * 2, [r["status"] for r in reports])
        for report in reports[:2]:
            self.assertEqual(0, report["pathSolver"]["checks"])
            self.assertTrue(report["pathSolver"]["budgetExhausted"])

    def test_solver_is_optional_and_failure_preserves_the_unresolved_branch(self):
        code, baseline = self.analyze()
        self.assertEqual((3, "budget_exhausted"), (code, baseline["status"]))
        self.assertNotIn("pathSolver", baseline["analysis"])
        code, report = self.analyze("--path-solver", "cvc5")
        self.assertEqual((3, "budget_exhausted"), (code, report["status"]), report)
        stats = report["analysis"]["pathSolver"]
        self.assertEqual("cvc5", stats["solver"])
        self.assertGreater(stats["checks"], 0)
        self.assertGreater(stats["unknown"], 0)
        self.assertEqual(0, stats["pruned"])
        self.assertNotIn("replay", report)

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_false_unsat_cannot_hide_a_real_failure(self):
        self.fixture.write_text(UNSAT_FIXTURE)
        self.fixture.chmod(0o755)
        code, report = self.analyze("--path-solver", "cvc5", condition="x*2 < 3", domain={"real": [1, 2]})
        self.assertIn("(check-sat)", self.fixture.with_suffix(".smt2").read_text())
        self.assertEqual((1, "confirmed"), (code, report["status"]), report)
        self.assertGreaterEqual(report["analysis"]["inputs"]["x"], 1.5)
        stats = report["analysis"]["pathSolver"]
        self.assertGreater(stats["unknown"], 0)
        self.assertEqual(0, stats["pruned"])

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_rational_hint_requires_point_and_source_replay(self):
        self.fixture.write_text(SAT_FIXTURE)
        self.fixture.chmod(0o755)
        args = dict(condition="x*3 != 5", domain={"real": [1, 2]})
        code, baseline = self.analyze(**args)
        self.assertEqual((3, "budget_exhausted"), (code, baseline["status"]), baseline)
        code, report = self.analyze("--path-solver", "cvc5", **args)
        self.assertIn("(get-value (v0))", self.fixture.with_suffix(".smt2").read_text())
        self.assertEqual((1, "confirmed"), (code, report["status"]), report)
        self.assertEqual(5 / 3, report["analysis"]["inputs"]["x"])
        self.assertGreater(report["analysis"]["metrics"]["pointsChecked"], 0)
        self.assertEqual("confirmed", report["replay"]["status"])

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_verified_unreachable_comparison_needs_no_concrete_probes(self):
        self.fixture.write_text(UNSAT_FIXTURE)
        self.fixture.chmod(0o755)
        code, report = self.analyze("--path-solver", "cvc5")
        self.assertEqual((0, "no_violation"), (code, report["status"]), report)
        stats = report["analysis"]["pathSolver"]
        self.assertEqual((1, 1), (stats["checks"], stats["pruned"]))
        metrics = report["analysis"]["metrics"]
        self.assertEqual((1, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"], metrics["forks"]))

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_a_spurious_or_out_of_bounds_model_cannot_confirm_a_violation(self):
        for value, points in (("(/ 4 3)", 4), ("3", 3)):
            with self.subTest(value=value):
                self.fixture.write_text(SAT_FIXTURE.replace("(/ 5 3)", value))
                self.fixture.chmod(0o755)
                code, report = self.analyze("--path-solver", "cvc5", condition="x*3 != 5", domain={"real": [1, 2]})
                self.assertEqual((3, "budget_exhausted"), (code, report["status"]), report)
                self.assertEqual(points, report["analysis"]["metrics"]["pointsChecked"])
                self.assertNotIn("replay", report)

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_an_unknown_positive_branch_preserves_a_negative_model(self):
        # The first query and its get-value produce a point. Its opposite is unresolved.
        self.fixture.write_text(SAT_FIXTURE.replace("query=$(cat)", (
            'if [ -f "$0.smt2" ] && grep -q get-value "$0.smt2"; then echo unknown; exit 0; fi\n'
            'query=$(cat)'
        )))
        self.fixture.chmod(0o755)
        code, report = self.analyze("--path-solver", "cvc5", condition="x*3 != 5", domain={"real": [1, 2]})
        stats = report["analysis"]["pathSolver"]
        self.assertEqual((1, 1, 0), (stats["sat"], stats["unknown"], stats["pruned"]))
        self.assertEqual((1, "confirmed"), (code, report["status"]), report)
        self.assertEqual(5 / 3, report["analysis"]["inputs"]["x"])

    @unittest.skipUnless(os.environ.get("USVM_TEST_Z3"), "set USVM_TEST_Z3 to a Z3 executable")
    def test_real_solver_on_dependent_guards_boundaries_and_geometry(self):
        source = Path(__file__).resolve().parents[1] / "resources" / "path-solver.scad"
        probe = dict(kind="disjoint_box", min=[1.5, .25, .25], max=[2, .75, .75])
        angle = {"real": [0, 90]}
        unit = {"x": {"real": [0, 1]}}
        for name, inputs, status in (
            ("conditioned", unit, "no_violation"),
            ("reachable", unit, "confirmed"),
            ("strip", unit, "confirmed"),
            ("rounded_offset", {"x": {"real": [.1, .2]}}, "confirmed"),
            ("lost_bit", {"x": {"real": [1, 2]}}, "confirmed"),
            ("different_inputs", {"a": angle, "b": angle}, "confirmed"),
            ("different_offsets", {"a": angle}, "confirmed"),
            ("mixed_finite", {"a": angle, "f": [False, True]}, "confirmed"),
            ("blocked", {"a": angle}, "no_assertions_reached"),
            ("allowed", {"a": angle}, "confirmed"),
            ("plate", {"a": angle}, "ideal_satisfied"),
            ("mixed_plate", {"a": angle}, "budget_exhausted"),
        ):
            with self.subTest(name=name):
                entry = ["--module" if name in {"blocked", "allowed", "plate", "mixed_plate"} else "--contract", name]
                if name.endswith("plate"):
                    entry += ["--geometry-engine", "ideal-csg", "--geometry", json.dumps(probe)]
                proc = subprocess.run([
                    self.cli, "analyze", source, *entry, "--inputs", json.dumps(inputs),
                    "--trig-mode", "interval", "--interval-max-boxes", "1", "--path-solver", "z3",
                ], env=dict(os.environ, USVM_Z3=os.environ["USVM_TEST_Z3"]), text=True, capture_output=True, timeout=60)
                report = json.loads(proc.stdout)
                self.assertEqual(status, report["status"], report)
                analysis = report["analysis"]
                self.assertGreater(analysis["pathSolver"]["checks"], 0)
                if name == "conditioned":
                    self.assertEqual(2, analysis["pathSolver"]["pruned"])
                    self.assertEqual(0, analysis["metrics"]["pointsChecked"])
                if status == "confirmed":
                    self.assertEqual("confirmed", report["replay"]["status"])
                if name == "strip":
                    self.assertTrue(.345 < analysis["inputs"]["x"] < .355)
