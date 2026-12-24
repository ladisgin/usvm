"""Run the installed OpenSCAD frontend and KSMT bridge with a local dReal protocol fixture."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


BODY = "cube([2, 2, x*x]);"
SELECT = ("--ideal-solver", "dreal")
FIXTURE = """#!/bin/sh
set -eu
printf '%s\\n' "$@" >> "$0.args"
cat "$4" >> "$0.smt2"
cat "$0.answer"
"""


def delta(box):
    return f"delta-sat with delta = 1e-06\nv0 : [{box}]\n"


def probe(lower):
    return dict(kind="disjoint_box", min=[.25, .25, lower], max=[1, 1, 2.5])


@unittest.skipUnless(os.name == "posix", "requires an executable shell fixture")
class IdealDRealTest(unittest.TestCase):
    def execute(self, answer, *, options=SELECT, body=BODY, geometry=None,
                engine="ideal-csg", inputs=None, expected=(3, "budget_exhausted"), native=None):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            model = root / "height.scad"
            model.write_text("module part(x) {" + body + "}")
            solver = root / "solver fixture"
            if answer is not None:
                solver.write_text(FIXTURE)
                solver.chmod(0o755)
                solver.with_suffix(".answer").write_text(answer)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", model, "--module", "part",
                "--inputs", json.dumps(inputs or {"x": {"real": [1, 2]}}),
                "--geometry-engine", engine, "--geometry", json.dumps(geometry or probe(2)),
                "--trig-mode", "interval", "--interval-max-boxes", "1", *options,
            ], env=dict(os.environ, USVM_DREAL=native or str(solver)), text=True, capture_output=True, timeout=60)
            result = json.loads(proc.stdout)
            self.assertEqual(expected, (proc.returncode, result["status"]), result)
            self.assertNotIn("replay", result)
            args = solver.with_suffix(".args")
            if args.exists():
                precision, value, model_option, query = args.read_text().splitlines()
                self.assertEqual(("--precision", "--model", ".smt2"), (precision, model_option, Path(query).suffix))
                self.assertEqual(float(value), result["analysis"]["idealSolver"]["precision"])
                return result["analysis"], solver.with_suffix(".smt2").read_text()
            return result.get("analysis"), None

    def check(self, answer, status, points=0, *, precision=1e-6, **kwargs):
        analysis, smt = self.execute(answer, **kwargs)
        self.assertFalse(analysis["idealCoverage"]["complete"])
        metrics = analysis["metrics"]
        self.assertEqual((1, points, 0), (metrics["boxesChecked"], metrics["pointsChecked"],
                                          metrics["geometryEvaluations"]))
        report = analysis["idealSolver"]
        self.assertEqual(("dreal", precision, status), (report["solver"], report["precision"], report["status"]))
        if status != "delta-sat":
            self.assertNotIn("interval", report)
            self.assertNotIn("witness", report)
        if status == "unsupported" or answer is None:
            self.assertIsNone(smt)
        else:
            self.assertIn("(set-logic QF_NRA)", smt)
            self.assertIn("(declare-fun v0 () Real)", smt)
            self.assertIn("(<= 1.0 v0)", smt)
            self.assertIn("(<= v0 2.0)", smt)
            self.assertIn("(* v0 v0)", smt)
            self.assertEqual(1, smt.count("(check-sat)"))
        return report, smt

    def test_candidate_checked_on_original_program(self):
        answer = delta("1.5, 1.5")
        report, smt = self.check(answer, "delta-sat", 1)
        self.assertEqual([1.5, 1.5], report["interval"])
        self.assertEqual({"x": 1.5}, report["witness"])
        self.assertIn("(< 2.0 ", smt)
        # x*x equals the lower face exactly. The delta relaxation may admit
        # this point, but the ideal solids share no positive volume there.
        contact, smt = self.check(answer, "delta-sat", 1, geometry=probe(2.25))
        self.assertIn("(< 2.25 ", smt)
        self.assertNotIn("witness", contact)

    @unittest.skipUnless(os.environ.get("USVM_TEST_DREAL"), "set USVM_TEST_DREAL to a dReal 4 executable")
    def test_native_dreal_finds_a_violation_and_confirms_an_impossible_overlap(self):
        native = os.environ["USVM_TEST_DREAL"]
        mixed, _ = self.execute(None, native=native)
        answer = mixed["idealSolver"]
        self.assertEqual("delta-sat", answer["status"])
        x = answer["witness"]["x"]
        self.assertTrue(1 <= x <= 2 and x * x > 2)
        self.assertEqual("violated", answer["observation"]["relation"])
        self.assertEqual(1, mixed["metrics"]["pointsChecked"])
        self.assertEqual(0, mixed["metrics"]["geometryEvaluations"])
        self.assertFalse(mixed["idealCoverage"]["complete"])
        clear = dict(kind="disjoint_box", min=[.25, .25, 5], max=[1, 1, 6])
        safe, _ = self.execute(None, native=native, geometry=clear, expected=(0, "ideal_satisfied"))
        self.assertEqual("unsat", safe["idealSolver"]["status"])
        self.assertEqual(0, safe["metrics"]["pointsChecked"])
        self.assertTrue(safe["idealCoverage"]["complete"])

    def test_interval_must_intersect_the_original_domain(self):
        report, _ = self.check(delta("3, 4"), "delta-sat")
        self.assertNotIn("witness", report)

    def test_false_unsat_fails_independent_verification(self):
        self.check("unsat\n", "unknown", precision=.0002, options=(*SELECT, "--dreal-precision", ".0002"))

    def test_unavailable_or_malformed_solver_never_supplies_a_point(self):
        for answer in (None, "unknown\n", delta("2, 1")):
            with self.subTest(answer=answer):
                self.check(answer, "unknown")

    def test_record_both_centering_offsets_before_querying_the_cavity(self):
        body = """width = 4 - x;
            difference() {
                cube([2, 2, 4]);
                translate([0, 0, width/2 + (-width/2)]) cube([2, 2, width]);
            }"""
        analysis, smt = self.execute(delta("1.75, 1.75"), body=body)
        self.assertIn("(/ ", smt)
        self.assertEqual({"x": 1.75}, analysis["idealSolver"]["witness"])
        self.assertEqual(1, analysis["idealSolver"]["checks"])
        self.assertEqual(0, analysis["metrics"]["geometryEvaluations"])

        baseline, _ = self.execute(None, body=body, options=())
        for extra in (0, 1):
            with self.subTest(extra=extra):
                steps = baseline["metrics"]["steps"] + extra
                limited, smt = self.execute(delta("1.75, 1.75"), body=body,
                                            options=(*SELECT, "--max-steps", str(steps)))
                self.assertIsNone(smt)
                self.assertEqual(baseline["idealCoverage"], limited["idealCoverage"])
                solver = limited["idealSolver"]
                self.assertEqual("unknown", solver["status"])
                self.assertIn("Budget exhausted", solver["reason"])
                self.assertEqual(0, solver["checks"])
                self.assertNotIn("witness", solver)

    def test_prune_a_box_that_cannot_reach_the_probe(self):
        report, smt = self.check(delta("1.5, 1.5"), "delta-sat", 1,
                                 body="union() {" + BODY + " translate([5,0,0]) cube(1); }")
        self.assertEqual({"x": 1.5}, report["witness"])
        self.assertNotIn("5.0", smt)

    def test_unsupported_group_is_not_reduced_to_its_first_child(self):
        self.check(delta("1.5, 1.5"), "unsupported",
                   body="union() {" + BODY + " translate([5,0,0]) cylinder(h=1, r=1, $fn=8); }")

    def test_no_solver_by_default(self):
        analysis, smt = self.execute(delta("1.5, 1.5"), options=())
        self.assertIsNone(smt)
        self.assertNotIn("idealSolver", analysis)
        self.assertEqual(0, analysis["metrics"]["pointsChecked"])

    def test_solver_and_precision_require_a_continuous_ideal_box(self):
        for kwargs in (
            dict(options=("--dreal-precision", "0.000001")),
            dict(options=(*SELECT, "--dreal-precision", "0")),
            dict(options=(*SELECT, "--dreal-precision", "nan")),
            dict(geometry=dict(kind="nonempty", dimension=3)),
            dict(engine="symbolic"),
            dict(inputs={"x": [1]}),
        ):
            with self.subTest(**kwargs):
                _, smt = self.execute("unsat\n", expected=(2, "error"), **kwargs)
                self.assertIsNone(smt)
