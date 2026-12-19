"""Probe discovery uses source controls without changing normal Customizer behavior."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class ProbeParameterTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.source = Path(tmp.name) / "part.scad"

    def inspect(self, text, option="--probe-parameters"):
        self.source.write_text(text, encoding="utf-8")
        p = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "inspect", self.source, option],
                           capture_output=True, text=True, timeout=60)
        self.assertEqual(0, p.returncode, (p.stdout, p.stderr))
        info = json.loads(p.stdout)
        self.assertEqual("inspected", info["status"])
        return info["probeParameters"] if option == "--probe-parameters" else info

    def test_grid_neighbors_and_name_heuristics(self):
        result = self.inspect("""
        W2 = 4;
        u = .3; // [0.1:0.1:0.45]
        pinDiameter = 8;
        a = 2; // [4:large,1:small,2:normal,3:medium]
        plate_pitch = 1000;
        i = 3; // [3:5]
        z = 0.1;
        b = 5; // [5]
        """)
        self.assertEqual([], result["excluded"])
        self.assertEqual([
            dict(name="u", default=.3, values=[.2, .4], basis="slider"),
            dict(name="a", default=2, values=[1, 3], basis="choices"),
            dict(name="i", default=3, values=[4], basis="slider"),
            dict(name="b", default=5, values=[4], basis="slider"),
            dict(name="W2", default=4, values=[3, 5], basis="name"),
            dict(name="pinDiameter", default=8, values=[6, 10], basis="name"),
            dict(name="plate_pitch", default=1000, values=[750], basis="name"),
            dict(name="z", default=.1, values=[.125], basis="name"),
        ], result["candidates"])

    def test_reserved_non_scalar_and_non_size(self):
        result = self.inspect("""
        pi = 3.14159; // [1,3.14159,4]
        EPS = 1;
        $fn = 32;
        wallCount = 5; // [1:6]
        debug_height = 1;
        PreviewWidth = 1;
        segments = 6; // [3:100]
        XAngle = 90; // [0:90:180]
        holeDiameter = 1; // [0.001:0.001:1.001]
        hole_d = [4,5];
        D = false;
        totalLength = 5+1;
        offset = 0;
        extra = 5;
        """)
        self.assertEqual(["holeDiameter"], [c["name"] for c in result["candidates"]])
        reasons = {c["name"]: c["reason"] for c in result["excluded"]}
        for name in ("pi", "EPS", "wallCount", "debug_height", "PreviewWidth", "segments", "XAngle"):
            self.assertEqual("reserved", reasons[name])
        self.assertEqual("not-scalar-literal", reasons["D"])
        self.assertEqual("not-scalar-literal", reasons["totalLength"])
        self.assertEqual("out-of-range", reasons["offset"])
        self.assertEqual("no-size-evidence", reasons["extra"])

    def test_visibility_and_overrides(self):
        self.source.with_name("lib.scad").write_text("width=8;\nheight=1;\n")
        result = self.inspect("""
        width = 4;
        include <lib.scad>
        height = 10;
        /* [Hidden] */
        depth = 2; // [1:3]
        /* [Body] */
        wall = 2;
        /* [Hidden] */ thickness=2;
        module m() { cube(1); }
        L = 8;
        """)
        self.assertEqual(["height", "wall"], [c["name"] for c in result["candidates"]])
        self.assertEqual({"width": "other-file", "depth": "not-visible", "thickness": "not-visible",
                          "L": "not-visible"}, {c["name"]: c["reason"] for c in result["excluded"]})

    def test_bad_annotations_never_become_unbounded_variations(self):
        result = self.inspect("""
        W = 0.5; // [1:1:3]
        H = 2; // [1:2:5]
        T = 3; // [2,4]
        L = 3; // [1:0:9]
        D = 8; // [9:2]
        width=3; // [2,3,"large"]
        offset=0.1; // [0:0.1:0.1]
        gap=2; // [1:2:
        """)
        self.assertEqual([], result["candidates"])
        reason = {c["name"]: c["reason"] for c in result["excluded"]}
        for name in ("W", "H", "T"):
            self.assertEqual("default-outside-domain", reason[name])
        for name in ("L", "D", "width", "gap"):
            self.assertEqual("invalid-domain", reason[name])
        self.assertEqual("no-neighbor", reason["offset"])

    def test_ambiguous_comment_does_not_expand_range(self):
        result = self.inspect("""
        height=4; /* note */ // [3:4]
        width=4; depth=4; // [3:4]
        """)
        self.assertEqual([], result["candidates"])
        self.assertEqual(["height", "width", "depth"], [p["name"] for p in result["excluded"]])
        self.assertTrue(all(p["reason"] == "ambiguous-annotation" for p in result["excluded"]))

    def test_regular_customizer_still_includes_initial_values(self):
        report = self.inspect("W=0.5; // [1:1:3]\nT=3; // [2,4]\n", "--customizer")
        self.assertEqual({"W": [.5, 1.5, 2.5], "T": [3, 2, 4]}, report["inputDomains"])
        self.assertNotIn("probeParameters", report)
