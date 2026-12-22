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

    def test_render_preserves_radial_suggestions_and_tracking(self):
        self.file.write_text("""
            x=0;
            render() difference() {
                cube(20,center=true);
                translate([x,0,0]) cylinder(h=24,r=2,center=true,$fn=32);
            }
        """)
        flags = ("--radial-probes", "--inputs")
        suggested = self.cli(0, "--suggest-probes", *flags, "{}")["analysis"]
        tracked = self.cli(0, "--track-probes", *flags, '{"x":[0,2]}')["analysis"]
        for result in (suggested, tracked):
            self.assertEqual(0, result["metrics"]["geometryEvaluations"])
        pairs = suggested["probeSuggestions"]["pairs"]
        self.assertEqual(["x-", "x+", "y-", "y+"], [p["cap"] for p in pairs])
        tracking = tracked["probeTracking"]
        for i, pair in enumerate(pairs):
            ref = tracking["frames"][0]["pairs"][i]
            self.assertEqual(pair, {k: ref[k] for k in pair})
        self.assertEqual([dict(reference=i, current=i, state="matched", cutterChanged=True, probeChanged=True)
                          for i in range(4)], tracking["comparisons"][0]["matches"])
        prop = {"kind": "all", "checks": [{"kind": "disjoint_box", **pairs[0]["inner"]},
                                         {"kind": "intersects_box", **pairs[0]["outer"]}]}
        for engine in ("symbolic", "native"):
            result = self.cli(0, "--inputs", "{}", "--geometry-engine", engine, "--geometry", json.dumps(prop))
            self.assertEqual("no_violation", result["status"])

    def test_radial_probes_distinguish_through_hole_walls_from_open_ends(self):
        self.file.write_text("""
            difference() {
                cube([20,20,10], center=true);
                for (i=[-1,1]) translate([4*i,0,0])
                    cylinder(h=16,r=2,center=true,$fn=i<0 ? 3 : 32);
            }
        """)
        result = self.cli(0, "--suggest-probes", "--radial-probes", "--inputs", "{}")
        self.assertIs(result["radialProbes"], True)
        self.assertEqual(0, result["analysis"]["metrics"]["geometryEvaluations"])
        pairs = result["analysis"]["probeSuggestions"]["pairs"]
        self.assertEqual(["x-", "x+", "y-", "y+"] * 2, [p["cap"] for p in pairs])
        checks = []
        for pair in pairs:
            checks += [{"kind": "disjoint_box", **pair["inner"]}, {"kind": "intersects_box", **pair["outer"]}]
        axial = self.cli(0, "--suggest-probes", "--inputs", "{}")
        self.assertNotIn("radialProbes", axial)
        ends = axial["analysis"]["probeSuggestions"]["pairs"]
        self.assertEqual(["lower", "upper"] * 2, [p["cap"] for p in ends])
        checks.extend({"kind": "disjoint_box", **p["outer"]} for p in ends)
        prop = {"kind": "all", "checks": checks}
        native = self.cli(0, "--inputs", "{}", "--geometry-engine", "native", "--geometry", json.dumps(prop))
        self.assertEqual("no_violation", native["status"])

    def test_radial_probes_require_probe_observation(self):
        for other in ([], ["--csg-complexity"], ["--geometry", '{"kind":"nonempty","dimension":3}']):
            rejected = self.cli(2, "--inputs", "{}", "--radial-probes", *other)
            self.assertEqual("error", rejected["status"])
            self.assertIn("--radial-probes requires", rejected["reason"])

    def test_radial_offset_flags_require_radial_mode_and_valid_values(self):
        for name in ("--radial-scale", "--radial-wall-thickness"):
            args = ("--suggest-probes", "--inputs", "{}")
            self.assertEqual("error", self.cli(2, *args, name, "0.5")["status"])
            values = ["0", "-1", "nan", "inf"]
            if name == "--radial-scale":
                values.append("1.1")
            for value in values:
                with self.subTest(name=name, value=value):
                    rejected = self.cli(2, *args, "--radial-probes", name, value)
                    self.assertEqual("error", rejected["status"])
                    self.assertIn(name, rejected["reason"])

    def test_radial_thickness_finds_a_thin_wall_and_detects_a_real_opening(self):
        self.file.write_text("""
            r=10;
            slot=false;
            difference() {
                cube([21.2,24,6],center=true);
                cylinder(r=r,h=24,center=true,$fn=32);
                if (slot) translate([10,0,0]) cube([3,2,8],center=true);
            }
        """)
        args = ("--suggest-probes", "--radial-probes", "--inputs", "{}")
        original = self.cli(0, *args)
        self.assertNotIn("radialScale", original)
        self.assertNotIn("radialWallThickness", original)
        far = original["analysis"]["probeSuggestions"]["pairs"][1]
        options = ("--radial-scale", "0.5", "--radial-wall-thickness", "0.6")
        adjusted = self.cli(0, *args, *options)
        self.assertEqual((0.5, 0.6), (adjusted["radialScale"], adjusted["radialWallThickness"]))
        near = adjusted["analysis"]["probeSuggestions"]["pairs"][1]
        self.assertEqual(far["inner"], near["inner"])
        self.assertAlmostEqual(10.1, near["outer"]["min"][0])
        self.assertAlmostEqual(10.3, near["outer"]["max"][0])
        self.assertLessEqual(near["outer"]["max"][0] - 10, 0.3)
        tracked = self.cli(0, "--track-probes", "--radial-probes", "--inputs", '{"r":[10,8]}', *options)
        frames = tracked["analysis"]["probeTracking"]["frames"]
        self.assertEqual(near["outer"], frames[0]["pairs"][1]["outer"])
        self.assertAlmostEqual(8.3, frames[1]["pairs"][1]["outer"]["max"][0])
        prop = {"kind": "all", "checks": [{"kind": "disjoint_box", **near["inner"]},
                                         {"kind": "disjoint_box", **far["outer"]},
                                         {"kind": "contains_box", **near["outer"]},
                                         {"kind": "intersects_box", **near["outer"]}]}
        for engine in ("symbolic", "native"):
            cmd = ("--geometry-engine", engine, "--geometry", json.dumps(prop), "--inputs")
            self.assertEqual("no_violation", self.cli(0, *cmd, "{}")["status"])
            opened = self.cli(1, *cmd, '{"slot":[false,true]}')
            self.assertEqual("confirmed", opened["status"])
            self.assertEqual({"slot": True}, opened.get("analysis", opened)["inputs"])
            checks = opened.get("replay", opened)["observation"]["checks"]
            self.assertEqual([True, True, False, False], [c["passed"] for c in checks])

    def test_long_cutter_near_local_end(self):
        self.file.write_text("""
            h=999;
            difference() {
                cube([20,20,4],center=true);
                translate([0,0,-1]) cylinder(h=h,r=2,$fn=32);
            }
        """)
        args = ("--suggest-probes", "--inputs", "{}")
        self.assertEqual("error", self.cli(2, *args, "--radial-position", "lower")["status"])
        middle = self.cli(0, *args, "--radial-probes")
        self.assertNotIn("radialPosition", middle)
        old = middle["analysis"]["probeSuggestions"]["pairs"][1]
        args += ("--radial-probes", "--radial-position", "lower")
        lower = self.cli(0, *args)
        self.assertEqual("lower", lower["radialPosition"])
        near = lower["analysis"]["probeSuggestions"]["pairs"][1]
        self.assertEqual(-.875, near["outer"]["min"][2])
        tracked = self.cli(0, "--inputs", '{"h":[999,4]}', "--track-probes", "--radial-probes",
                           "--radial-position", "lower")["analysis"]["probeTracking"]
        self.assertFalse(tracked["comparisons"][0]["matches"][1]["probeChanged"])
        self.assertTrue(tracked["comparisons"][0]["matches"][1]["cutterChanged"])
        prop = {"kind": "all", "checks": [{"kind": "disjoint_box", **old["outer"]},
                                         {"kind": "disjoint_box", **near["inner"]},
                                         {"kind": "contains_box", **near["outer"]}]}
        for engine in ("symbolic", "native"):
            result = self.cli(0, "--inputs", "{}", "--geometry-engine", engine, "--geometry", json.dumps(prop))
            self.assertEqual("no_violation", result["status"])

    def test_automatic_mode_excludes_manual_settings(self):
        args = ("--suggest-probes", "--inputs", "{}", "--radial-auto")
        self.assertIn("requires --radial-probes", self.cli(2, *args)["reason"])
        for flag, value in (("--radial-position", "middle"), ("--radial-scale", "1"),
                            ("--radial-wall-thickness", "0.5")):
            with self.subTest(flag=flag):
                self.assertIn("conflicts", self.cli(2, *args, "--radial-probes", flag, value)["reason"])

    def test_automatic_choice_switch_is_not_probe_motion(self):
        self.file.write_text("""
            h=32;
            difference() {
                cube([20,20,4],center=true);
                cylinder(h=h,r=2,$fn=32);
            }
        """)
        flags = ("--radial-probes", "--radial-auto", "--inputs")
        report = self.cli(0, "--suggest-probes", *flags, "{}")
        self.assertIs(report["radialAuto"], True)
        pairs = report["analysis"]["probeSuggestions"]["pairs"]
        self.assertEqual(4, len(pairs))
        self.assertEqual(dict(height=32, radius=2, centered=False, position="lower", scale=.25),
                         pairs[1]["radialChoice"])
        tracked = self.cli(0, "--track-probes", *flags, '{"h":[32,31,33]}')["analysis"]["probeTracking"]
        for i, pair in enumerate(pairs):
            ref = tracked["frames"][0]["pairs"][i]
            self.assertEqual(pair, {k: ref[k] for k in pair})
            self.assertEqual({"reference": i, "state": "position_changed"},
                             tracked["comparisons"][0]["matches"][i])
            other = tracked["comparisons"][1]["matches"][i]
            self.assertTrue(other["cutterChanged"])
            self.assertFalse(other["probeChanged"])
        prop = {"kind": "all", "checks": [{"kind": "disjoint_box", **pairs[1]["inner"]},
                                         {"kind": "contains_box", **pairs[1]["outer"]}]}
        for engine in ("symbolic", "native"):
            result = self.cli(0, "--inputs", "{}", "--geometry-engine", engine, "--geometry", json.dumps(prop))
            self.assertEqual("no_violation", result["status"])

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
