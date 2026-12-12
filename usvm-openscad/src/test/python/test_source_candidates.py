"""Candidate rejection must not hide later witnesses or certify the original domain."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch

from source_candidates import search_candidates
from source_pipeline import execute, make_parser
from source_replay import replay


def rejected():
    return {"status": "unconfirmed", "checked": True, "reason": "simulated native disagreement"}


def candidate(p, **metrics):
    return {"status": "candidate", "inputs": {"p": p}, "metrics": {"steps": 1, **metrics}}


class RetryBudgetTest(unittest.TestCase):
    def test_replay_parser_shares_the_query_deadline(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "contract.scad"
            source.write_text("function check()=false;")
            with patch("subprocess.run", side_effect=subprocess.TimeoutExpired("syntax", 0.1)) as run:
                result = replay(source, {}, {"status": "candidate", "reason": "postcondition"},
                                contract="check", timeout=0.1)
            self.assertLessEqual(run.call_args.kwargs["timeout"], 0.1)
            self.assertIn("timed out", result["reason"])
            self.assertNotIn("checked", result)

    def test_consumption_and_rejection_are_preserved(self):
        limits = {"maxSteps": 40, "maxGeometryEvaluations": 5, "maxNodes": 90, "maxEchoRecords": 4}
        program = {"inputs": {"p": [0, 1]}, "limits": limits}
        first = dict(candidate(0, steps=12, geometryEvaluations=2), echoEvents=[{}, {}])
        second = candidate(1, steps=18, geometryEvaluations=1)
        run = Mock(side_effect=[first, second])
        confirm = Mock(side_effect=[rejected(), {"status": "confirmed"}])
        with patch("source_candidates.time.monotonic", side_effect=[0, 1, 2, 3, 4]):
            result = search_candidates(program, run, confirm, 5)
        self.assertEqual([4, 2], [call.args[1] for call in run.call_args_list])
        self.assertEqual([3, 1], [call.args[1] for call in confirm.call_args_list])
        self.assertNotIn("excludedInputs", program)
        retry = run.call_args.args[0]
        self.assertEqual([{"p": 0}], retry["excludedInputs"])
        self.assertEqual({"maxSteps": 28, "maxGeometryEvaluations": 3,
                          "maxNodes": 90, "maxEchoRecords": 2}, retry["limits"])
        self.assertEqual("confirmed", result["status"])
        self.assertEqual(second, result["analysis"])
        search = result["search"]
        self.assertEqual({"analysis": first, "replay": rejected()}, search["attempts"][0])
        self.assertEqual(30, search["totals"]["steps"])
        self.assertEqual(3, search["totals"]["geometryEvaluations"])

    def test_limits_stop_before_another_attempt(self):
        for limit, metrics in (("maxSteps", {"steps": 1}), ("maxGeometryEvaluations", {"geometryEvaluations": 1}),
                               ("maxEchoRecords", {}), ("intervalMaxBoxes", {"boxesChecked": 1})):
            with self.subTest(limit=limit):
                program = {"inputs": {"p": [0, 1]}, "limits": {}}
                if limit == "intervalMaxBoxes":
                    program.update(continuousInputs={"p": [0, 1]}, intervalMaxBoxes=1)
                else:
                    program["limits"][limit] = 1
                run = Mock(return_value=dict(candidate(0, **metrics), echoEvents=[{}]))
                report = search_candidates(program, run, lambda *_: rejected(), 60)
                self.assertEqual(1, run.call_count)
                self.assertEqual("unconfirmed", report["status"])
                self.assertIn(limit, report["search"]["reason"])

    def test_remaining_search_cannot_erase_a_disagreement(self):
        program = {"inputs": {"p": [0, 1]}, "limits": {}}
        for final in ({"status": "no_violation"}, {"status": "unsupported"}, candidate(0),
                      subprocess.TimeoutExpired("machine", 1), ValueError("bad IR")):
            with self.subTest(final=final):
                run = Mock(side_effect=[candidate(0), final])
                confirm = Mock(return_value=rejected())
                report = search_candidates(program, run, confirm, 60)
                self.assertEqual(1, confirm.call_count)
                self.assertEqual("unconfirmed", report["status"])
                self.assertEqual(rejected(), report["replay"])
                self.assertEqual(2, len(report["search"]["attempts"]))

    def test_failed_replay_is_not_an_exclusion(self):
        run = Mock(return_value=candidate(0))
        failed = {"status": "unconfirmed", "reason": "Native replay timed out"}
        result = search_candidates({"inputs": {"p": [0, 1]}, "limits": {}}, run, lambda *_: failed, 60)
        self.assertEqual(1, run.call_count)
        self.assertEqual(failed, result["replay"])
        self.assertEqual("unconfirmed", result["status"])


class RetryPipelineTest(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory(prefix="scad retries ")
        self.addCleanup(root.cleanup)
        self.model = Path(root.name).resolve() / "input.scad"
        env = patch.dict(os.environ, {"USVM_OPENSCAD_MACHINE": os.environ["USVM_OPENSCAD_TEST_CLI"],
                                      "OPENSCADPATH": ""})
        env.start()
        self.addCleanup(env.stop)

    def analyze(self, *flags):
        args = make_parser().parse_args(["analyze", str(self.model), *flags])
        args.profile = None
        return execute(args)

    def test_rejected_first_candidate_in_both_orders(self):
        # Force a false symbolic prediction for p=2. Both replays are genuine.
        self.model.write_text("p=1;\nassert(p==2);")
        for order in ([2, 1], [1, 2]):
            with self.subTest(order=order):
                def predict(program, _):
                    p = next(v for v in order if {"p": v} not in program.get("excludedInputs", []))
                    return dict(candidate(p), reason="assertion", source={"origin": str(self.model), "line": 2})

                with patch("source_pipeline.run_machine", side_effect=predict):
                    result, code = self.analyze("--inputs", json.dumps({"p": order}))
                self.assertEqual((1, "confirmed", {"p": 1}),
                                 (code, result["status"], result["analysis"]["inputs"]))
                self.assertEqual(order[0] == 2, "search" in result)

    def test_real_series_excludes_rejected_candidate_only_in_current_row(self):
        # Both assertions on line 2 must be possible failure sites for replay.
        self.model.write_text("p=0;\nassert(p!=0); assert(p>=0);\nassert(p!=1);")
        for flags in ([], ["--reuse-ir", "--reuse-jvm"]):
            report, code = self.analyze("--series", '[{"p":[0,1]},{"p":[0,2]}]', "--assertion-coverage", *flags)
            first, second = report["results"]
            self.assertEqual(3, code)
            self.assertEqual(1 if flags else 4, report["machineStarts"])
            self.assertEqual(1 if flags else 2, report["compilations"])
            self.assertEqual(("confirmed", {"p": 1}), (first["status"], first["analysis"]["inputs"]))
            self.assertEqual(("unconfirmed", {"p": 0}), (second["status"], second["analysis"]["inputs"]))
            self.assertEqual("no_violation", second["search"]["attempts"][-1]["analysis"]["status"])
            for row in (first, second):
                self.assertIn("uniquely", row["search"]["attempts"][0]["replay"]["reason"])
                for attempt in row["search"]["attempts"]:
                    coverage = attempt["analysis"]["assertionCoverage"]
                    self.assertFalse(coverage["complete"])
                    self.assertEqual(2, coverage["totalModels"])

    def test_rejections_preserve_joint_input_and_type_identity(self):
        self.model.write_text("p=0; q=0;\nassert(false);")
        domain = {"p": [[False, None], [False, None], [0, None], [-0.0, None]], "q": [1, 2]}
        with patch("source_replay.replay", side_effect=lambda *_a, **_kw: rejected()):
            result, code = self.analyze("--inputs", json.dumps(domain), "--pair-axes")
        self.assertEqual((3, "unconfirmed"), (code, result["status"]))
        trials = result["search"]["attempts"]
        actual = [json.dumps(t["analysis"]["inputs"], sort_keys=True) for t in trials if "replay" in t]
        expected = [json.dumps({"p": p, "q": q}, sort_keys=True) for p in domain["p"][1:] for q in domain["q"]]
        self.assertCountEqual(expected, actual)

    def test_continuous_exclusion_keeps_other_points_and_finite_alternatives(self):
        self.model.write_text("function check(p,q)=false;")
        for finite in ([1], [1, 2]):
            def confirm(source, inputs, *args, **kwargs):
                if inputs == {"p": 1, "q": 1}:
                    return rejected()
                return replay(source, inputs, *args, **kwargs)

            with patch("source_replay.replay", side_effect=confirm):
                report, code = self.analyze("--contract", "check", "--trig-mode", "interval",
                                            "--inputs", json.dumps({"p": {"real": [0, 2]}, "q": finite}),
                                            "--interval-max-boxes", "2", "--interval-trace", "3")
            self.assertEqual((1, "confirmed"), (code, report["status"]))
            self.assertEqual({"p": 0, "q": 1} if len(finite) == 1 else {"p": 1, "q": 2},
                             report["analysis"]["inputs"])
            self.assertEqual(2, report["search"]["totals"]["boxesChecked"])
            self.assertEqual(3, report["search"]["totals"]["intervalTraceRecords"])

    def test_geometry_observation_can_reject_only_the_first_width(self):
        self.model.write_text("p=1; cube([p,1,1]);")
        query = {"kind": "bounds", "min": [0, 0, 0], "max": [3, 1, 1], "tolerance": 0.001}
        with patch("source_pipeline.GeometryEntry.observe", side_effect=[{"passed": True}, {"passed": False}]):
            report, code = self.analyze("--geometry", json.dumps(query), "--geometry-engine", "hybrid",
                                        "--inputs", '{"p":[1,2]}')
        self.assertEqual((1, "confirmed", {"p": 2}), (code, report["status"], report["analysis"]["inputs"]))
        self.assertTrue(report["search"]["attempts"][0]["replay"]["observation"]["passed"])
