"""OpenSCAD 2026 extrusion, sphere and planar export regressions."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from geometry_kernel import _dxf_vertices, observe
from peg_machine import SourceCompiler
from scad_profile import select_profile


def bounds(lo, hi):
    return dict(kind="bounds", min=lo, max=hi, tolerance=0.0001)


class GeometryModernTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.source = self.root / "model.scad"

    def test_extrusion_slots(self):
        bind = SourceCompiler.extrusion_arguments
        self.assertEqual({"height": 3, "center": True},
                         dict(bind("linear_extrude", [("center", True), (None, 3)])))
        self.assertEqual({"height": 3}, dict(bind("linear_extrude", [("h", 3)])))
        self.assertEqual({"angle": 90, "start": 30}, dict(bind("rotate_extrude", [(None, 90), (None, 30)])))
        self.assertEqual({"angle": 90}, dict(bind("rotate_extrude", [("a", 90)])))
        self.assertEqual({"angle": 90, "a": 30}, dict(bind("rotate_extrude", [("a", 30), (None, 90)])))

    def test_dxf_polyline_requires_complete_straight_closed_vertices(self):
        file = self.root / "test.dxf"
        valid = "2\nENTITIES\n0\nLWPOLYLINE\n90\n3\n70\n1\n10\n0\n20\n0\n10\n1\n20\n0\n10\n1\n20\n1\n0\nENDSEC\n"
        file.write_text(valid)
        self.assertEqual([(0, 0), (1, 0), (1, 1)], _dxf_vertices(file))
        for bad in (valid.replace("90\n3", "90\n4"), valid.replace("70\n1", "70\n0"),
                    valid.replace("70\n1", "70\n1\n42\n0.1")):
            file.write_text(bad)
            with self.assertRaises(ValueError):
                _dxf_vertices(file)

    def analyze(self, source, query, *args, status="no_violation"):
        self.source.write_text(source)
        proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.source,
                               "--geometry", json.dumps(query), *args],
                              capture_output=True, text=True, timeout=90)
        self.assertEqual({"no_violation": 0, "confirmed": 1, "unsupported": 3}[status],
                         proc.returncode, (source, proc.stdout, proc.stderr))
        report = json.loads(proc.stdout)
        self.assertEqual(status, report["status"], (source, report))
        return report["analysis"]["metrics"]

    def modern(self, standard, exe):
        select_profile(standard, exe)
        hybrid = ("--geometry-engine", "hybrid")
        tests = [
            ("linear_extrude(h=3) square();", [0, 0, 0], [1, 1, 3]),
            ("linear_extrude(h=3,height=4) square();", [0, 0, 0], [1, 1, 4]),
            ("x=3; linear_extrude(center=true,x){x=9; square();}", [0, 0, -1.5], [1, 1, 1.5]),
            ("linear_extrude(v=[1,0,2]) square();", [0, 0, 0], [2, 1, 2]),
            ("linear_extrude(5,[3,0,4],1,false,60,6,12) square();", [0, -0.8660254, 0], [4.3660254, 1, 4]),
            ("rotate_extrude(a=90,start=90,$fn=16) translate([2,0]) square();", [-3, 0, 0], [0, 3, 1]),
            ("rotate_extrude(a=-90,start=90,$fn=16) translate([2,0]) square();", [0, 0, 0], [3, 3, 1]),
            ("rotate_extrude(a=90,angle=180,$fn=16) translate([2,0]) square();", [-3, 0, 0], [3, 3, 1]),
            ('sphere(5,style="octa",$fn=10);', [-5]*3, [5]*3),
            ('sphere(5,style="bad",$fn=10);', [-5, -4.7552826, -4.7552826], [5, 4.7552826, 4.7552826]),
        ]
        for model, lo, hi in tests:
            with self.subTest(model=model):
                metrics = self.analyze(model, bounds(lo, hi), *hybrid)
                if "style=" in model or "v=" in model or "start=" in model:
                    self.assertEqual(1, metrics["geometryFallbacks"])
        self.analyze("linear_extrude(v=[0,0,0]) square();", dict(kind="empty", dimension=3))
        self.analyze("offset(r=1,delta=2) square();", bounds([-1, -1], [2, 2]))
        self.source.write_text('text("Ag", em=10);')
        glyph = observe(self.source, bounds([0, 0], [1, 1]))
        self.analyze('text("Ag",size=6,em=10);', bounds(glyph["min"], glyph["max"]))
        # An orig sphere would fit this Z contract. An octa sphere reaches the poles.
        sphere = 'r=5; sphere(r,style="octa",$fn=10);'
        interval = ("--trig-mode", "interval", "--inputs", '{"r":{"real":[5,5.001]}}',
                    "--interval-max-boxes", "1")
        self.analyze(sphere, dict(kind="bounds", min=[None, None, -4.7553], max=[None, None, 4.7553],
                                  tolerance=0.01), *interval, status="unsupported")
        # XYZ contracts can refute the claim by measuring a single concrete point.
        metrics = self.analyze(sphere, dict(kind="bounds", min=[-5, -4.7553, -4.7553],
                                           max=[5, 4.7553, 4.7553], tolerance=0.01),
                               *interval, status="confirmed")
        self.assertEqual(1, metrics["geometryEvaluations"])
        self.assertEqual(0, metrics["geometryPointDecisions"])

    @patch.dict(os.environ)
    @unittest.skipUnless(os.environ.get("USVM_TEST_OPENSCAD_DEV"), "Set USVM_TEST_OPENSCAD_DEV")
    def test_dev(self):
        self.modern("2026-dev", os.environ["USVM_TEST_OPENSCAD_DEV"])

    @patch.dict(os.environ)
    @unittest.skipUnless(os.environ.get("USVM_TEST_OPENSCAD_RC1"), "Set USVM_TEST_OPENSCAD_RC1")
    def test_rc1(self):
        self.modern("2026.11-RC1", os.environ["USVM_TEST_OPENSCAD_RC1"])
