"""A DXF may accompany an independent proof without supplying a contour."""
from base64 import b64encode
from hashlib import sha256
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


HEADER = "0\nSECTION\n2\nHEADER\n9\n$INSUNITS\n70\n4\n0\nENDSEC\n"
TABLES = "0\nSECTION\n2\nTABLES\n0\nTABLE\n2\nLAYER\n0\nENDTAB\n0\nENDSEC\n"
ENTITIES = "0\nSECTION\n2\nENTITIES\n"
LINE = "0\nLINE\n8\n0\n10\n0\n20\n0\n11\n2\n21\n0\n"
ARC = "0\nARC\n8\n0\n10\n1\n20\n0\n40\n1\n50\n0\n51\n180\n"
CIRCLE = "0\nCIRCLE\n8\n0\n10\n1\n20\n0.4\n40\n0.1\n"
END = "0\nENDSEC\n0\nEOF"
DRAWING = HEADER + TABLES + ENTITIES + LINE + ARC + CIRCLE + END

INSIDE = dict(kind="contains_box", min=[.2] * 3, max=[.4] * 3)
OUTSIDE = dict(INSIDE, kind="disjoint_box")
NONEMPTY = dict(kind="nonempty", dimension=3)
YES, UNKNOWN = "ideal_satisfied", "inconclusive"


def node(op, args, *children):
    body = ["op", "flatten1", ["vec", *children]] if children else ["lit", []]
    return ["op", "geom_node", ["lit", op], ["lit", list(args)],
            ["vec", *[["lit", value] for value in args.values()]], body]


def request(op="union", query=INSIDE, *, text=DRAWING, first=False, z=0, options=None, suffix=".dxf"):
    data = text.encode()
    name = sha256(data).hexdigest() + suffix
    asset = node("import", dict(file=name, convexity=10) | (options or {}))
    plate = node("linear_extrude", dict(height=1), node("translate", dict(v=[0, 0]), asset))
    body = node("translate", dict(v=[0, 0, z]), plate)
    cube = node("cube", dict(size=1))
    parts = [body, cube] if first else [cube, body]
    goal = node(op, {}, *parts) if op else body
    return dict(inputs={}, idealCsgContract=query, goal=goal, dxfAssets={name: b64encode(data).decode()})


class IdealDxfOperandTest(unittest.TestCase):
    def check(self, cases, standard="2021.01", backend="CGAL"):
        env = dict(os.environ, USVM_OPENSCAD_STANDARD=standard, USVM_OPENSCAD_BACKEND=backend)
        batch = "".join(json.dumps(program) + "\n" for program, _ in cases)
        proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "machine-series"], input=batch,
                              env=env, capture_output=True, text=True, timeout=60, check=True)
        for line, (_, expected) in zip(proc.stdout.splitlines(), cases, strict=True):
            result = json.loads(line)
            self.assertEqual(expected, result["status"], result)
            if expected != "error":
                self.assertEqual(0, result["metrics"]["geometryEvaluations"])
                self.assertNotIn("replay", result)

    def test_independent_source_witness(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "part.scad"
            source.with_suffix(".dxf").write_text(DRAWING)
            source.write_text('cube(1); linear_extrude(1) translate([-3,2]) import("part.dxf",convexity=10);')
            proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", source, "--inputs", "{}",
                                   "--geometry-engine", "ideal-csg", "--geometry", json.dumps(NONEMPTY)],
                                  capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        self.assertEqual((0, YES), (proc.returncode, report["status"]), report)
        self.assertIn("witnessBox", report["analysis"]["idealCsg"])
        self.assertEqual(0, report["analysis"]["metrics"]["geometryEvaluations"])
        self.assertNotIn("replay", report)

    def test_only_a_sibling_or_the_axial_extent_can_supply_proof(self):
        far = dict(OUTSIDE, min=[5, 5, .2], max=[6, 6, .4])
        self.check([
            (request(), YES),
            (request(query=far), UNKNOWN),
            (request(None, NONEMPTY), UNKNOWN),
            (request(None, dict(NONEMPTY, kind="empty")), UNKNOWN),
            (request(None, INSIDE), UNKNOWN),
            (request(None, OUTSIDE), UNKNOWN),
            (request(None, OUTSIDE, z=3), YES),
            (request("difference"), UNKNOWN),
            (request("difference", z=3), YES),
            (request("intersection"), UNKNOWN),
            # An open path might disappear. A skipped stock would leave
            # the second operand, a cube that intersects the probe.
            (request("difference", OUTSIDE, first=True, text=ENTITIES + LINE + END), UNKNOWN),
        ])

    def test_no_fallback_for_unrecognized_assets_or_import_options(self):
        bad = ["garbage", ENTITIES + END, DRAWING[:-2], DRAWING.replace("ARC", "TEXT"),
               DRAWING.replace("40\n1\n", "40\nNaN\n"), DRAWING.replace("40\n1\n", "40\n-1\n")]
        self.check([(request(text=text), UNKNOWN) for text in bad] + [
            (request() | dict(dxfAssets={}), UNKNOWN),
            (request(text=""), "error"),
            (request(suffix=".stl"), UNKNOWN),
            (request(options=dict(convexity=0)), UNKNOWN),
            (request(options=dict(scale=2)), UNKNOWN),
        ])

    def test_unsupported_profile_keeps_the_import_unavailable(self):
        self.check([(request(), UNKNOWN)], standard="2026-dev")
        self.check([(request(), UNKNOWN)], backend="Manifold")
