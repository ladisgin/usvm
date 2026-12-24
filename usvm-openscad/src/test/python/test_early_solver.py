"""Check when one-input ideal CSG queries run and which paths can use their answers."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


EARLY = "--ideal-solver-early"
TIMING = "--ideal-solver-timing"
PROBE = dict(kind="disjoint_box", min=[1.25, .25], max=[2.25, .75])
FIXTURE = r"""#!/bin/sh
set -eu
query=$(cat)
printf '%s\n' "$query" >> "$0.smt2"
printf '%s\n' "$ANSWER"
case "$query" in
    *"(get-value (v0))"*) printf '((v0 %s))\n' "$VALUE" ;;
esac
"""


class EarlySolverTest(unittest.TestCase):
    def setUp(self):
        self.cli = os.environ["USVM_OPENSCAD_TEST_CLI"]

    def analyze(self, *flags, solver="cvc5", boxes=1, body="square([x,1]);", probe=PROBE,
                inputs=None, answer="sat", value="(/ 3 2)", invalid=False):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "part.scad"
            source.write_text("module part(x) {" + body + "}")
            fixture = Path(tmp) / "solver fixture"
            fixture.write_text(FIXTURE)
            fixture.chmod(0o755)
            env = dict(os.environ, USVM_CVC5=str(fixture), ANSWER=answer, VALUE=value)
            cmd = [self.cli, "analyze", source, "--module", "part",
                   "--inputs", json.dumps(inputs or {"x": {"real": [1, 2]}}),
                   "--geometry-engine", "ideal-csg", "--geometry", json.dumps(probe),
                   "--trig-mode", "interval", "--interval-max-boxes", str(boxes), "--interval-trace", "32"]
            if solver:
                cmd.extend(["--ideal-solver", solver])
            proc = subprocess.run([*cmd, *flags], env=env, capture_output=True, text=True, timeout=60)
            report = json.loads(proc.stdout)
            capture = fixture.with_suffix(".smt2")
            smt = capture.read_text() if capture.exists() else ""
            if invalid:
                self.assertEqual((2, "error"), (proc.returncode, report["status"]), report)
                self.assertEqual("", smt)
                return report, smt
            self.assertIn(proc.returncode, (0, 1, 3), report)
            self.assertNotIn("replay", report)
            return report["analysis"], smt

    def test_cli_requires_a_supported_solver_and_one_continuous_box_probe(self):
        for flag in (EARLY, TIMING):
            with self.subTest(flag=flag):
                report, _ = self.analyze(flag, solver=None, invalid=True)
                self.assertIn(flag, report["reason"])
                self.analyze(flag, inputs={"x": {"real": [1, 2]}, "y": {"real": [1, 2]}}, invalid=True)
                self.analyze(flag, probe=dict(kind="nonempty", dimension=2), invalid=True)

    def test_machine_ir_also_validates_both_flags(self):
        base = dict(inputs={"x": [1]}, continuousInputs={"x": [1, 2]}, idealCsgContract=PROBE, goal=["lit", []])
        programs = []
        for field in ("idealSolverEarly", "idealSolverTiming"):
            programs.append({**base, field: True})
            programs.extend({**base, field: value, "idealSolver": {"solver": "cvc5"}}
                            for value in ("true", 1, False, None))
        proc = subprocess.run([self.cli, "machine-series"], check=True, capture_output=True, text=True, timeout=60,
                              input="".join(json.dumps(p) + "\n" for p in programs))
        reports = [json.loads(line) for line in proc.stdout.splitlines()]
        self.assertEqual(["error"] * len(programs), [r["status"] for r in reports])
        for ir, report in zip(programs, reports):
            self.assertIn("idealSolverEarly" if "idealSolverEarly" in ir else "idealSolverTiming", report["reason"])

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_only_early_mode_replays_before_subdivision(self):
        plain, _ = self.analyze(boxes=4)
        late, _ = self.analyze(TIMING, boxes=4)
        early, smt = self.analyze(EARLY, TIMING, boxes=4)
        self.assertNotIn("timing", plain["idealSolver"])
        self.assertNotIn("firstQueryMillis", plain["idealSolver"])
        self.assertNotIn("witnessMillis", plain["idealSolver"])
        self.assertEqual(plain["idealCoverage"], late["idealCoverage"])
        self.assertEqual(plain["idealCoverage"], early["idealCoverage"])
        self.assertIn("(check-sat)", smt)
        self.assertIn("(get-value (v0))", smt)
        self.assertEqual("early", early["idealSolver"]["timing"])
        self.assertEqual(1, early["idealSolver"]["regions"][0]["boxIndex"])
        self.assertEqual(1, early["idealSolver"]["boxesAtWitness"])
        self.assertGreater(late["idealSolver"]["boxesAtWitness"], 1)
        for analysis in (early, late):
            solver = analysis["idealSolver"]
            self.assertEqual({"x": 1.5}, solver["witness"])
            self.assertEqual("violated", solver["observation"]["relation"])
            self.assertEqual(solver["boxesAtFirstQuery"], solver["boxesAtWitness"])
            self.assertGreaterEqual(solver["firstQueryMillis"], 0)
            self.assertGreaterEqual(solver["witnessMillis"], solver["firstQueryMillis"])
            self.assertGreaterEqual(analysis["metrics"]["steps"], solver["stepsAtWitness"])
            trace = analysis["intervalTrace"]
            point = next(i for i, event in enumerate(trace) if event["kind"] == "point")
            self.assertEqual(solver["boxesAtWitness"], sum(e["kind"] == "box" for e in trace[:point]))

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_model_on_another_branch_cannot_be_replayed_for_the_left_tree(self):
        # At x=2 the right square violates the property. The undecided left
        # tree must reject this proposal before a global replay can accept it.
        body = "if (x <= 1.5) square([x,1]); else square(3);"
        early, smt = self.analyze(EARLY, TIMING, body=body, boxes=2, value="2")
        solver = early["idealSolver"]
        self.assertIn("(get-value (v0))", smt)
        self.assertNotIn("witness", solver)
        self.assertNotIn("witnessMillis", solver)
        self.assertEqual(0, early["metrics"]["pointsChecked"])
        self.assertTrue(solver["regions"])
        for region in solver["regions"]:
            self.assertLessEqual(region["domain"][1], 1.5)
            self.assertNotIn("point", region)
        self.assertFalse(early["idealCoverage"]["complete"])

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_local_unsat_does_not_certify_either_side_of_an_unresolved_box(self):
        body = "if (x < 1.5) square([x,1]); else square([3-x,1]);"
        plain, _ = self.analyze(solver=None, body=body, boxes=6)
        early, smt = self.analyze(EARLY, body=body, answer="unsat", boxes=6)
        solver = early["idealSolver"]
        self.assertIn("(check-sat)", smt)
        self.assertNotIn("get-value", smt)
        self.assertNotIn("witness", solver)
        self.assertNotIn("firstQueryMillis", solver)
        self.assertEqual(plain["idealCoverage"], early["idealCoverage"])
        self.assertEqual(plain["status"], early["status"])

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_unsupported_tree_keeps_running_interval_coverage(self):
        args = dict(body="union(){cube([x,1,1]); translate([10,0,0]) cylinder(h=1,r=1,$fn=8);}",
                    probe=dict(kind="disjoint_box", min=[1.25,.25,.25], max=[2.25,.75,.75]), boxes=4)
        plain, _ = self.analyze(solver=None, **args)
        early, smt = self.analyze(EARLY, TIMING, **args)
        solver = early["idealSolver"]
        self.assertEqual("", smt)
        self.assertEqual(0, solver["checks"])
        self.assertNotIn("firstQueryMillis", solver)
        self.assertTrue(any(r["status"] == "unsupported" for r in solver["regions"]))
        self.assertGreater(early["metrics"]["boxesChecked"], 1)
        self.assertNotIn("solverBoxChecks", early["metrics"])
        self.assertEqual(plain["metrics"]["steps"], early["metrics"]["steps"])
        self.assertEqual(plain["idealCoverage"], early["idealCoverage"])
        self.assertEqual(plain["status"], early["status"])

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_single_box_can_check_the_right_branch_including_its_boundary(self):
        args = dict(body="if (x < 1.5) square(1); else square([3-x,1]);")
        late, _ = self.analyze(**args)
        early, smt = self.analyze(EARLY, TIMING, **args)
        self.assertNotIn("witness", late["idealSolver"])
        self.assertEqual(late["idealCoverage"], early["idealCoverage"])
        solver = early["idealSolver"]
        self.assertEqual({"x": 1.5}, solver["witness"])
        self.assertEqual([[1.5, 2.0]], [r["domain"] for r in solver["regions"]])
        self.assertIn("(<= (/ 3 2) v0)", smt)
        self.assertEqual((1, 2), (solver["boxesAtWitness"], early["metrics"]["solverBoxChecks"]))

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_equality_guard_never_bridges_the_excluded_singleton(self):
        body = "if (x != 1.5) square([x,1]); else square(3);"
        early, smt = self.analyze(EARLY, body=body)
        self.assertIn("(check-sat)", smt)
        self.assertNotIn("witness", early["idealSolver"])
        self.assertEqual(0, early["metrics"]["pointsChecked"])
        for region in early["idealSolver"]["regions"]:
            lo, hi = region["domain"]
            self.assertTrue(hi < 1.5 or lo > 1.5)

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_provenance_retry_and_point_replay_leave_the_observation_unchanged(self):
        args = dict(body="translate([sin(x),0]) square(1);", inputs={"x": {"real": [0, 90]}},
                    probe=dict(kind="disjoint_box", min=[1.5, .25], max=[2, .75]), value="90")
        baseline, _ = self.analyze(solver=None, **args)
        early, smt = self.analyze(EARLY, **args)
        self.assertIn("(sin ", smt)
        self.assertEqual({"x": 90}, early["idealSolver"]["witness"])
        self.assertEqual(baseline["idealCoverage"], early["idealCoverage"])
        self.assertEqual(["box", "solver_box", "point"], [t["kind"] for t in early["intervalTrace"]])

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_failed_replay_and_unknown_do_not_close_a_box(self):
        for answer, value in (("sat", "1"), ("unknown", "1")):
            with self.subTest(answer=answer):
                result, _ = self.analyze(EARLY, TIMING, answer=answer, value=value)
                self.assertFalse(result["idealCoverage"]["complete"])
                self.assertNotIn("witness", result["idealSolver"])
                self.assertNotIn("witnessMillis", result["idealSolver"])

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_exhaustion_in_the_provenance_pass_is_not_an_unsupported_tree(self):
        args = dict(body="translate([sin(x),0]) square(1);", inputs={"x": {"real": [0, 90]}},
                    probe=dict(kind="disjoint_box", min=[1.5, .25], max=[2, .75]))
        baseline, _ = self.analyze(solver=None, **args)
        cap = baseline["metrics"]["steps"] + 1
        early, smt = self.analyze(EARLY, TIMING, "--max-steps", str(cap), **args)
        self.assertEqual("", smt)
        self.assertEqual(cap, early["metrics"]["steps"])
        self.assertEqual("budget_exhausted", early["intervalTrace"][-1]["status"])
        solver = early["idealSolver"]
        self.assertEqual("unknown", solver["status"])
        self.assertIn("budget", solver["reason"].lower())
        self.assertEqual("unknown", solver["regions"][0]["status"])
        self.assertNotIn("firstQueryMillis", solver)

    @unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
    def test_numeric_and_spatial_queries_use_separate_guards_and_counters(self):
        # The numerical UNSAT is also checked by the local verifier.
        body = "if (sin(x)+cos(x) >= 1.5) square(3); else square([x+1,1]);"
        args = dict(body=body, inputs={"x": {"real": [0, 90]}},
                    probe=dict(kind="disjoint_box", min=[45, .25], max=[46, .75]), answer="unsat")
        analysis, script = self.analyze(EARLY, "--path-solver", "cvc5", **args)
        self.assertEqual(1, analysis["pathSolver"]["pruned"])
        self.assertEqual(1, analysis["idealSolver"]["checks"])
        self.assertEqual("unsat", analysis["idealSolver"]["regions"][0]["status"])
        self.assertFalse(analysis["idealCoverage"]["complete"])
        self.assertNotIn("witness", analysis["idealSolver"])
        self.assertEqual(analysis["pathSolver"]["checks"] + 1, script.count("(check-sat)"))
