"""Ordered choice is only necessary when an enclosure cannot answer the query."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class NestedExtremaTest(unittest.TestCase):
    def run_query(self, source, names, *args, expected="no_violation"):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "nested.scad"
            path.write_text("".join(f"{v}=1; " for v in names) + source)
            proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", str(path),
                                   "--inputs", json.dumps(dict.fromkeys(names, {"real": [1, 3]})),
                                   "--trig-mode", "interval", "--interval-max-boxes", "1", *args],
                                  capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        self.assertEqual((int(expected == "confirmed"), expected), (proc.returncode, report["status"]), report)
        return report["analysis"]

    def test_dimensions_and_arithmetic_use_enclosures(self):
        names = [f"{letter}{i}" for i in range(8) for letter in "xyzw"]
        terms = [f"2*max([min(x{i},y{i}),max(z{i},w{i})])+1" for i in range(8)]
        checks = "".join(f"assert({term}<=7);" for term in terms)
        shapes = "".join(f"cube([2,2,{term}]);" for term in terms)
        box = {"kind": "disjoint_box", "min": [0, 0, 7.5], "max": [1, 1, 9]}
        report = self.run_query(checks + shapes, names, "--geometry", json.dumps(box))
        metrics = report["metrics"]
        self.assertEqual((0, 0, 0), (metrics["forks"], metrics["geometryEvaluations"], metrics["pointsChecked"]))
        self.assertEqual(8, metrics["assertionChecks"])

    def test_ambiguous_order_is_resolved_for_correlated_expressions(self):
        self.run_query("m=max(min(x,y),max(z,w)); assert(m>=z);", "xyzw")
        self.run_query("m=min(x,y); assert(m-x<=0);", "xy")
        self.run_query("m=max(x,y); assert(m-x<0);", "xy", expected="confirmed")
        self.run_query("m=max(x,y); assert(1-2*m > -5);", "xy", expected="confirmed")

    def test_guard_after_assignment_narrows_nested_dimensions_without_selecting_operands(self):
        # All four inputs are initially in [1,3]. On the selected path
        # only x and y need to be narrowed in order to bound both heights.
        source = """
            m=max(x,y);
            h=1+2*min(m,max(z,w));
            use_m=x<=2 && y<=2;
            cube([use_m?m:1,1,1]);
            cube([1,1,use_m?h:1]);
        """
        probes = {"kind": "all", "checks": [
            {"kind": "disjoint_box", "min": [2.5,.2,.2], "max": [2.7,.6,.6]},
            {"kind": "disjoint_box", "min": [.2,.2,5.5], "max": [.6,.6,5.7]},
        ]}
        report = self.run_query(source, "xyzw", "--geometry", json.dumps(probes))
        self.assertEqual(0, report["metrics"]["pointsChecked"])

    def test_container_consumers_can_request_a_range_without_forcing_scalar_identity(self):
        self.run_query("""
            m=max(x,y);
            assert(cross([m+1,0],[0,1])>0);
            assert(is_num([0,1,2,3,4][m+1]));
            assert(lookup(0,[[0,2*m],[1,8]])>=1);
        """, "xy")
