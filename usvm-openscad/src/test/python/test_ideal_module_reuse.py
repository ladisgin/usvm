"""Reuse an expensive module's CSG only when its observable context agrees."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


# Exactly one for every index. The comprehension makes the module expensive
# without adding geometry nodes or using native geometry operations.
UNIT = "max([for(i=[0:8191]) (i+1)*2/(i+1)-1])"
LAST = dict(kind="contains_box", min=[4.25, .25, .25], max=[4.75, .75, .75])
WIDE = dict(LAST, min=[4.25, 1.25, .25], max=[4.75, 1.75, .75])


class IdealModuleReuseTest(unittest.TestCase):
    def analyze(self, body, query=LAST, *, reclaim=True):
        flags = ["--reclaim-call-nodes"] if reclaim else []
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "repeat.scad"
            path.write_text(body)
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path,
                "--standard", "2021.01", "--inputs", "{}", "--geometry-engine", "ideal-csg",
                "--geometry", json.dumps(query), "--max-steps", "5000000", "--max-nodes", "350000",
                *flags,
            ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        self.assertEqual((0, "ideal_satisfied"), (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        self.assertEqual("satisfied", analysis["idealCsg"]["relation"])
        self.assertEqual(0, analysis["metrics"]["geometryEvaluations"])
        return analysis

    def test_same_part_keeps_each_outer_translation(self):
        body = f"""
            module part() {{ cube({UNIT}); }}
            translate([0,0,0]) part();
            translate([2,0,0]) part();
            translate([4,0,0]) part();
        """
        original = self.analyze(body, reclaim=False)
        repeated = self.analyze(body)
        self.assertEqual(original["idealCsg"], repeated["idealCsg"])
        a, b = original["metrics"], repeated["metrics"]
        self.assertEqual(a["geometryNodes"], b["geometryNodes"])
        self.assertEqual(0, a.get("reusedModuleCalls", 0))
        self.assertGreater(b.get("reusedModuleCalls", 0), 0)
        self.assertLess(b["steps"], a["steps"])

    def test_ordinary_and_special_arguments_change_the_part(self):
        for width in ("w", "$w"):
            with self.subTest(width=width):
                formal = "w" if width == "w" else ""
                body = f"""
                    module part({formal}) {{ cube([{UNIT},{width},1]); }}
                    part({width}=1);
                    translate([4,0,0]) part({width}=2);
                """
                self.analyze(body, WIDE)

    def test_parent_name_can_change_the_part_at_equal_call_depth(self):
        body = f"""
            module part() {{ cube([{UNIT}, parent_module()=="wide" ? 2 : 1, 1]); }}
            module narrow() {{ part(); }}
            module wide() {{ part(); }}
            narrow();
            translate([4,0,0]) wide();
        """
        self.analyze(body, WIDE)

    def test_inner_assertion_runs_for_each_instance(self):
        body = f"""
            module part() {{ w={UNIT}; assert(w==1); cube(w); }}
            part();
            translate([4,0,0]) part();
        """
        metrics = self.analyze(body)["metrics"]
        self.assertEqual(2, metrics["assertionChecks"])
        self.assertEqual(0, metrics.get("reusedModuleCalls", 0))

    def test_supplied_values_are_evaluated_before_each_lookup(self):
        body = f"""
            module part(w) {{ cube(w*{UNIT}); }}
            part(assert(true) 1);
            translate([4,0,0]) part(assert(true) 1);
        """
        metrics = self.analyze(body)["metrics"]
        self.assertEqual(2, metrics["assertionChecks"])
        self.assertEqual(1, metrics["reusedModuleCalls"])

    def test_changed_child_requires_a_new_body(self):
        body = f"""
            module part() {{ scale({UNIT}) children(); }}
            part() cube(1);
            translate([4,0,0]) part() cube(2);
        """
        self.analyze(body, WIDE)
