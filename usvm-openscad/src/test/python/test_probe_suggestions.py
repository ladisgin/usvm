"""Exercise the final CSG observation and then check its boxes on the source."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class ProbeSuggestionsTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.file = Path(work.name) / "main.scad"
        self.file.write_text("""
depth = 6;
module part(h=3) {
    difference() {
        cube([20,20,10],center=true);
        translate([2,0,-6]) cylinder(r=2,h=h,$fn=32);
    }
}
if ($preview) cube(1); else part(depth);
""")

    def cli(self, status, *args):
        cmd = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.file, *args]
        p = subprocess.run(cmd, text=True, capture_output=True, timeout=90)
        self.assertEqual(status, p.returncode, (p.stdout, p.stderr))
        return json.loads(p.stdout)

    def test_matrix_and_forwarded_dimensions_match_native_material(self):
        self.file.write_text("""
            difference() {
                cube(20,center=true);
                multmatrix([[0,0,-1,3], [0,1,0,0], [1,0,0,2]])
                    rotate(a=[0,0,90], v=undef)
                        cylinder(h=16,r=undef,r1=2,r2=2,d1=undef,d2=undef,$fn=32);
            }
        """)
        r = self.cli(0, "--suggest-probes", "--inputs", "{}")
        suggestions = r["analysis"]["probeSuggestions"]
        self.assertEqual({}, suggestions["skippedByOperator"])
        first, last = suggestions["pairs"]
        self.assertEqual([2.625,-.125,1.875], first["inner"]["min"])
        prop = {"kind": "all", "checks": [{"kind": "disjoint_box", **first["inner"]},
                                         {"kind": "intersects_box", **first["outer"]},
                                         {"kind": "disjoint_box", **last["outer"]}]}
        self.assertEqual("no_violation", self.cli(0, "--inputs", "{}", "--geometry-engine", "native",
                                                  "--geometry", json.dumps(prop))["status"])

    def test_fixed_cut_and_native_change(self):
        r = self.cli(0, "--suggest-probes", "--inputs", "{}")
        self.assertEqual("observed", r["status"])
        self.assertEqual(0, r["analysis"]["metrics"]["geometryEvaluations"])
        suggestions = r["analysis"]["probeSuggestions"]
        self.assertEqual((0, False), (suggestions["skipped"], suggestions["truncated"]))
        low, high = suggestions["pairs"]
        self.assertEqual(("lower", "upper"), (low["cap"], high["cap"]))
        self.assertEqual([1.875, -.125, .125], high["outer"]["min"])
        self.assertEqual([2.125, .125, -.125], high["inner"]["max"])
        prop = {"kind": "all", "checks": [{"kind": "disjoint_box", **high["inner"]},
                                         {"kind": "intersects_box", **high["outer"]}]}
        for engine in ("symbolic", "native"):
            cmd = ("--geometry-engine", engine, "--geometry", json.dumps(prop), "--inputs")
            self.assertEqual("no_violation", self.cli(0, *cmd, "{}")["status"])
            changed = self.cli(1, *cmd, '{"depth":[6,12]}')
            self.assertEqual("confirmed", changed["status"])
            self.assertEqual({"depth": 12}, changed.get("analysis", changed)["inputs"])
            seen = changed.get("replay", changed)["observation"]["checks"]
            self.assertEqual([True, False], [c["passed"] for c in seen])

    def test_module_override_and_root_selection(self):
        r = self.cli(0, "--suggest-probes", "--module", "part", "--inputs", '{"h":[8]}')
        high = r["analysis"]["probeSuggestions"]["pairs"][1]
        self.assertEqual([1.875, -.125, 2.125], high["outer"]["min"])
        self.file.write_text("difference(){cube(4); cube(2);} !cube(10);")
        r = self.cli(0, "--suggest-probes")
        self.assertEqual([], r["analysis"]["probeSuggestions"]["pairs"])

    def test_source_assertion_replay_uses_final_csg(self):
        self.file.write_text("if ($preview) cube(1); else assert(false);")
        result = self.cli(1, "--suggest-probes", "--inputs", "{}")
        self.assertEqual("confirmed", result["replay"]["status"])
        self.assertNotIn("probeSuggestions", result["analysis"])

    def test_reject_multiple_inputs_and_native_mode(self):
        for args in (("--inputs", '{"depth":[1,2]}'), ("--geometry-engine", "native"),
                     ("--inputs", '{"depth":{"real":[1,2]}}', "--trig-mode", "interval")):
            self.assertEqual("error", self.cli(2, "--suggest-probes", *args)["status"])
