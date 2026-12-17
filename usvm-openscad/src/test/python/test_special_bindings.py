"""Check dynamic call frames and child numbering against each native dialect."""
import itertools
import json
import os
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest


class SpecialBindingsTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.source = self.root / "model.scad"
        self.standard = "2021.01"
        self.exe = "openscad"

    def native(self, p, width=None):
        out = self.root / ("part.csg" if width is None else "part.stl")
        out.unlink(missing_ok=True)
        args = ["-D", f"p={p}", "-o", out]
        if width is not None:
            args += ["--export-format", "binstl"]
            if self.standard != "2021.01":
                args += ["--backend=CGAL"]
        proc = subprocess.run([self.exe, *args, self.source], check=True, capture_output=True, text=True, timeout=30)
        errors = [s for s in proc.stderr.splitlines() if s.startswith("ERROR:")]
        if width is not None:
            self.assertFalse(errors)
            data = out.read_bytes()
            self.assertEqual(12, struct.unpack_from("<I", data, 80)[0])
            vertices = {struct.unpack_from("<3f", data, 96 + 50*i + 12*j) for i in range(12) for j in range(3)}
            self.assertEqual(set(itertools.product([0, width], [0, 1], [0, 1])), vertices)
        return errors, [json.loads(s[6:]) for s in proc.stderr.splitlines() if s.startswith("ECHO: ")]

    def analyze(self, failure, *flags):
        run = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.source,
                              "--standard", self.standard, "--openscad", self.exe, "--inputs", '{"p":[12,13]}',
                              *flags], capture_output=True, text=True, timeout=90)
        self.assertEqual(int(failure), run.returncode, (run.stdout, run.stderr))
        result = json.loads(run.stdout)
        self.assertEqual("confirmed" if failure else "no_violation", result["status"], result)
        if failure:
            self.assertEqual({"p": 12}, result["analysis"]["inputs"])
            self.assertEqual("confirmed", result["replay"]["status"])
        else:
            self.assertEqual(2, result["analysis"]["metrics"]["completedModels"])
        return result

    def check_assertion(self, source, failure, line):
        self.source.write_text(source)
        for p in (12, 13):
            errors, _ = self.native(p)
            if failure and p == 12:
                self.assertEqual(1, len(errors))
                self.assertIn("Assertion", errors[0])
                self.assertTrue(errors[0].endswith(f"line {line}"), errors)
            else:
                self.assertEqual([], errors)
        for flags in ([], ["--observe-echo"]):
            result = self.analyze(failure, *flags)
            if failure:
                self.assertEqual(line, result["analysis"]["source"]["line"])
                self.assertEqual(line, result["replay"]["source"]["line"])

    def check_width(self, source, failure):
        self.source.write_text(source)
        query = {"kind": "bounds", "min": [0, 0, 0], "max": [1, 1, 1], "tolerance": 0.001}
        for p in (12, 13):
            self.native(p, width=2 if failure and p == 12 else 1)
        for engine in ("symbolic", "hybrid"):
            result = self.analyze(failure, "--geometry-engine", engine, "--geometry", json.dumps(query))
            if failure:
                self.assertEqual([2, 1, 1], result["replay"]["observation"]["max"])

    def exercise(self):
        legacy = self.standard == "2021.01"
        library = self.root / "lib.scad"
        library.write_text("$fn=13; function f(x)=x;")
        for prefix in ("use <lib.scad>\np=12; $fn=p;", "p=12; $fn=p;\nf=function(x,$fn=13) x;"):
            with self.subTest(prefix=prefix):
                self.check_assertion(prefix + "\nassert(f(p)==p);\nassert(f($fn)==p);", legacy, 4)
                self.check_width(prefix + "\ncube([f($fn)-p+1,1,1]);", legacy)

        # KeyV2 calls a function-valued special in its shape library. In
        # 2026 the library's initializer must not replace the caller's value.
        library.write_text("""
            $side = function(x) 100;
            function wall(x) = $side(x);
        """)
        prefix = """use <lib.scad>
p=12;
$offset=1;
$side=function(x, y=1) x+y+$offset;
"""
        if legacy:
            assertions = """
assert(is_undef($side(assert(false) 0)));
assert(is_undef(wall(p)));
"""
        else:
            assertions = """
assert(wall(p)==p+2);
assert(let($offset=2) $side(y=4,x=p)==p+6);
assert(let($side=function(x)x+5) wall(p)==p+5);
assert(let($side=p==12 ? (function(x)x) : (function(x)x+1)) wall(p)==2*p-12);
"""
        self.check_assertion(prefix + assertions, False, None)
        self.check_width(prefix + "w=wall(p); cube([is_undef(w) ? 1 : 16-w,1,1]);", not legacy)

        if not legacy:
            # Lookup can continue past a non-callable value, and the priority
            # of a declaration depends on its frame. Do not guess either way.
            for case in ("assert(let($side=0) wall(p)==p+2);",
                         "function $side(x)=5; assert($side(p)==5);",
                         "function $side(x)=5; assert(wall(p)==5);",
                         "module caller(){function $side(x)=5; assert(wall(p)==5);} caller();",
                         "function local()=$side(p); module caller(){function $side(x)=5; "
                         "assert(local()==5);} caller();"):
                self.source.write_text(prefix + case)
                self.assertEqual([], self.native(12)[0])
                run = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.source,
                                      "--standard", self.standard, "--openscad", self.exe],
                                     capture_output=True, text=True, timeout=90)
                self.assertEqual(3, run.returncode)
                self.assertEqual("unsupported", json.loads(run.stdout)["status"])

        # A library initializer sees its own special in both dialects. Only
        # 2021 keeps it active for the arguments, body and deferred children.
        library.write_text("""
            $fn=echo(1) 13; k=$fn;
            function f(x)=[x,k,$fn];
            module m(x){echo([x,k,$fn]); children();}
        """)
        self.source.write_text("""
            use <lib.scad>
            p=12; $fn=p; k=17;
            function inner()=[$fn,k];
            function named(x,$fn=13)=x;
            g=let(k=12) function(x,$fn=echo(3) k+1,$fs=$fn*2) [x,k,$fn,$fs];
            echo(f(echo(2) inner()));
            m(inner()) echo(inner());
            echo(g(echo(4) inner()));
            echo([named($fn),named(p),$fn]);
            assert($fn==p);
        """)
        events = self.analyze(False, "--observe-echo", "--share-bindings")["analysis"]["echoEvents"]
        for p in (12, 13):
            value = 13 if legacy else p
            actual = [value, 17]
            expected = [1, 2, [actual, 13, value], 1, [actual, 13, value], actual,
                        *([3, 4] if legacy else [4, 3]), [actual, 12, 13, value*2], [value, p, p]]
            self.assertEqual(([], expected), self.native(p))
            self.assertEqual(expected, [e["arguments"][0]["value"] for e in events if e["inputs"] == {"p": p}])

        library.write_text("""
            $fn=13;
            module m(x){echo([x,$fn]); children();}
            module ignore(x){echo([x,$fn,$children]);}
            module twice(){let($fn=22) children(0); let($fn=23) children(1);}
            module pick(){children([1,0,1]);}
        """)
        prefix = "use <lib.scad>\np=12; $fn=p;\n"
        self.check_assertion(prefix + "m($fn){v=$fn; assert(v==p);}", legacy, 3)
        self.check_width(prefix + "m($fn){v=$fn; cube([v-p+1,1,1]);}", legacy)
        # 2021 applies assignments once, including in ignored blocks. In 2026
        # each children() opens a scope, shared by the selected indices.
        self.source.write_text(prefix + """
            v=10;
            module local(x){echo([x,$fn]); children();}
            local(v){v=$fn; echo([v,$fn]);}
            m(v){v=$fn; echo([v,$fn]);}
            m($fn){$fn=14; echo($fn);}
            ignore(v){v=echo(17) $fn; echo(18);}
            twice(){v=echo(20) $fn; echo([v,$fn]); echo([v,$fn]);}
            pick(){v=echo(22) $fn; echo([1,v]); echo([2,v]);}
            assert(v==10 && $fn==p);
        """ + ("" if legacy else """
            module select(i){children(i);}
            select(99){v=echo(30) 1; echo(v);}
            select(object(x=1)){v=echo(31) 1; echo(v);}
            select([]){v=echo(32) 1; echo(v);}
            select([object(x=1)]){v=echo(33) 1; echo(v);}
        """))
        events = self.analyze(False, "--observe-echo")["analysis"]["echoEvents"]
        for p in (12, 13):
            errors, expected = self.native(p)
            self.assertEqual([], errors)
            self.assertEqual(expected, [e["arguments"][0]["value"] for e in events if e["inputs"] == {"p": p}])

        depth = 2 if legacy else 1
        self.check_assertion('p=12; module outer(){inner([parent_module(0),$parent_modules]);}\n'
                             f'module inner(x){{assert(x==["inner",{depth}]);}} outer();', False, 2)
        for selector in ("0/0", "[0/0]"):
            self.source.write_text(f"p=12; module m(){{children({selector});}}\n"
                                   "m() assert(p==13);\nassert(true);")
            if self.native(12)[0]:
                self.check_assertion(self.source.read_text(), True, 2)
            else:
                result = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.source,
                                         "--standard", self.standard, "--openscad", self.exe],
                                        capture_output=True, text=True, timeout=90)
                self.assertEqual("unsupported", json.loads(result.stdout)["status"])
        modifiers = ("#*", "%*", "!*", "*#", "*%", "*!", "#%!*")
        rows = ["p=12;", "module pick(){assert($children==1); children(0);}"]
        for modifier in modifiers:
            rows.append(f"pick(){{ {modifier}cube(); assert(p>0) cube(); }}")
        self.source.write_text("\n".join(rows))
        for p in (12, 13):
            self.assertEqual(([], []), self.native(p))
        coverage = self.analyze(False, "--assertion-coverage")["analysis"]["assertionCoverage"]
        self.assertTrue(coverage["complete"])
        self.assertEqual([(line, 2) for line in range(2, len(rows)+1)],
                         sorted((s["source"]["line"], s["reachedModels"]) for s in coverage["sites"]))
        select = "p=12; module pick(){children(0);}\n"
        self.check_assertion(select + "pick(){#*cube(); assert(p==13) cube();}\nassert(p>0);", True, 2)
        self.check_width(select + "cube(); pick(){!*cube(); cube([14-p,1,1]);}", True)
        self.check_width("p=12; module m(){cube([$children==2 ? 1 : 14-p,1,1]);} m(){%*cube(); cube();}", True)

    def test_legacy(self):
        self.exercise()

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_RC1"), "requires OpenSCAD RC1")
    def test_rc1(self):
        self.standard = "2026.11-RC1"
        self.exe = os.environ["USVM_TEST_OPENSCAD_RC1"]
        self.exercise()

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_DEV"), "requires OpenSCAD development build")
    def test_dev(self):
        self.standard = "2026-dev"
        self.exe = os.environ["USVM_TEST_OPENSCAD_DEV"]
        self.exercise()
