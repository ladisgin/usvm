"""Follow subtractive primitives across the paths of one finite-domain analysis."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class ProbeTrackingTest(unittest.TestCase):
    def cli(self, code, source, domains, *args):
        with tempfile.TemporaryDirectory() as work:
            model = Path(work) / "test.scad"
            model.write_text(source)
            cmd = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", model,
                   "--track-probes", "--inputs", json.dumps(domains), *args]
            proc = subprocess.run(cmd, text=True, capture_output=True, timeout=90)
            self.assertEqual(code, proc.returncode, (proc.stdout, proc.stderr))
            return json.loads(proc.stdout)

    def track(self, source, values, *, fixed=None, forks=False):
        result = self.cli(0, source, {"x": values, **(fixed or {})})
        self.assertEqual("observed", result["status"], result)
        analysis = result["analysis"]
        metrics = analysis["metrics"]
        self.assertEqual(0, metrics["geometryEvaluations"])
        self.assertEqual(len(values), metrics["completedModels"])
        if forks:
            self.assertGreater(metrics["forks"], 0)
        tracking = analysis["probeTracking"]
        self.assertEqual("x", tracking["parameter"])
        self.assertEqual(values, [frame["value"] for frame in tracking["frames"]])
        self.assertEqual(list(range(1, len(values))), [c["index"] for c in tracking["comparisons"]])
        return tracking

    def test_forwarded_optional_arguments_and_matrix(self):
        report = self.track("""
            x=5;
            module drill(h,r1,r2,r,d,d1,d2) {
                cylinder(h, r1=r1,r2=r2,r=r,d=d,d1=d1,d2=d2,center=true);
            }
            module tilted(a,v) { rotate(a=a,v=v) children(); }
            difference() {
                cube(40, center=true);
                multmatrix(m=[[1,0,0,x], [0,0,-1,0], [0,1,0,0], [0,0,0,1]])
                    tilted([90,0,0]) drill(16,2,2);
                multmatrix([[1,0,0,0],[0,1,0,0],[0,0,1,0.5*x]]) drill(8,d=2);
                multmatrix([[1,1,0,0],[0,1,0,0],[0,0,1,0]]) cube(1);
            }
        """, [5, 8])
        for frame in report["frames"]:
            x = frame["value"]
            self.assertEqual({"multmatrix": 1}, frame["skippedByOperator"])
            self.assertEqual(4, len(frame["pairs"]))
            first, _, second, _ = frame["pairs"]
            self.assertEqual([x-2,-2,8], first["faces"][0]["min"])
            self.assertEqual([1,1,x/2+4], second["faces"][1]["max"])
        for m in report["comparisons"][0]["matches"]:
            self.assertEqual("matched", m["state"])
            self.assertTrue(m["probeChanged"] and m["cutterChanged"])

    def test_radial_matches_keep_direction_and_nominal_faces(self):
        result = self.cli(0, """
            x=2;
            difference() {
                cube(40,center=true);
                rotate([90,0,0]) cylinder(r1=x,r2=x==4 ? 3 : x,h=20,center=true,$fn=16);
            }
        """, {"x": [2, 3, 4]}, "--radial-probes")
        self.assertIs(result["radialProbes"], True)
        self.assertEqual(0, result["analysis"]["metrics"]["geometryEvaluations"])
        report = result["analysis"]["probeTracking"]
        first, second, tapered = report["frames"]
        for frame in (first, second):
            x = frame["value"]
            self.assertEqual(["x-", "x+", "y-", "y+"], [pair["cap"] for pair in frame["pairs"]])
            for pair in frame["pairs"]:
                self.assertEqual([0, 1], [pair["key"], pair["occurrences"]])
                self.assertEqual([-x,10,-x], pair["faces"][0]["min"])
                self.assertEqual([x,-10,x], pair["faces"][1]["max"])
        self.assertEqual([], tapered["pairs"])
        self.assertEqual([-.125,-.125,1.625], first["pairs"][3]["inner"]["min"])
        self.assertEqual([dict(reference=i, current=i, state="matched", cutterChanged=True, probeChanged=True)
                          for i in range(4)], report["comparisons"][0]["matches"])
        self.assertEqual([dict(reference=i, state="unobserved") for i in range(4)],
                         report["comparisons"][1]["matches"])

    def test_distinguish_nominal_faces_from_probe_coordinates(self):
        report = self.track("""
            x=4; depth=5;
            difference() {
                cube(30);
                cube([x,2,depth],center=true);
                cylinder(r1=1,r2=x,h=depth);
                translate([x,0,0]) cylinder(r=1,h=depth);
                cube(2);
            }
        """, [4, 8], fixed={"depth": [5]})
        before, after = [frame["pairs"] for frame in report["frames"]]
        self.assertEqual([-2,-1,-2.5], before[0]["faces"][0]["min"])
        self.assertEqual([-4,-1,-2.5], after[0]["faces"][0]["min"])
        self.assertEqual(before[2]["faces"][0], after[2]["faces"][0])
        self.assertEqual([8,8,5], after[2]["faces"][1]["max"])
        self.assertEqual([7,-1,0], after[4]["faces"][0]["min"])
        matches = report["comparisons"][0]["matches"]
        self.assertEqual([True] * 6 + [False] * 2, [m["cutterChanged"] for m in matches])
        self.assertEqual([False] * 4 + [True] * 2 + [False] * 2, [m["probeChanged"] for m in matches])

    def test_branch_replacement_at_same_path_is_not_a_match(self):
        report = self.track("""
            x=true;
            module hole() { cube(2); }
            difference() { cube(10); if(x) hole(); else hole(); }
        """, [True, False], forks=True)
        a, b = [frame["pairs"][0] for frame in report["frames"]]
        self.assertEqual(a["path"], b["path"])
        self.assertEqual(a["inner"], b["inner"])
        self.assertNotEqual(a["key"], b["key"])
        self.assertEqual([{"reference": i, "state": "unobserved"} for i in (0, 1)],
                         report["comparisons"][0]["matches"])

    def test_children_and_root_keep_both_instantiations(self):
        report = self.track("""
            x=1;
            module twice() { children(); translate([x,0,0]) children(); }
            module hole() { cylinder(r=1,h=4); }
            difference() { cube(10); cube(1); }
            !difference() { cube(10); twice() hole(); hole(); }
        """, [1, 2])
        pairs = report["frames"][0]["pairs"]
        self.assertEqual(6, len(pairs))
        self.assertEqual(3, len({p["key"] for p in pairs}))
        self.assertTrue(all(p["occurrences"] == 1 for p in pairs))
        self.assertEqual([False, False, True, True, False, False],
                         [m["probeChanged"] for m in report["comparisons"][0]["matches"]])

    def test_reorder_insert_and_remove_by_iteration_value(self):
        report = self.track("""
            x=0;
            difference() {
                cube(20);
                for (i=x==0 ? [2,4] : x==1 ? [6,4,2] : [4])
                    translate([i,0,0]) cube(1);
            }
        """, [0, 1, 2])
        added, removed = [c["matches"] for c in report["comparisons"]]
        self.assertEqual([4,5,2,3], [m["current"] for m in added])
        self.assertTrue(all(not m["probeChanged"] for m in added))
        self.assertEqual(["unobserved", "unobserved", "matched", "matched"],
                         [m["state"] for m in removed])
        self.assertEqual([0,1], [m["current"] for m in removed[2:]])

    def test_duplicate_beyond_prefix_blocks_matching_in_both_directions(self):
        report = self.track("""
            x=0;
            difference() {
                cube(20);
                for (i=[1,2,3,4,5,6,7,8,x]) translate([i,0,0]) cube(1);
            }
        """, [1, 2])
        for frame in report["frames"]:
            self.assertTrue(frame["truncated"])
            self.assertEqual(16, len(frame["pairs"]))
        self.assertEqual(2, report["frames"][0]["pairs"][0]["occurrences"])
        matches = report["comparisons"][0]["matches"]
        self.assertEqual([{"reference": i, "state": "ambiguous"} for i in range(4)], matches[:4])
        self.assertEqual("matched", matches[4]["state"])

    def test_signed_zero_in_nested_loop_keys(self):
        report = self.track("""
            x=1;
            difference() {
                cube(10);
                for (i=[[0], [-0.0]]) cube(1);
                for (j=[x*0]) cube(2);
            }
        """, [-1, 1])
        matches = report["comparisons"][0]["matches"]
        self.assertEqual(["ambiguous"] * 4 + ["matched"] * 2, [m["state"] for m in matches])
        self.assertEqual(2, len(report["keys"]))

    def test_reject_undefined_iteration_identity(self):
        result = self.cli(3, "x=1; difference(){cube(10); for(i=[undef]) cube(x);}", {"x": [1, 2]})
        self.assertEqual("unsupported", result["status"], result)
        self.assertNotIn("probeTracking", result.get("analysis", {}))

    def test_no_partial_report_after_failed_assertion_or_budget(self):
        source = "x=1; assert(x<2); difference(){cube(10);cube(x);}"
        result = self.cli(1, source, {"x": [1, 2]})
        self.assertEqual("confirmed", result["replay"]["status"])
        self.assertNotIn("probeTracking", result["analysis"])
        result = self.cli(3, source, {"x": [1, 2]}, "--max-steps", "1")
        self.assertEqual("budget_exhausted", result["status"])
        self.assertNotIn("probeTracking", result.get("analysis", {}))

    def test_reject_invalid_domains(self):
        for domains in ({"x": [1]}, {"x": [1,2], "y": [1,2]}, {"x": [True, 2]},
                        {"x": [1,1.0]}, {"x": list(range(17))}):
            with self.subTest(domains=domains):
                result = self.cli(2, "x=1; y=1; cube(x+y);", domains)
                self.assertEqual("error", result["status"])
