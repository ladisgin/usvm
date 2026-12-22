"""Follow a moving pair of cuts only when its source positions remain unambiguous."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class SignedSlotTest(unittest.TestCase):
    def cli(self, source, values, *flags, code=0):
        with tempfile.TemporaryDirectory() as work:
            model = Path(work) / "test.scad"
            model.write_text(source)
            cmd = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", model,
                   "--inputs", json.dumps({"x": values}), *flags]
            run = subprocess.run(cmd, text=True, capture_output=True, timeout=90)
            self.assertEqual(code, run.returncode, (run.stdout, run.stderr))
            return json.loads(run.stdout)

    def track(self, source, values, *flags, signed=True):
        options = ["--track-probes", *flags]
        if signed:
            options.append("--track-signed-slots")
        report = self.cli(source, values, *options)
        self.assertEqual("observed", report["status"], report)
        if signed:
            self.assertIs(report["trackSignedSlots"], True)
        else:
            self.assertNotIn("trackSignedSlots", report)
        analysis = report["analysis"]
        self.assertEqual(0, analysis["metrics"]["geometryEvaluations"])
        self.assertEqual(len(values), analysis["metrics"]["completedModels"])
        tracking = analysis["probeTracking"]
        self.assertEqual(values, [f["value"] for f in tracking["frames"]])
        self.assertEqual(list(range(1, len(values))), [c["index"] for c in tracking["comparisons"]])
        return tracking

    def test_requires_probe_tracking(self):
        result = self.cli("x=2; cube(x);", [2, 3], "--track-signed-slots", code=2)
        self.assertEqual("error", result["status"])
        self.assertIn("--track-probes", result["reason"])

    def test_moving_holes_under_render_preserve_exact_keys_and_other_loop_frames(self):
        source = """
            x=2;
            module holes() {
                for (ox=[-x,x+1]) translate([ox,0,0]) children();
            }
            render() difference() {
                cube(40,center=true);
                for (part=["head","shaft"])
                    holes() cylinder(r=part=="head" ? 2 : 1,h=8,center=true);
            }
        """
        args = (source, [2, 3, 4], "--radial-probes")
        plain = self.track(*args, signed=False)
        report = self.track(*args)
        self.assertEqual(plain["keys"], report["keys"])
        for old, frame in zip(plain["frames"], report["frames"]):
            x = frame["value"]
            self.assertEqual(16, len(frame["pairs"]))
            for i, pair in enumerate(frame["pairs"]):
                slot = pair["slot"]
                key = report["keys"][pair["key"]]
                position = next(j for j, call in enumerate(key) if call[0] == "for" and call[6] == "ox")
                index = i // 4 % 2
                self.assertEqual(dict(frame=position, index=index, values=[-x, x+1], occurrences=1), slot)
                self.assertEqual(slot["values"][index], key[position][7])
                self.assertEqual(old["pairs"][i], {k: v for k, v in pair.items() if k != "slot"})
        for comparison in plain["comparisons"]:
            self.assertEqual([dict(reference=i, state="unobserved") for i in range(16)], comparison["matches"])
        for comparison in report["comparisons"]:
            self.assertEqual([dict(reference=i, current=i, state="matched", basis="signed_slot",
                                   cutterChanged=True, probeChanged=True) for i in range(16)], comparison["matches"])

    def test_exact_matches_take_precedence_over_position(self):
        source = "x=2; difference(){ cube(20); for(i=[-x,x]) translate([i,0,0]) cube(1); }"
        report = self.track(source, [2, -2])
        self.assertEqual([dict(reference=i, current=j, state="matched", basis="exact",
                               cutterChanged=False, probeChanged=False) for i, j in enumerate([2, 3, 0, 1])],
                         report["comparisons"][0]["matches"])
        changed_sign = self.track(source, [2, -3])
        self.assertEqual([dict(reference=i, state="unobserved") for i in range(4)],
                         changed_sign["comparisons"][0]["matches"])
        mixed = self.track(source.replace("[-x,x]", "[-2,x]"), [2, 3])
        self.assertEqual(["exact", "exact", "signed_slot", "signed_slot"],
                         [m["basis"] for m in mixed["comparisons"][0]["matches"]])

    def test_both_entries_must_be_nonzero_numbers_of_opposite_sign(self):
        report = self.track("""
            x=2; difference() {
                cube(20);
                for(i=[-x,0]) cube(1);
                for(i=[x,-0.0]) cube(1);
                for(i=[x,x+1]) cube(1);
                for(i=[-x,true]) cube(1);
            }
        """, [2, 4])
        for frame in report["frames"]:
            self.assertEqual(16, len(frame["pairs"]))
            self.assertTrue(all("slot" not in p for p in frame["pairs"]))
        matches = report["comparisons"][0]["matches"]
        self.assertEqual([None, None, "exact", "exact"] * 2 + [None] * 6 + ["exact"] * 2,
                         [m.get("basis") for m in matches])

    def test_only_one_direct_two_element_iterator_is_eligible(self):
        for loop in ("for(i=[for(k=[-1,1]) k*x])", "for(i=[each [-x],x])", "for(i=[-x,x,x+1])",
                     "for(i=v)", "for(i=[-x:2*x:x])", "for(i=x==2 ? [-x,x] : [x])",
                     "for(i=[-x,x],j=[1])", "for(j=[-1,1]) for(i=[-x,x])"):
            with self.subTest(loop=loop):
                source = "x=2; v=[-x,x]; difference(){ cube(20); " + loop + " translate([i,0,0]) cube(1); }"
                report = self.track(source, [2, 4])
                for frame in report["frames"]:
                    self.assertTrue(frame["pairs"])
                    self.assertTrue(all("slot" not in p for p in frame["pairs"]))
                self.assertTrue(all(m["state"] == "unobserved" for m in report["comparisons"][0]["matches"]))

    def test_skipped_invalid_sibling_does_not_invalidate_the_exact_key(self):
        report = self.track("""
            x=2; difference() {
                cube(20);
                for(i=[-1,undef]) if(i==-1) cube(x);
                for(i=[x,-1/0]) if(i==x) cube(x);
            }
        """, [2, 3])
        for frame in report["frames"]:
            self.assertEqual(4, len(frame["pairs"]))
            self.assertTrue(all("slot" not in p for p in frame["pairs"]))
        self.assertEqual(["exact", "exact", None, None],
                         [m.get("basis") for m in report["comparisons"][0]["matches"]])

    def test_radial_section_switch_does_not_count_as_motion(self):
        report = self.track("""
            x=32; difference() {
                cube(100);
                for(i=[-x,x]) translate([i,0,0]) cylinder(h=x,r=2);
            }
        """, [32, 40, 31], "--radial-probes", "--radial-auto")
        self.assertEqual(["lower", "lower", "middle"],
                         [f["pairs"][0]["radialChoice"]["position"] for f in report["frames"]])
        self.assertEqual([dict(reference=i, state="unobserved") for i in range(8)],
                         report["comparisons"][0]["matches"])
        self.assertEqual([dict(reference=i, state="position_changed") for i in range(8)],
                         report["comparisons"][1]["matches"])

    def test_branch_replacement_and_change_of_another_iterator_break_identity(self):
        for cut in ("if(x==2) hole(); else hole();", "for(j=[x]) hole();"):
            with self.subTest(cut=cut):
                source = "x=2; module hole(){cube(1);} difference(){cube(20); for(i=[-x,x]) " + cut + "}"
                report = self.track(source, [2, 3])
                before, after = [f["pairs"] for f in report["frames"]]
                self.assertEqual([p["path"] for p in before], [p["path"] for p in after])
                self.assertEqual([dict(reference=i, state="unobserved") for i in range(4)],
                                 report["comparisons"][0]["matches"])

    def test_missing_cut_on_last_input_prevents_a_partial_slot_match(self):
        report = self.track("""
            x=2; difference() {
                cube(20);
                for(i=[-x,x]) if(i!=-4) translate([i,0,0]) cube(1);
            }
        """, [2, 3, 4])
        self.assertEqual([4, 4, 2], [len(f["pairs"]) for f in report["frames"]])
        for comparison in report["comparisons"]:
            matches = comparison["matches"]
            self.assertEqual([dict(reference=i, state="unobserved") for i in range(2)], matches[:2])
            self.assertEqual([None, None, "signed_slot", "signed_slot"], [m.get("basis") for m in matches])
            self.assertEqual([0, 1] if comparison["index"] == 2 else [2, 3], [m["current"] for m in matches[2:]])

    def test_duplicate_slot_beyond_sixteen_pairs_blocks_even_earlier_comparisons(self):
        # Repeat the outer key only on the last input. Seeded draws make the
        # exact iteration values distinct, so only the slot census sees the duplicate.
        report = self.track("""
            x=2; seed=rands(0,1,0,42);
            difference() {
                cube(40);
                for(j=[0,1,2,3,x==4 ? 0 : 4])
                    for(i=[-x-rands(0,1,1)[0], x+rands(0,1,1)[0]])
                        translate([i,j,0]) cube(1);
            }
            assert(rands(0,1,1)[0]==rands(0,1,11,42)[10]);
        """, [2, 3, 4])
        for frame in report["frames"]:
            self.assertTrue(frame["truncated"])
            self.assertEqual(16, len(frame["pairs"]))
            self.assertTrue(all(p["occurrences"] == 1 for p in frame["pairs"]))
            count = 2 if frame["value"] == 4 else 1
            self.assertEqual([count] * 4 + [1] * 12, [p["slot"]["occurrences"] for p in frame["pairs"]])
        for comparison in report["comparisons"]:
            self.assertEqual([dict(reference=i, state="ambiguous") for i in range(4)], comparison["matches"][:4])
            self.assertEqual([None] * 4 + ["signed_slot"] * 12, [m.get("basis") for m in comparison["matches"]])
