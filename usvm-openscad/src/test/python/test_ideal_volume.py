"""Positive-volume certificates on the returned ideal CSG, without a native replay."""
import json
import math
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


NONEMPTY = {"kind": "nonempty", "dimension": 3}
CUT = "x=0; difference(){ cube(8); translate([x,0,0]) cube(10); }"


class IdealVolumeTests(unittest.TestCase):
    def analyze(self, source, expected, *, inputs=None, query=NONEMPTY, flags=()):
        with tempfile.TemporaryDirectory() as work:
            model = Path(work) / "part.scad"
            model.write_text(source)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", model,
                "--inputs", json.dumps(inputs or {}), "--geometry-engine", "ideal-csg",
                "--geometry", json.dumps(query), *flags,
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        self.assertEqual(expected, (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        if proc.returncode == 2:
            return
        self.assertEqual("ideal-csg", report["geometryEngine"])
        analysis = report["analysis"]
        self.assertEqual(report["status"], analysis["status"])
        self.assertEqual(0, analysis["metrics"]["geometryEvaluations"])
        if "continuousInputs" not in report:
            self.assertNotIn("idealCoverage", analysis)
            self.assertEqual(1, analysis["metrics"]["domainModels"])
            if proc.returncode != 3:
                self.assertEqual(1, analysis["metrics"]["completedModels"])
                self.assertEqual(query["kind"], analysis["idealCsg"]["kind"])
        return analysis

    def check_box(self, observation, upper, relation="satisfied"):
        self.assertEqual("ideal_csg_without_native_meshing", observation["semantics"])
        self.assertEqual(relation, observation["relation"])
        box = observation["witnessBox"]
        for lo, hi, limit in zip(box["min"], box["max"], upper, strict=True):
            self.assertTrue(math.isfinite(lo) and math.isfinite(hi))
            self.assertTrue(0 <= lo < hi <= limit, box)

    def test_default_input_and_opposite_query(self):
        for kind, expected, relation in [
            ("nonempty", (0, "ideal_satisfied"), "satisfied"),
            ("empty", (1, "ideal_violated"), "violated"),
        ]:
            with self.subTest(kind=kind):
                analysis = self.analyze("cube([2,3,4]);", expected, query=dict(NONEMPTY, kind=kind))
                self.check_box(analysis["idealCsg"], (2, 3, 4), relation)

    def test_singleton_override_and_call_reclamation(self):
        analysis = self.analyze(CUT, (0, "ideal_satisfied"), inputs={"x": [6]},
                                flags=("--trig-mode", "point", "--reclaim-call-nodes"))
        self.check_box(analysis["idealCsg"], (6, 8, 8))
        self.assertIn("peakDiagramNodes", analysis["metrics"])

    def test_selected_root_uses_local_coordinates(self):
        analysis = self.analyze("translate([20,0,0]) !cube(3);", (0, "ideal_satisfied"))
        self.check_box(analysis["idealCsg"], (3, 3, 3))

    def test_absent_extrusion_profile_preserves_independent_material(self):
        for profile in ("{}", "if(false) square(3);"):
            body = "linear_extrude(height=1) " + profile
            with self.subTest(profile=profile):
                analysis = self.analyze("cube(2); " + body, (0, "ideal_satisfied"))
                self.check_box(analysis["idealCsg"], (2, 2, 2))
                self.analyze("difference(){cube(2);" + body + "}", (3, "inconclusive"))

    def test_no_box_for_total_removal_contact_or_unselected_material(self):
        for body in (CUT, "intersection(){cube(4); translate([4,0,0]) cube(4);}",
                     "cube(8); !difference(){cube(4); cube(4);}"):
            with self.subTest(body=body):
                analysis = self.analyze(body, (3, "inconclusive"))
                self.assertNotIn("witnessBox", analysis.get("idealCsg", {}))

    def test_interrupted_execution_never_replays_or_certifies(self):
        analysis = self.analyze("cube(4); assert(false);", (3, "inconclusive"),
                                flags=("--assertion-coverage",))
        self.assertEqual("assertion", analysis["reason"])
        self.assertFalse(analysis["assertionCoverage"]["complete"])
        self.assertNotIn("idealCsg", analysis)
        exhausted = self.analyze("cube(4);", (3, "budget_exhausted"), flags=("--max-steps", "1"))
        self.assertNotIn("idealCsg", exhausted)

    def test_continuous_cut_certificate_covers_every_position(self):
        analysis = self.analyze(CUT, (0, "ideal_satisfied"), inputs={"x": {"real": [6, 7]}},
                                flags=("--trig-mode", "interval", "--interval-max-boxes", "1"))
        self.assertEqual(0, analysis["metrics"]["pointsChecked"])
        cover = analysis["idealCoverage"]
        self.assertTrue(cover["complete"])
        self.assertEqual([], cover["unresolved"])
        leaf, = cover["leaves"]
        self.assertEqual({"x": [6, 7]}, leaf["inputs"])
        self.check_box(leaf["idealCsg"], (6, 8, 8))

    def test_finite_cli_rejects_incompatible_requests(self):
        for options in ({"inputs": {"x": [0, 6]}}, {"flags": ("--ideal-resolution", "1")},
                        {"query": dict(NONEMPTY, dimension=2)}, {"query": {"kind": "genus", "value": 0}}):
            with self.subTest(options=options):
                self.analyze(CUT, (2, "error"), **options)

    def test_direct_ir_preserves_the_possible_triangular_cone(self):
        def node(op, args, *children):
            body = ["op", "flatten1", ["vec", *children]] if children else ["lit", []]
            return ["op", "geom_node", ["lit", op], ["lit", list(args)],
                    ["vec", *[["lit", x] for x in args.values()]], body]

        # A cone with three sides never reaches x < -1. The box there
        # intersects the cone if the child explicitly selects eight sides.
        probe = node("translate", {"v": [-1.25, 0, .1]}, node("cube", {"size": .1}))
        requests = []
        for settings in ({}, {"$fn": 3}, {"$fn": 8}):
            cone = node("cylinder", {"h": 4, "r1": 2, "r2": 0, **settings})
            root = node("intersection", {}, node("render", {"$fn": 3}, cone), probe)
            requests.append(json.dumps(dict(inputs={}, idealCsgContract=NONEMPTY, goal=root)))
        proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "machine-series"],
                              input="\n".join(requests) + "\n", capture_output=True, text=True, timeout=60, check=True)
        self.assertEqual(["inconclusive", "inconclusive", "ideal_satisfied"],
                         [json.loads(line)["status"] for line in proc.stdout.splitlines()])

    def test_direct_ir_checks_the_same_singleton_restrictions(self):
        program = {"inputs": {}, "idealCsgContract": NONEMPTY, "goal": ["lit", []]}
        invalid = [
            {"inputs": {"x": [0, 6]}}, {"idealResolution": 1}, {"hybridGeometry": True},
            {"idealCsgContract": dict(NONEMPTY, dimension=2)},
            {"idealCsgContract": {"kind": "genus", "value": 0}},
            {"goal": ["op", "geom_check", ["lit", "{}"], ["lit", []]]},
        ]
        requests = "".join(json.dumps(program | overrides) + "\n" for overrides in invalid)
        proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "machine-series"],
                              input=requests, capture_output=True, text=True, timeout=60, check=True)
        self.assertEqual(["error"] * len(invalid), [json.loads(line)["status"] for line in proc.stdout.splitlines()])
