"""Check name-based tail calls against each selected OpenSCAD executable."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class TailLookupTest(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.source = Path(workspace.name) / "tail.scad"
        self.standard = "2021.01"
        self.executable = "openscad"

    def native(self, text, *, failure=False):
        self.source.write_text(text, encoding="utf-8")
        proc = subprocess.run([self.executable, "-o", self.source.with_suffix(".csg"), self.source],
                              check=True, capture_output=True, text=True, timeout=30)
        lines = proc.stderr.splitlines()
        errors = [line for line in lines if line.startswith("ERROR:")]
        self.assertEqual(len(errors), int(failure), proc.stderr)
        if failure:
            self.assertIn("Assertion", errors[0])
        return [json.loads(line.removeprefix("ECHO: ")) for line in lines if line.startswith("ECHO: ")]

    def analyze(self, expected, *flags):
        proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.source,
                               "--standard", self.standard, "--openscad", self.executable, *flags],
                              capture_output=True, text=True, timeout=90)
        self.assertEqual({"no_violation": 0, "confirmed": 1, "budget_exhausted": 3, "unsupported": 3}[expected],
                         proc.returncode, (proc.stdout, proc.stderr))
        report = json.loads(proc.stdout)
        self.assertEqual(expected, report["status"], report)
        self.assertEqual(self.standard, report["profile"]["standard"])
        return report

    def exercise(self):
        # In 2021 the call-site identifier matters even for the same function
        # object, whether the alias is global or supplied as a parameter.
        legacy = self.standard == "2021.01"
        value = 1 if legacy else 2
        echoes = self.native("""
            f=let(f=function(n)2) function(n) n==0 ? 1 : f(n-1);
            g=f;
            h=let(h=function()2) function() h()+1;
            function first(f)=f(1);
            function second(g)=g(1);
            function other(n)=n==0 ? 1 : let(other=function(n)2) other(n-1);
            k=let(k=function(n)2) function(n) n==0 ? 1 : let(i=n-1) assert(n>0) echo(9) k(i);
            echo([f(1),g(1),h(),first(g),second(g),other(1)]);
            echo(k(1));
            assert(true);
        """)
        self.assertEqual([[value, 2, 3, value, 2, value], 9, value], echoes)
        analysis = self.analyze("no_violation", "--observe-echo")["analysis"]
        self.assertEqual([[v] for v in echoes],
                         [[a["value"] for a in e["arguments"]] for e in analysis["echoEvents"]])

        self.native("p=1; f=let(f=function(n)2)function(n)n==0?1:f(n-1);\nassert(f(p)==2);",
                    failure=legacy)
        report = self.analyze("confirmed" if legacy else "no_violation", "--inputs", '{"p":[1,2]}')
        if legacy:
            self.assertIn(report["analysis"]["inputs"]["p"], (1, 2))
            self.assertEqual(2, report["analysis"]["source"]["line"])
            self.assertEqual("confirmed", report["replay"]["status"])
        else:
            self.assertEqual(2, report["analysis"]["metrics"]["completedModels"])

    def test_legacy(self):
        self.exercise()

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_RC1"), "requires OpenSCAD RC1")
    def test_rc1(self):
        self.standard = "2026.11-RC1"
        self.executable = os.environ["USVM_TEST_OPENSCAD_RC1"]
        self.exercise()

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_DEV"), "requires OpenSCAD development")
    def test_dev(self):
        self.standard = "2026-dev"
        self.executable = os.environ["USVM_TEST_OPENSCAD_DEV"]
        self.exercise()

    def test_tail_defaults_and_special_arguments(self):
        echoes = self.native("""
            n=42;
            function t(n,d=n)=n==0?d:t(n-1);
            function u(n,d=n)=n==0?d:u(n-1)+0;
            echo([t(3),t(5),u(3),u(5)]);
            function r(n,$x=1)=n==0?$x:let($x=8)r(n-1,$x=9);
            function a(n,y=0,$x=1)=n==0?y:a(n-1,y=$x,$x=9);
            function c(n,y=2)=n==0?y:c(n-1,y=3,8);
            echo([r(1),a(1),c(1)]);
            function h(n,d=echo(7)1)=n==0?d:h(n-1,d=9);
            echo(h(2));
            assert(true);
        """)
        self.assertEqual([[3, 3, 42, 42], [8, 1, 8], 7, 9], echoes)
        analysis = self.analyze("no_violation", "--observe-echo", "--reclaim-call-nodes")["analysis"]
        self.assertEqual([[v] for v in echoes],
                         [[a["value"] for a in e["arguments"]] for e in analysis["echoEvents"]])

    def test_independent_paths_and_call_sites_have_distinct_default_caches(self):
        self.source.write_text("""
            p=1;
            function t(n,d=n)=n==0?d:n>2?t(n-1):t(n-1);
            a=p==1?t(1):t(2);
            assert(a==p);
            assert(t(5)==p);
            function v(n,d=n)=n==0?d:n>2?v(0):v(0);
            assert(v(5)==5 && v(2)==2);
        """, encoding="utf-8")
        self.analyze("no_violation", "--inputs", '{"p":[1,2]}', "--share-bindings")

    def test_legacy_tail_additional_names_and_captured_parameters(self):
        for body, expected in (
            ("x=7; function f(n)=n==0?x:f(n-1,x=9);", 9),
            ("x=7; f=function(n)n==0?x:f(n-1,x=9);", 9),
            ("function f(n,x=undef)=n==0?x():f(n-1,function()n);", 0),
            ("function f(n,x=function()n)=n==0?x():f(n-1);", 0),
            ("function f(n,x=undef)=n==0?x():let(a=n)f(n-1,function()a);", 1),
        ):
            with self.subTest(body=body):
                echoes = self.native(body + "\necho(f(1));\nassert(f(1)!=" + str(expected) + ");", failure=True)
                self.assertEqual([expected], echoes)
                report = self.analyze("confirmed", "--share-bindings", "--reclaim-call-nodes")
                self.assertEqual(3, report["analysis"]["source"]["line"])
        self.native("""
            x=7;
            function f(n)=n==0?x:f(n-1);
            assert(f(1,x=9)==9);
            function make(n,g=undef)=n==0?g:let(y=function()n)make(n-1,y);
            a=make(2); b=make(1);
            assert(a()==0 && b()==0);
        """)
        self.analyze("no_violation", "--reclaim-call-nodes")

    def test_default_cache_follows_source_sites_across_specializations(self):
        for calls in ("a=f(1,x=7); b=f(2);", "a=f(1); b=f(2,x=7);"):
            self.native("n=42; function f(n,d=n)=n==0?d:f(0); " + calls +
                        "\nassert(b==2);", failure=True)
            self.analyze("confirmed")

    def test_order_sensitive_first_use_of_default_cache_is_inconclusive(self):
        prefix = "n=42; function f(n,d=n)=n==0?d:f(n-1); "
        for body in ("function h(a,b)=[a,b]; assert(h(f(1),f(2))==[1,1]);",
                     "function h(a,b=f(2))=[a,b]; assert(h(f(1))==[1,1]);",
                     "h=function(a,b=f(2))[a,b]; assert(h(f(1))==[1,1]);"):
            self.source.write_text(prefix + body, encoding="utf-8")
            report = self.analyze("unsupported")
            self.assertIn("argument evaluation order", report["analysis"]["reason"])
        self.source.write_text(prefix + "a=f(1); function h(a,b)=[a,b]; assert(h(f(1),f(2))==[1,1]);",
                               encoding="utf-8")
        self.analyze("no_violation")

    def test_legacy_tail_calls_reuse_frames_but_spend_steps(self):
        self.native("f=let(f=function(n)2)function(n)n==0?1:f(n-1); assert(f(500)==1);")
        report = self.analyze("no_violation", "--max-call-depth", "2")
        self.assertLessEqual(report["analysis"]["metrics"]["maxCallDepth"], 2)
        # Keep the infinite recursion entirely inside the bounded machine.
        self.source.write_text("f=let(f=function()2)function()f(); echo(f());", encoding="utf-8")
        exhausted = self.analyze("budget_exhausted", "--observe-echo", "--max-call-depth", "2", "--max-steps", "100")
        self.assertEqual("Instruction budget exceeded", exhausted["analysis"]["reason"])
        # With a larger machine budget the per-activation native limit wins.
        exhausted = self.analyze("budget_exhausted", "--observe-echo", "--max-steps", "3000000")
        self.assertEqual("OpenSCAD 2021 tail recursion limit exceeded", exhausted["analysis"]["reason"])
