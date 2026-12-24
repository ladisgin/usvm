"""End-to-end KSMT/MathSAT checks through the installed OpenSCAD CLI."""

import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


PLATE = "translate([sin(a), 0]) square(1);"
MATHSAT = ("--ideal-solver", "mathsat")
NATIVE = os.environ.get("USVM_TEST_MATHSAT")


def probe(start, kind="disjoint_box"):
    return dict(kind=kind, min=[start, .25], max=[start+1, .75])


@unittest.skipUnless(os.name == "posix", "requires executable shell fixtures")
class MathSatTest(unittest.TestCase):
    def run_cli(self, *, body=PLATE, contract=None, geometry=None, domain=(0, 180), options=MATHSAT,
                answer="unsat", native=None, expected=(3, "budget_exhausted")):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            model = root / "angle.scad"
            model.write_text("function ok(a) = " + contract + ";" if contract else "module part(a) { " + body + " }")
            solver = root / "solver fixture"
            capture = root / "input"
            if answer is not None and not native:
                solver.write_text('#!/bin/sh\nset -eu\n[ "$1" = -input=smt2 ]\n'
                                  'cat >> "$CAPTURE"\ncat "$0.answer"\n')
                solver.chmod(0o755)
                solver.with_suffix(".answer").write_text(answer + "\n")
            entry = ["--contract", "ok"] if contract else [
                "--module", "part", "--geometry-engine", "ideal-csg", "--geometry", json.dumps(geometry or probe(1.5)),
            ]
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", model, *entry,
                "--trig-mode", "interval", "--inputs", json.dumps({"a": {"real": domain}}),
                "--interval-max-boxes", "1", *options,
            ], env=dict(os.environ, USVM_MATHSAT=native or str(solver), CAPTURE=str(capture)),
                capture_output=True, text=True, timeout=80)
            result = json.loads(proc.stdout)
            self.assertEqual(expected, (proc.returncode, result["status"]), result)
            self.assertNotIn("replay", result)
            return result.get("analysis", {}), capture.read_text() if capture.exists() else ""

    def test_symbolic_angle_and_point_have_separate_checks(self):
        baseline, _ = self.run_cli(options=())
        result, query = self.run_cli(answer="sat", options=(*MATHSAT, "--interval-trace", "3"))
        self.assertEqual(baseline["idealCoverage"], result["idealCoverage"])
        self.assertEqual(["box", "solver_box", "point"], [entry["kind"] for entry in result["intervalTrace"]])
        self.assertEqual(2, query.count("(set-logic QF_NRAT)"))
        self.assertIn("(sin (/ (* v0 pi) 180))", query)
        self.assertIn("(= v0 90)", query)
        self.assertNotIn("get-value", query)
        self.assertEqual({"a": 90.0}, result["idealSolver"]["witness"])
        metrics = result["metrics"]
        self.assertEqual((1, 1, 1, 0), (metrics["boxesChecked"], metrics["solverBoxChecks"],
                                        metrics["pointsChecked"], metrics["geometryEvaluations"]))

    def test_false_positive_at_contact_does_not_supply_a_witness(self):
        result, _ = self.run_cli(geometry=probe(2), answer="sat", expected=(0, "ideal_satisfied"))
        self.assertEqual("sat", result["idealSolver"]["pointStatus"])
        self.assertNotIn("witness", result["idealSolver"])

    def test_cosine_is_translated_to_sine_with_exact_pi(self):
        geometry = dict(kind="disjoint_box", min=[.25, .25, 2.5], max=[1, 1, 3.5])
        result, query = self.run_cli(body="cube([2,2,2+cos(2*a)]);", geometry=geometry, domain=(-45, 45))
        self.assertIn("(sin (- (/ pi 2) (/ (* (* v0 2) pi) 180)))", query)
        self.assertNotIn("(cos ", query)
        self.assertEqual("unsat", result["idealSolver"]["status"])
        self.assertFalse(result["idealCoverage"]["complete"])

    def test_invalid_responses_and_missing_solver(self):
        for answer in (None, "unknown", '(error "unknown symbol")\nsat', "unsat\nsat"):
            with self.subTest(answer=answer):
                result, _ = self.run_cli(answer=answer)
                self.assertEqual("unknown", result["idealSolver"]["status"])
                self.assertNotIn("witness", result["idealSolver"])
                self.assertEqual(0, result["metrics"]["pointsChecked"])
        _, query = self.run_cli(options=(*MATHSAT, "--dreal-precision", "0.1"), expected=(2, "error"))
        self.assertEqual("", query)

    def test_budget_before_or_during_provenance_is_not_unsupported(self):
        case = dict(geometry=probe(2), expected=(0, "ideal_satisfied"))
        baseline, _ = self.run_cli(**case, options=())
        for extra in (0, 1):
            with self.subTest(extra=extra):
                steps = baseline["metrics"]["steps"] + extra
                result, query = self.run_cli(**case, options=(*MATHSAT, "--max-steps", str(steps)))
                self.assertEqual("", query)
                self.assertEqual(baseline["idealCoverage"], result["idealCoverage"])
                self.assertEqual(steps, result["metrics"]["steps"])
                self.assertEqual("unknown", result["idealSolver"]["status"])
                self.assertIn("Budget exhausted", result["idealSolver"]["reason"])
                self.assertEqual(0, result["idealSolver"]["checks"])

    def test_replay_exhaustion_does_not_falsify_a_real_answer(self):
        recorded, _ = self.run_cli(answer="unsat")
        steps = recorded["metrics"]["steps"] + 1
        result, _ = self.run_cli(answer="sat", options=(*MATHSAT, "--max-steps", str(steps)))
        answer = result["idealSolver"]
        self.assertEqual("sat", answer["status"])
        self.assertIn("Budget exhausted", answer["reason"])
        self.assertNotIn("witness", answer)

    def test_range_check_and_unknown(self):
        for answer, expected, key in (("unsat", (0, "no_violation"), "UNSAT"),
                                      ("sat", (3, "unsupported"), "SAT"),
                                      ("unknown", (3, "unsupported"), "UNKNOWN")):
            with self.subTest(answer=answer):
                result, query = self.run_cli(contract="sin(a) <= 1", options=("--trig-check", "mathsat"),
                                             answer=answer, expected=expected)
                self.assertIn("(sin v0)", query)
                self.assertIn("(/ (* 180 pi) 180)", query)
                self.assertEqual({key: 1}, result["theoryAnswers"])
                if key == "UNKNOWN":
                    self.assertEqual({"MathSAT returned unknown": 1}, result["theoryUnknownReasons"])
                else:
                    self.assertNotIn("theoryUnknownReasons", result)

    def test_tangent_range_avoids_symbolic_division(self):
        result, query = self.run_cli(contract="tan(a) < 2", domain=(120, 150),
                                     options=("--trig-check", "mathsat"), expected=(0, "no_violation"))
        self.assertIn("(sin (- (/ pi 2) v0))", query)
        self.assertNotIn("(tan ", query)
        self.assertNotIn("(/ (sin", query)
        self.assertEqual({"UNSAT": 1}, result["theoryAnswers"])

    @unittest.skipUnless(NATIVE, "set USVM_TEST_MATHSAT to the MathSAT 5.6.20 launcher")
    def test_native_subdomain_search_without_a_transcendental_model(self):
        # Only an interior interval to the right of the midpoint violates the property.
        geometry = dict(kind="disjoint_box", min=[3, .0625], max=[3.125, .125])
        result, _ = self.run_cli(body="translate([a,0]) square(0.25);", geometry=geometry,
                                 domain=(0, 4), native=NATIVE)
        answer = result["idealSolver"]
        self.assertEqual("sat", answer["domainStatus"])
        self.assertGreater(answer["checks"], 4)
        self.assertEqual({"a": 3.0}, answer["witness"])

    @unittest.skipUnless(NATIVE, "set USVM_TEST_MATHSAT to the MathSAT 5.6.20 launcher")
    def test_native_angular_geometry(self):
        safe, _ = self.run_cli(geometry=probe(2), native=NATIVE, expected=(0, "ideal_satisfied"))
        self.assertEqual("unsat", safe["idealSolver"]["status"])
        self.assertEqual(0, safe["metrics"]["pointsChecked"])
        for start, kind, points in ((1.5, "disjoint_box", [90]), (1, "intersects_box", [0, 180])):
            with self.subTest(kind=kind):
                result, _ = self.run_cli(geometry=probe(start, kind), native=NATIVE)
                answer = result["idealSolver"]
                self.assertIn(answer["witness"]["a"], points)
                self.assertEqual("sat", answer["pointStatus"])
                self.assertEqual("violated", answer["observation"]["relation"])
                self.assertEqual(0, result["metrics"]["geometryEvaluations"])
                self.assertFalse(result["idealCoverage"]["complete"])

    @unittest.skipUnless(NATIVE, "set USVM_TEST_MATHSAT to the MathSAT 5.6.20 launcher")
    def test_native_enclosure_and_taylor(self):
        for flags in ((), ("--trig-mode", "taylor", "--taylor-terms", "3")):
            result, _ = self.run_cli(contract="sin(a) <= 1", domain=(-180, 180), native=NATIVE,
                                     options=(*flags, "--trig-check", "mathsat"), expected=(0, "no_violation"))
            self.assertEqual({"UNSAT": 1}, result["theoryAnswers"])
