"""Compare source execution with the selected OpenSCAD on small complete programs."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class DialectFeatures(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.source = self.root / "main.scad"
        self.exe = "openscad"
        self.options = []

    def check(self, text, expected="no_violation", *options):
        self.source.write_text(text, encoding="utf-8")
        if not options:
            native = subprocess.run([self.exe, "-o", self.root / "out.csg", self.source],
                                    capture_output=True, text=True, timeout=30)
            self.assertEqual("ERROR: Assertion" in native.stderr, expected == "confirmed", native.stderr)
            self.assertNotIn("Parser error", native.stderr)
        proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.source,
                               *self.options, *options], capture_output=True, text=True, timeout=90)
        self.assertEqual(proc.returncode, {"no_violation": 0, "confirmed": 1, "unsupported": 3, "budget_exhausted": 3}[expected],
                         (proc.stdout, proc.stderr))
        self.assertEqual(json.loads(proc.stdout)["status"], expected, proc.stdout)

    def test_tail_recursion(self):
        self.check("""
            function f(n,a=0)=n==0 ? [a,$v] : let($v=n) assert(n>0) f(n-1,a+n);
            assert(f(500)==[125250,1]);
        """, "no_violation", "--max-call-depth", "2")
        self.check("function f(n)=n==0?0:1+f(n-1); assert(f(10)==10);",
                   "budget_exhausted", "--max-call-depth", "2")

    def duplicates(self):
        for loop in ("i=0,i=assert(false)1;i<1;i=i+1", "i=0;i<1;i=i+1,i=assert(false)1"):
            self.check("a=[for(" + loop + ")i];\nassert(a==[0]);", "confirmed")

    def test_legacy_lazy_operands(self):
        self.check("""
            assert(is_undef(rands(false,assert(false)1,1)));
            assert(!is_list(rands(0,1,false,assert(false)2)));
            assert(is_undef(len(rands("bad",0,assert(false)2))));
            assert(!is_undef(log(0/0,2)));
        """)
        self.check("a=log(0/0,assert(false)1);\nassert(true);", "confirmed")
        self.check("""
            first=rands(0,1,1,42);
            start=rands(0,1,0,42);
            function key()=rands(0,1,1)==first ? undef : 1;
            assert(is_undef(lookup(key(),assert(false) [[1,2]])));
            assert(rands(0,1,1)[0]==rands(0,1,3,42)[2]);
        """)
        self.check("child(assert(false)0);\ncube();", "confirmed",
                   "--geometry", '{"kind":"nonempty","dimension":3}')

    def random_sequence(self):
        self.check("a=rands(0,1,1,42); b=rands(0,1,1); assert(b[0]==rands(0,1,2,42)[1]);")
        self.check("a=rands(0,1,1,42); b=rands(0,1,1); assert(b[0]!=rands(0,1,2,42)[1]);", "confirmed")
        self.check("""
            n=len(rands(0,1,2,42));
            a=rands(2,2,7);
            b=rands(0,1,1);
            c=rands(0,1,0,42);
            d=rands(0,1,1);
            expected=rands(0,1,3,42);
            assert(n==2 && b[0]==expected[2] && d[0]==expected[0]);
        """)
        self.check("""
            p=1;
            a=p==1 ? rands(0,1,1,10) : rands(0,1,2,20);
            b=rands(0,1,1);
            expect=rands(0,1,3,p*10);
            assert(b[0]==expect[p]);
        """, "no_violation", "--inputs", '{"p":[1,2]}')

    def test_legacy_sequence(self):
        self.random_sequence()

    def test_legacy_random_binding_order(self):
        for source in (
            "function f(x,y)=x; b=f(rands(0,1,1),rands(0,1,1));",
            "f=function(x,y)x; b=f(rands(0,1,1),rands(0,1,1));",
            "function f(x,y=rands(0,1,1))=x; b=f(rands(0,1,1));",
            "f=function(x,y=rands(0,1,1))x; b=f(rands(0,1,1));",
        ):
            with self.subTest(source=source):
                self.check("a=rands(0,1,0,42); " + source + " assert(b==rands(0,1,1,42));", "confirmed")
                self.check("a=rands(0,1,0,42); " + source + " assert(b[0]==rands(0,1,2,42)[1]);")

    def test_legacy_random_replaced_arguments(self):
        for definition in ("function f(x,y)=y;", "f=function(x,y)y;"):
            with self.subTest(definition=definition):
                self.check(definition + """
                    start=rands(0,1,0,42);
                    b=f(y=rands(0,1,1,11),x=rands(0,1,1),y=rands(0,1,1));
                    assert(b==rands(0,1,1,42));
                """, "confirmed")

    def test_legacy_random_symbolic_caller(self):
        self.source.write_text("""
            function f(a,b,c,d)=[a,b,c,d];
            echo(f(echo(0) 1,echo(1) 2,echo(2) 3,echo(3) 4));
        """)
        out = self.root / "index.echo"
        subprocess.run([self.exe, "-o", out, self.source], check=True, timeout=30)
        first = int(next(line[6:] for line in out.read_text().splitlines() if line.startswith("ECHO: ")))
        self.check(f"""
            function f(a,b,c,d)=[a,b,c,d];
            run = rands(0,1,0,42);
            result = f(rands(0,1,1)[0],rands(0,1,1)[0],rands(0,1,1)[0],rands(0,1,1)[0]);
            seq = rands(0,1,4,42);
            assert(result[{first}] != seq[0] || x != 2);
        """, "confirmed", "--inputs", '{"x":[1,2]}')

    def test_legacy_skipped_draws(self):
        self.check("""
            a=rands(0,1,0,42);
            p=min(false,rands(0,1,1,1)[0]);
            q=max(1,"x",rands(0,1,1,2)[0]);
            f=function(x)x;
            c=f(1,rands(0,1,1,3));
            b=rands(0,1,1);
            assert(b==rands(0,1,1,42));
        """)

    def test_legacy_transform_arguments_do_not_reseed_on_discard(self):
        for statement in (
            "translate([0,0,0],rands(0,1,0,42)) cube();",
            "translate(v=rands(0,1,2,42),v=[1,2]) cube();",
        ):
            with self.subTest(statement=statement):
                self.check("a=rands(0,1,0,1); " + statement +
                           " assert(rands(0,1,1)==rands(0,1,1,42));", "confirmed")
        self.check("""
            rotate(rands(0,1,1,1)[0],[0,0,rands(0,1,1,42)[0]])
                let(b=rands(0,1,1)) assert(b[0]==rands(0,1,2,42)[1]);
        """, "unsupported", "--inputs", "{}")

    def test_legacy_extrema(self):
        self.check("assert(max([false,-15,-12])==false && min([3,false,1])==1);")

    def test_legacy(self):
        self.duplicates()
        self.check("x=1; linear_extrude(height=2,$fn=8){ $fn=3; f=function() x+$fn; x=2; assert(f()==5); square(1); }",
                   "confirmed")
        self.check("x=1; linear_extrude(height=2){ $fn=3; f=function() x+$fn; x=2; assert(f()==5); square(1); }")
        self.check("translate([0,0,0],$fn=4){ $fn=5; f=function()1; assert($fn==4); }")
        self.check("x=1; // [0:2:4]\nassert(x!=1);", "confirmed", "--customizer")
        self.check('assert(is_undef(log("a",assert(false)1)));')
        self.check("""
            module m(){child();child([1,0]);children(anything=0,assert(false)1);}
            assign($a=7) assert($a==7);
            m(){assert(true); assert(false);}
            assert(is_undef(sin()) && is_undef(sin(assert(false) 1,2)));
            assert([for(i=0,$v=1;i<3;i=i+1,$v=$v+1)$v]==[1,1,1]);
            assert([for(i=0,i=2;i<4;i=i+1,i=i+1)i]==[0,1,2,3]);
            x=1;
            assign(x=2,y=x) assert(x==2 && y==1);
            module nested(){f=function(x)x;function g(y)=f(y);assert(g(42)==42);}
            nested();
            cube(size=assert(false) 1,size=2) assert(false);
            translate([0,0,0],$a=3) assert($a==3);
            function f(a=0,b=0)=[a,b];
            assert(f(a=3,4)==[4,0]);
        """)

    def test_legacy_geometry(self):
        self.source.write_text("translate([2,0]) square(2);")
        subprocess.run(["openscad", "-o", self.root / "part.dxf", self.source],
                       check=True, capture_output=True, timeout=30)
        self.source.write_text("cube();")
        for suffix in ("stl", "off"):
            subprocess.run(["openscad", "-o", self.root / ("part." + suffix), self.source],
                           check=True, capture_output=True, timeout=30)
        for text in ('import_stl("part.stl");', 'import_off("part.off");',
                     'linear_extrude(2) import_dxf("part.dxf");',
                     'dxf_linear_extrude(file="part.dxf",height=2) assert(false);',
                     'dxf_rotate_extrude(file="part.dxf",$fn=12);'):
            with self.subTest(model=text):
                self.check(text, "confirmed", "--geometry", '{"kind":"empty","dimension":3}')

    def test_surface(self):
        (self.root / "grid.dat").write_text("0 1\n1 0\n")
        self.check('surface("grid.dat");', "confirmed", "--geometry", '{"kind":"empty","dimension":3}')

    def test_named_calls(self):
        calls = {
            "chr": "65", "acos": "0.5", "asin": "0.5", "is_undef": "undef", "is_bool": "true",
            "is_string": '"я"', "is_list": "[2]", "is_function": "function(y)y", "log": "10", "ln": "2",
            "sin": "90", "cos": "60", "tan": "45", "abs": "-2", "floor": "1.9", "ceil": "1.1",
            "sign": "-1", "round": "1.5", "parent_module": "0", "search": "1,[1,2]", "atan2": "1,2",
            "rands": "0,2,1,42", "min": "1,2", "max": "1,2", "norm": "[3,4]", "cross": "[1,0],[0,1]",
            "pow": "2,3", "len": "[1,2]", "concat": "[1],[2]", "lookup": "1,[[0,0],[3,3]]",
            "ord": '"a"', "sqrt": "4", "str": "12", "is_num": "1", "exp": "1", "atan": "1",
        }
        assertions = [f"assert({name}(arg={a})=={name}({a}));" for name, a in calls.items()]
        self.check("module m(){\n" + "\n".join(assertions) + "\n} m();")

    def modern(self, standard, key):
        self.exe = os.environ[key]
        self.options = ["--standard", standard, "--openscad", self.exe]
        self.random_sequence()
        self.check("v=lookup(undef,assert(false) [[0,1]]);\nassert(is_undef(v));", "confirmed")
        self.check("cube(size=assert(false) 1,size=2); assert(true);", "confirmed")
        self.check("cube(1,false,assert(false) 0); assert(true);", "confirmed")
        self.check("assert(is_undef(max([false,-15,-12])) && is_undef(min([3,false,1])));")
        self.check("assert(is_undef(max([[1]])) && min([3,-2,1])==-2);")
        self.check("assert(!is_undef(max([false,-15,-12])));", "confirmed")
        self.check("x=1; assert(is_undef(min([x,false])));", "no_violation",
                   "--inputs", '{"x":{"real":[1,2]}}', "--trig-mode", "interval")
        self.duplicates()
        self.check("""
            fs=[for(i=0;i<3;i=i+1) function()i];
            gs=[for(i=0,f=function()i;i<3;f=function()i,i=i+1) f];
            assert([for(f=fs) f()]==[0,1,2]);
            assert([for(g=gs) g()]==[0,1,2]);
            assert([for(i=0,f=function()i;i<3;i=i+1) f()]==[0,0,0]);
            assert([for(f=function()x,x=2,i=0;i<3;i=i+1,x=i) f()]==[2,2,2]);
            translate([0,0,0],$fn=4){ $fn=5; f=function()1; assert($fn==5); }
        """)
        (self.root / "a.json").write_text('{"x":[1,true,null],"n":{"a":2},"num":-0,"val":-0.0}')
        self.check(r'''
            function dup(x=1,x=assert(false)2)=x;
            assert(dup()==1);
            assert(str(object(x="a\"b"))=="{ x : \"a\\\"b\" }");
            d=import("a.json");
            assert(1/d.num>0 && 1/d.val<0);
        ''')
        preset = self.root / "preset.json"
        preset.write_text('{"fileFormatVersion":"1","parameterSets":{"A":{"v":"[4,-1]","s":"abcd"}}}')
        self.check('v=[0,1]; // [0:1:3]\ns="a"; // 2\nassert(v==[3,0] && s=="ab");',
                   "no_violation", "-p", preset, "-P", "A")
        self.check("""
            $fn=7;
            assert(is_undef(sin()) && is_undef(sin(1,2)));
            assert([for(i=0,$v=1;i<3;i=i+1,$v=$v+1)$v]==[1,2,3]);
            assert((0xF & 7)==7 && (2 << 3)==16 && (16 >> 3)==2 && ~0==-1 && (1|2)==3);
            o=object(a=42,f=function(this)this.a);
            g=o.f;
            assert(g()==42 && has_key(o,"a") && is_object(o));
            assert([for(k=o)k]==["a","f"] && [each o]==[o]);
            d=import("a.json");
            assert(d.x==[1,true,undef] && d.n.a==2);
            assert(fragments(2)==7 && fragments(d=5)==7 && log(2,8)==3);
            assert(let(x=1,) x==1);
            $x=1;
            function f(a=assert(false)1,b=0)=[a,b];
            assert(f(a=3,4)==[3,4]);
            function dyn($x=7,y)=y;
            assert(dyn(y=$x)==1);
            union($x=9) assert($x==9);
            translate([0,0,0],$fn=8){$fn=2;assert($fn==2);}
            module wrapper(){children($fn=33);}
            wrapper() assert($fn==33);
            module m($a){assert($a==3);children(index=0);}
            m(3) assert($a==3) cube();
        """)
        self.check("function f(x)=x;\ny=f(x=assert(false)1,x=2);\nassert(y==2);", "confirmed")
        self.check("p=1;\no=object(a=p);\nassert((o.a & 3)!=2);", "confirmed", "--inputs", '{"p":[1,2,3]}')
        self.check("linear_extrude(1)fill()square();", "confirmed", "--geometry", '{"kind":"empty","dimension":3}')

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_RC1"), "Set USVM_TEST_OPENSCAD_RC1")
    def test_rc1(self):
        self.modern("2026.11-RC1", "USVM_TEST_OPENSCAD_RC1")

    @unittest.skipUnless(os.getenv("USVM_TEST_OPENSCAD_DEV"), "Set USVM_TEST_OPENSCAD_DEV")
    def test_dev(self):
        self.modern("2026-dev", "USVM_TEST_OPENSCAD_DEV")
