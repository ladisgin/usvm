"""Exercise the installed CLI and the KSMT real solvers with local process fixtures."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


SOLVERS = ("cvc5", "z3")
FIXTURE = r"""#!/bin/sh
set -eu
case "$SOLVER" in
    cvc5) [ "$#" -eq 1 ] && [ "$1" = --lang=smt2 ] || exit 1 ;;
    z3) [ "$#" -eq 2 ] && [ "$1" = -in ] && [ "$2" = -smt2 ] || exit 1 ;;
esac
query=$(cat)
printf '%s\n' "$query" >> "$0.smt2"
if [ "$ANSWER" = retry ]; then
    case "$query" in
        *"(sin v0)"*) ANSWER=sat ;;
        *) ANSWER=unknown ;;
    esac
fi
printf '%s\n' "$ANSWER"
case "$query" in
    *"(get-value (v0))"*) printf '((v0 %s))\n' "$VALUE" ;;
esac
"""


def probe(start):
    return dict(kind="disjoint_box", min=[start, .25], max=[start + 1, .75])


@unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
class OpenSolversTest(unittest.TestCase):
    def run_cli(self, solver, *, scalar=False, geometry=None, answer="unsat", value="90",
                flags=(), expected=(3, "budget_exhausted"), shift="sin(a), 0", bounds=(0, 180),
                body=None, boxes=1):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            model = root / "angle.scad"
            if scalar:
                model.write_text("function ok(a) = sin(a) <= 1;")
                entry = ["--contract", "ok", "--trig-check", solver]
            else:
                body = body or "translate([" + shift + "]) square(1);"
                model.write_text("module part(a) {" + body + "}")
                entry = ["--module", "part", "--geometry-engine", "ideal-csg",
                         "--geometry", json.dumps(geometry or probe(1.5))]
                if solver:
                    entry.extend(["--ideal-solver", solver])

            fixture = root / "solver fixture"
            if answer is not None:
                fixture.write_text(FIXTURE)
                fixture.chmod(0o755)
            env = dict(os.environ, SOLVER=solver or "", ANSWER=answer or "", VALUE=value)
            for name in SOLVERS:
                env["USVM_" + name.upper()] = str(fixture if name == solver else root / "unavailable")
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", model, *entry,
                "--inputs", json.dumps({"a": {"real": bounds}}), "--trig-mode", "interval",
                "--interval-max-boxes", str(boxes), *flags,
            ], env=env, capture_output=True, text=True, timeout=60)
            result = json.loads(proc.stdout)
            self.assertEqual(expected, (proc.returncode, result["status"]), result)
            self.assertNotIn("replay", result)
            capture = fixture.with_suffix(".smt2")
            return result.get("analysis", {}), capture.read_text() if capture.exists() else ""

    def check_dialect(self, solver, query):
        self.assertIn("(sin ", query)
        if solver == "cvc5":
            self.assertIn("(set-logic QF_NRAT)", query)
            self.assertIn("real.pi", query)
        else:
            self.assertIn("(set-logic ALL)", query)
            self.assertIn("(set-option :smt.arith.nl.transcendental true)", query)
            self.assertIn(" pi", query)
            self.assertNotIn("real.pi", query)

    def test_rational_candidate_replayed_without_changing_coverage(self):
        baseline, _ = self.run_cli(None)
        for solver, value, degrees in (("cvc5", "90", 90.0), ("z3", "(/ 121 2)", 60.5)):
            with self.subTest(solver=solver):
                result, query = self.run_cli(solver, answer="sat", value=value)
                self.check_dialect(solver, query)
                self.assertIn("(get-value (v0))", query)
                self.assertIn("(set-option :produce-models true)", query)
                self.assertEqual(baseline["idealCoverage"], result["idealCoverage"])
                report = result["idealSolver"]
                self.assertEqual(solver, report["solver"])
                self.assertNotIn("precision", report)
                self.assertEqual({"a": degrees}, report["witness"])
                self.assertEqual("violated", report["observation"]["relation"])
                self.assertEqual(1, result["metrics"]["pointsChecked"])
                self.assertEqual(0, result["metrics"]["geometryEvaluations"])

    def test_path_bounds_constrain_even_constant_geometry(self):
        # The fixture offers a=1.5 to both branches. The first must reject
        # this out-of-region point even though a global replay would violate.
        args = dict(body="if(a < 1.5) square(1); else translate([1,0]) square(1);",
                    bounds=(1, 2), boxes=6, expected=(1, "ideal_mixed"))
        baseline, _ = self.run_cli(None, **args)
        for solver in SOLVERS:
            with self.subTest(solver=solver):
                result, smt = self.run_cli(solver, **args, answer="sat", value="(/ 3 2)")
                self.assertEqual(baseline["idealCoverage"], result["idealCoverage"])
                report = result["idealSolver"]
                left, contact = report["regions"]
                self.assertLess(left["domain"][1], 1.5)
                self.assertEqual("Model outside the input domain", left["reason"])
                self.assertNotIn("point", left)
                self.assertEqual([1.5, 1.5], contact["domain"])
                self.assertEqual({"a": 1.5}, contact["witness"])
                self.assertEqual(contact["witness"], report["witness"])
                self.assertEqual(1, result["metrics"]["pointsChecked"])
                self.assertEqual(2, result["metrics"]["solverBoxChecks"])
                self.assertIn("(<= v0 (/ 6755399441055743 4503599627370496))", smt)
                self.assertIn("(<= (/ 3 2) v0)", smt)

    def test_partial_path_unsat_does_not_prove_other_paths(self):
        result, _ = self.run_cli("cvc5", body="if(a < 1.5) square(a); else square(3);",
                                 bounds=(1, 2), boxes=3)
        self.assertFalse(result["idealCoverage"]["complete"])
        self.assertEqual("unknown", result["idealSolver"]["status"])
        regions = result["idealSolver"]["regions"]
        self.assertEqual(["unsat"], [r["status"] for r in regions])
        self.assertNotIn("witness", result["idealSolver"])

    def test_mixed_wave_and_two_offsets_cannot_use_radian_substitution(self):
        result, smt = self.run_cli("cvc5", shift="sin(a) + ((a+1) - (a/2)), 0",
                                   answer="retry", bounds=(.125, 60))
        self.assertIn("(sin ", smt)
        self.assertNotIn("(sin v0)", smt)
        self.assertNotIn("radianStatus", result["idealSolver"])

    def test_contact_is_not_a_witness(self):
        for solver in SOLVERS:
            with self.subTest(solver=solver):
                result, _ = self.run_cli(solver, answer="sat", geometry=probe(2), expected=(0, "ideal_satisfied"))
                report = result["idealSolver"]
                self.assertNotIn("witness", report)
                self.assertEqual(1, result["metrics"]["pointsChecked"])
                if solver == "z3":
                    self.assertEqual("unknown", report["status"])

    def test_unsat_does_not_complete_coverage(self):
        for solver in SOLVERS:
            with self.subTest(solver=solver):
                result, query = self.run_cli(solver)
                self.assertNotIn("get-value", query)
                self.assertFalse(result["idealCoverage"]["complete"])
                self.assertEqual("unsat", result["idealSolver"]["status"])
                self.assertEqual(0, result["metrics"]["pointsChecked"])

    def test_failed_checks_never_supply_a_point(self):
        for solver, answer in (("cvc5", None), ("z3", "unknown"), ("cvc5", "unsat\nsat")):
            with self.subTest(solver=solver, answer=answer):
                result, query = self.run_cli(solver, answer=answer)
                self.assertNotIn("get-value", query)
                self.assertEqual("unknown", result["idealSolver"]["status"])
                self.assertNotIn("witness", result["idealSolver"])
                self.assertEqual(0, result["metrics"]["pointsChecked"])

    def test_invalid_solver_options_are_rejected_before_launch(self):
        for kwargs in (dict(flags=("--dreal-precision", "0.1")), dict(flags=("--trig-check", "z3")),
                       dict(geometry=dict(kind="nonempty", dimension=2))):
            with self.subTest(**kwargs):
                _, query = self.run_cli("cvc5", expected=(2, "error"), **kwargs)
                self.assertEqual("", query)

    def test_scalar_interval_and_taylor_require_unsat(self):
        for solver in SOLVERS:
            for flags in ((), ("--trig-mode", "taylor", "--taylor-terms", "3")):
                with self.subTest(solver=solver, flags=flags):
                    result, query = self.run_cli(solver, scalar=True, flags=flags, expected=(0, "no_violation"))
                    self.check_dialect(solver, query)
                    self.assertEqual({"UNSAT": 1}, result["theoryAnswers"])
                    self.assertNotIn("get-value", query)
            for answer in ("unknown", "sat", "unsat\nsat"):
                with self.subTest(solver=solver, answer=answer):
                    result, _ = self.run_cli(solver, scalar=True, answer=answer, expected=(3, "unsupported"))
                    expected = "SAT" if solver == "cvc5" and answer == "sat" else "UNKNOWN"
                    self.assertEqual({expected: 1}, result["theoryAnswers"])

    def test_out_of_range_model_cannot_round_into_the_domain(self):
        result, _ = self.run_cli("cvc5", answer="sat", value="180.00000000000000001")
        report = result["idealSolver"]
        self.assertEqual("Model outside the input domain", report["reason"])
        self.assertEqual(2, report["checks"])
        self.assertNotIn("point", report)
        self.assertEqual(0, result["metrics"]["pointsChecked"])

    def test_symbolic_model_needs_a_separate_equality_check(self):
        result, query = self.run_cli("z3", answer="sat", value="pi")
        report = result["idealSolver"]
        self.assertEqual(3, report["checks"])
        self.assertIn("(assert (= v0 90))", query)
        self.assertEqual("unknown", report["domainStatus"])
        self.assertEqual("sat", report["rawDomainStatus"])
        self.assertEqual("unknown", report["pointStatus"])
        self.assertEqual("sat", report["rawPointStatus"])
        self.assertEqual("unknown", report["status"])
        self.assertEqual("equality", report["candidateSource"])
        self.assertEqual({"a": 90}, report["witness"])

    def test_budget_exhaustion_prevents_a_witness(self):
        base, _ = self.run_cli(None)
        recorded, _ = self.run_cli("cvc5")
        for steps in (base["metrics"]["steps"], recorded["metrics"]["steps"] + 1):
            with self.subTest(steps=steps):
                result, _ = self.run_cli("cvc5", answer="sat", flags=("--max-steps", str(steps)))
                self.assertEqual(base["idealCoverage"], result["idealCoverage"])
                report = result["idealSolver"]
                self.assertNotIn("witness", report)
                self.assertIn("Budget exhausted", report["reason"])

    def test_radian_model_is_converted_and_replayed(self):
        for solver in SOLVERS:
            with self.subTest(solver=solver):
                result, query = self.run_cli(solver, answer="retry", value="(/ 3 4)")
                self.assertIn("(sin v0)", query)
                report = result["idealSolver"]
                self.assertEqual("radian_model", report["candidateSource"])
                self.assertEqual("unknown", report["domainStatus"])
                self.assertEqual("sat", report["rawRadianStatus"])
                self.assertEqual("sat" if solver == "cvc5" else "unknown", report["radianStatus"])
                self.assertEqual(3, report["checks"])
                self.assertAlmostEqual(42.97183463, report["witness"]["a"])
                self.assertEqual("violated", report["observation"]["relation"])

    def test_radian_retry_excludes_mixed_coordinates_and_transformed_angles(self):
        for shift in ("sin(a), a", "sin(a), a*a", "sin(a), 2*a", "sin(2*a), 0"):
            with self.subTest(shift=shift):
                result, query = self.run_cli("cvc5", answer="retry", shift=shift, bounds=(.125, 60))
                self.assertNotIn("(sin v0)", query)
                report = result["idealSolver"]
                self.assertEqual("unknown", report["domainStatus"])
                self.assertNotIn("radianStatus", report)
                self.assertNotIn("witness", report)

    def test_outside_radian_model_cannot_round_to_an_endpoint(self):
        for bounds, value in (((0, 90), "1.570796326794896620"), ((-90, 0), "(- 1.570796326794896620)")):
            with self.subTest(bounds=bounds):
                expected = (3, "budget_exhausted") if bounds[0] == 0 else (0, "ideal_satisfied")
                result, _ = self.run_cli("cvc5", answer="retry", value=value, bounds=bounds, expected=expected)
                report = result["idealSolver"]
                self.assertEqual("sat", report["radianStatus"])
                self.assertNotIn("candidateSource", report)
                self.assertNotIn("point", report)
                self.assertEqual(0, result["metrics"]["pointsChecked"])
