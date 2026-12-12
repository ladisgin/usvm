"""Exercise interval data dependencies and lazy identity comprehensions."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class IntervalInteractionTest(unittest.TestCase):
    def check(self, source, inputs, expected="no_violation", mode=None):
        with tempfile.TemporaryDirectory() as tmp:
            model = Path(tmp) / "case.scad"
            model.write_text(source)
            args = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", model, "--inputs", json.dumps(inputs)]
            if mode:
                args += ["--trig-mode", mode, "--interval-max-boxes", "1"]
            proc = subprocess.run(args, text=True, capture_output=True, timeout=60)
            self.assertEqual(proc.returncode, int(expected == "confirmed"), (proc.stdout, proc.stderr))
            report = json.loads(proc.stdout)
            self.assertEqual(expected, report["status"], report)
            if mode:
                self.assertEqual(1, report["analysis"]["metrics"]["boxesChecked"])
            return report

    def test_correlated_products_and_integer_boundary(self):
        for mode in ("interval", "taylor"):
            self.check("""
                p=1;
                assert(max([for(i=[-1,1]) p*i])==p);
                assert([for(i=[1,2]) p*i][1]/2==p);
                f=function(x) floor(x);
                assert(f(p)<=p);
                assert(len([for(i=[1,2]) if(i<=p) i])==floor(p));
            """, {"p": {"real": [1, 2]}}, mode=mode)
            self.check("p=1;assert(len([for(i=[1,2]) if(i<p) i])==floor(p));",
                       {"p": {"real": [1, 2]}}, "confirmed", mode)

    def test_range_fields_and_numeric_indices(self):
        domain = {"x": {"real": [0.5, 1]}}
        self.check("""
            x=1;
            assert([1,2][x]>0);
            assert(is_num([0:x:2].begin));
            assert([0:x:2].step==x && [x:1:2].begin==x && [0:1:x].end==x);
        """, domain, mode="interval")
        self.check("x=1;assert([1,2][x]>1);", domain, "confirmed", "interval")
        self.check("x=1;assert([0:x:2].begin==1);", domain, "confirmed", "interval")
        self.check("x=1; y=[0:x:assert(x<1) 2].begin;\nassert(y==0);", domain, "confirmed", "interval")

    def test_identity_comprehension_observes_native_threshold(self):
        source = """
            n=1;
            assert(len([for(i=[0:n-1]) i])==(n>=1000000 ? 0 : n));
            assert(len([for(i=[0:0:10]) i])==0);
            assert(len([for(i=[0:0.1:0.3]) i])==4);
            assert(len([for(i=[5:-2:1]) i])==3);
        """
        result = self.check(source, {"n": [99999, 100000, 100001, 999999, 1000000, 1000001]})
        self.assertLess(result["analysis"]["metrics"]["steps"], 1000)
        result = self.check("n=100000;assert(len([for(i=[0:n]) i])<=100000);",
                            {"n": [99999, 100000]}, "confirmed")
        self.assertEqual({"n": 100000}, result["analysis"]["inputs"])

    def test_effects_and_filters_are_preserved(self):
        self.check("v=len([for(i=[0:assert(false) 2]) i]);\nassert(v==3);", {}, "confirmed")
        self.check("v=len([for(i=[0:2]) assert(i<2) i]);\nassert(v==3);", {}, "confirmed")
        self.check("assert(len([for(i=[0:2]) if(i<2) i])==2);", {})
        self.check("function len(v)=7;assert(len([for(i=[0:2]) i])==7);", {})
