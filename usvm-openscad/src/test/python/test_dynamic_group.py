"""Exercise legacy module calls that bind several special variables together."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class DynamicGroupTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.source = Path(work.name) / "bindings.scad"

    def analyze(self, source, expected, *args):
        self.source.write_text(source, encoding="utf-8")
        proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.source,
                               "--standard", "2021.01", *args],
                              capture_output=True, text=True, timeout=90)
        report = json.loads(proc.stdout)
        self.assertEqual({"no_violation": 0, "confirmed": 1, "unsupported": 3}[expected],
                         proc.returncode, report)
        self.assertEqual(expected, report["status"], report)
        return report

    def test_children_observe_independent_specials_and_updated_ancestor_list(self):
        source = """
            p=1;
            $parents=[4];
            $scale=3;
            function push(stack,v)=concat(stack,[v]);
            module assign_group(){children();}
            assign_group($width=p*$scale, $kind="bar", $parents=push($parents,p))
                assert($parents==[4,p] && $kind=="bar" && $width==3);
            assert($parents==[4]);
        """
        for flags in ([], ["--observe-echo"]):
            self.analyze(source, "no_violation", "--inputs", '{"p":[1]}', *flags)
            report = self.analyze(source, "confirmed", "--inputs", '{"p":[1,2]}', *flags)
            self.assertEqual({"p": 2}, report["analysis"]["inputs"])
            self.assertEqual("confirmed", report["replay"]["status"])

    def test_group_drives_geometry_through_children(self):
        source = """
            p=1;
            $base=1;
            function width(n)=n+$base;
            module assign_group(){children();}
            assign_group($width=width(p), $depth=2, $height=1)
                cube([$width,$depth,$height]);
        """
        query = {"kind": "bounds", "min": [0, 0, 0], "max": [2, 2, 1], "tolerance": 0.001}
        args = ("--geometry", json.dumps(query), "--geometry-engine", "symbolic")
        self.analyze(source, "no_violation", "--inputs", '{"p":[1]}', *args)
        report = self.analyze(source, "confirmed", "--inputs", '{"p":[1,2]}', *args)
        self.assertEqual({"p": 2}, report["analysis"]["inputs"])
        self.assertEqual([3, 2, 1], report["replay"]["observation"]["max"])

    def test_nested_legacy_special_defaults_and_imports(self):
        (self.source.parent / "lib.scad").write_text("$fn=13; function f(x)=x;", encoding="utf-8")
        for decl in ("f=function(x,$fn=13) x;", "use <lib.scad>"):
            prefix = decl + """
                $fn=12;
                function read()=$fn;
                module a(){assert($fn==12);}
                module b(x){assert(x==12);}
            """
            for flags in ([], ["--observe-echo"]):
                with self.subTest(decl=decl, flags=flags):
                    for call in ("a($fn=f($fn),$b=2);", "b(x=f(read()),$a=2,$b=3);",
                                 "assert(f($fn)==12);"):
                        report = self.analyze(prefix + call, "confirmed", *flags)
                        self.assertEqual("confirmed", report["replay"]["status"])
                    self.analyze(prefix + "a($fn=f(12),$b=2); assert(f(read())==13 && $fn==12);",
                                 "no_violation", *flags)

    def test_imported_module_specials_precede_child_initializers(self):
        (self.source.parent / "lib.scad").write_text("""
            $fn=13; x=13; top=$parent_modules;
            module m(a){assert(a==13 && $fn==13 && is_undef(top)); children();}
        """, encoding="utf-8")
        source = """
            use <lib.scad>
            $fn=12; x=12;
            m(x){
                $fn=7;
                x=$fn;
                assert($fn==13 && x==13);
            }
            assert($fn==12 && x==12);
        """
        self.analyze(source, "no_violation")
        self.analyze(source.replace("$fn=7", "$fn=assert(false) 7"), "confirmed")

    def test_ambiguous_special_override_and_discarded_actuals(self):
        prefix = "$fn=12; f=function(x,$fn=13) x; module a(){assert($fn==12);} "
        for flags in ([], ["--observe-echo"]):
            self.analyze(prefix + "a($fn=f($fn,14),$b=2);", "unsupported", *flags)
            self.analyze(prefix + "a($fn=f(x=assert(false) 0,12),$b=2);", "no_violation", *flags)

    def test_only_executed_sibling_reads_make_order_ambiguous(self):
        prefix = """
            p=0;
            $other=1;
            function read_other()=$other;
            function indirect()=read_other();
            module assign_group(){children();}
        """
        for expr in ("$other", "indirect()"):
            source = prefix + f"""
                assign_group($a=p==0 ? 1 : {expr}, $other=2, $third=3)
                    assert($a>0 && $other==2);
            """
            for flags in ([], ["--observe-echo"]):
                with self.subTest(expr=expr, flags=flags):
                    self.analyze(source, "no_violation", "--inputs", '{"p":[0]}', *flags)
                    self.analyze(source, "unsupported", "--inputs", '{"p":[1]}', *flags)
                    self.analyze(source, "unsupported", "--inputs", '{"p":[0,1]}', *flags)


if __name__ == "__main__":
    unittest.main()
