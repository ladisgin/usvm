"""Closures escaping a block initializer and a C-style comprehension."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class ClosureFramesTest(unittest.TestCase):
    def check(self, body, witness=None):
        with tempfile.TemporaryDirectory() as folder:
            source = Path(folder) / "frames.scad"
            source.write_text("p=1; x=1;\n" + body)
            for p in (1, 2):
                out = source.with_suffix(".echo")
                subprocess.run(["openscad", "-D", f"p={p}", "-o", out, source], check=True, timeout=30)
                log = out.read_text()
                self.assertNotIn("WARNING:", log)
                self.assertEqual(p == witness, "ERROR: Assertion" in log, log)
            run = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", source,
                                  "--inputs", '{"p":[1,2]}', "--share-bindings"],
                                 capture_output=True, text=True, timeout=60)
            report = json.loads(run.stdout)
            if witness is None:
                self.assertEqual("no_violation", report["status"], report)
                self.assertEqual(2, report["analysis"]["metrics"]["completedModels"])
            else:
                self.assertEqual("confirmed", report["status"], report)
                self.assertEqual({"p": witness}, report["analysis"]["inputs"])

    def test_nested_factory_captures_later_local(self):
        self.check("module m(){function make()=function() x; f=make(); x=p; assert(f()==1);} m();", 2)
        self.check("module m(){function make(f=function() x)=f; f=make(); a=f(); x=p; assert([a,f()]==[1,p]);} m();")

    def test_initializer_and_last_update_are_visible(self):
        self.check("assert([for(f=function() x,x=p,i=0;i<1;i=i+1) f()]==[1]);", 2)
        self.check("""
            fs=[for(i=0;i<3;i=i+1) function()i];
            assert([for(f=fs) f()]==[3,3,3]);
            assert([for(i=0,f=function()x;i<3;i=i+1,x=p+i) f()]==[1,p+1,p+2]);
            assert([for(i=0,f=function()i,j=-1;i<3;i=i+1,j=f()) [i,j,f()]]
                   ==[[0,-1,0],[1,0,1],[2,1,2]]);
            gs=[for(i=0,f=function()i;i<3;f=function()i,i=i+1) f];
            assert([for(g=gs) g()]==[3,1,2]);
        """)
