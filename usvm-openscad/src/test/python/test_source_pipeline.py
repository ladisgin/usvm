"""End-to-end tests of the installed usvm-openscad application."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch


class InstalledPipelineTest(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory(prefix="CAD project ")
        self.addCleanup(workspace.cleanup)
        self.root = Path(workspace.name).resolve()
        self.cwd = self.root / "working directory"
        self.cwd.mkdir()
        self.cli = os.environ["USVM_OPENSCAD_TEST_CLI"]

    def write(self, relative, contents):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(contents, encoding="utf-8")
        return path

    def run_cli(self, exit_code, status, *args):
        proc = subprocess.run(
            [self.cli, *args], cwd=self.cwd, capture_output=True, text=True, timeout=90,
            env={**os.environ, "OPENSCADPATH": "", "PYTHONPATH": str(self.cwd)},
        )
        self.assertEqual(exit_code, proc.returncode, (proc.stdout, proc.stderr))
        report = json.loads(proc.stdout)
        self.assertEqual(status, report["status"], report)
        return report

    def test_positional_for_iterators(self):
        source = self.write("iterators.scad", """
iterator = 42;
function heights(n, h) = [for ([0:n]) h];
assert(heights(2, iterator) == [42, 42, 42]);
assert([for ([]) iterator] == [] && [for (7) iterator] == [42]);
assert([for (i=[2,1], [1:i], j=[1,2]) [i,j]] ==
       [[2,1], [2,2], [2,1], [2,2], [1,1], [1,2]]);
module repeat(n) { for ([0:n]) assert(iterator == 42); }
repeat(2);
for ([]) assert(false);
for (7) assert(iterator == 42);
for (i=[2,1], [1:i]) assert(i == 1 || i == 2);
""")
        report = self.run_cli(0, "no_violation", "analyze", source)
        # Three list checks and 3 + 0 + 1 + 3 module iterations.
        self.assertEqual(10, report["analysis"]["metrics"]["assertionChecks"])

    def test_native_multiline_string_keeps_literal_cr(self):
        source = self.root / "multiline.scad"
        for separator in (b"\r\n", b"\\\r\n"):
            with self.subTest(separator=separator):
                source.write_bytes(b'function check() = "a' + separator + b'b" == "ab";\r\nassert(check());')
                self.run_cli(1, "confirmed", "analyze", source, "--contract", "check")
                source.write_bytes(b'function check() = "a' + separator + b'b" == "a\\rb";\r\nassert(check());')
                self.run_cli(0, "no_violation", "analyze", source, "--contract", "check")

    def test_digit_prefixed_names_and_scientific_literals(self):
        source = self.write("names.scad", """
function 0x10(3in) = 3in + 1e2;
function 2e3x(8arg) = 0x10(8arg) == 1.01e+2;
""")
        info = self.run_cli(0, "inspected", "inspect", source)
        self.assertEqual({"0x10", "2e3x"}, {f["name"] for f in info["functions"]})
        self.run_cli(0, "no_violation", "analyze", source, "--contract", "2e3x", "--inputs", '{"8arg":[1]}')
        failed = self.run_cli(1, "confirmed", "analyze", source, "--contract", "2e3x", "--inputs", '{"8arg":[2]}')
        self.assertEqual({"8arg": 2}, failed["analysis"]["inputs"])
        from source_replay import _identifier
        for invalid in ("123", "1e2", "1e+2", "x);cube(1);//", "a$b"):
            with self.assertRaises(ValueError):
                _identifier(invalid)

    def test_file_closures_retain_each_library_activation(self):
        self.write("lib.scad", """
op=function() k; early=op(); k=$v;
function give()=op;
function library_early()=early;
""")
        source = self.write("main.scad", """
use <lib.scad>
f=function() k; early=f(); k=3; alias=f; ops=[alias,function(x=2) k+x];
fact=function(n) n ? n*fact(n-1) : 1;
function combine(x)=x+50;
flag=false; combine=flag ? function(x) x+2 : 0;
function wrapper(v)=let($v=v) give();
a=wrapper(5); b=wrapper(9);
assert(is_undef(early) && is_undef(library_early()));
assert([f(),ops[0](),ops[1](),fact(3),combine(5),a(),b()]==[3,3,5,6,flag ? 7 : 55,5,9]);
""")
        args = ("analyze", source, "--inputs", '{"flag":[false,true]}')
        self.run_cli(0, "no_violation", *args)
        with source.open("a") as stream:
            stream.write("assert(combine(5) != 7);")
        report = self.run_cli(1, "confirmed", *args)
        self.assertEqual({"flag": True}, report["analysis"]["inputs"])

    def test_nested_closure_dispatch_compiles_each_argument_once(self):
        from peg_machine import SourceCompiler, compile_source
        original_expr = SourceCompiler.expr
        for name, prefix in (("abs", "abs=function(x)x; function check()="),
                             ("f", "function check()=let(f=function(x)x) ")):
            previous = None
            for depth in (7, 14):
                expr = (name + "(") * depth + "0" + ")" * depth
                src = self.write("dispatch.scad", prefix + expr + "==0;")
                with patch.object(SourceCompiler, "expr", autospec=True, side_effect=original_expr) as visits:
                    program = compile_source(src, {}, contract="check")
                sizes = (visits.call_count, len(json.dumps(program)))
                if previous is not None:
                    self.assertLessEqual(sizes[0], 3 * previous[0], name)
                    self.assertLessEqual(sizes[1], 3 * previous[1], name)
                previous = sizes
            self.run_cli(0, "no_violation", "analyze", src, "--contract", "check")

    def test_closure_dispatch_preserves_argument_evaluation(self):
        src = self.write("dispatch.scad", """
flag=false;
abs=flag ? function(x) x+1 : 0;
function named(x,y=2)=x-y;
named=flag ? function(x,y=5) x+y : 0;
$skip=function(x)x;
assert(is_undef($skip(assert(false) 0)));
assert(abs(-1)==(flag ? 0 : 1));
assert(named(x=abs(-1),y=4)==(flag ? 4 : -3));
assert(named(3)==(flag ? 8 : 1));
""")
        args = ("analyze", src, "--inputs", '{"flag":[false,true]}')
        self.run_cli(0, "no_violation", *args)
        with src.open("a") as stream:
            stream.write("assert(named(3)!=8);")
        self.assertEqual({"flag": True}, self.run_cli(1, "confirmed", *args)["analysis"]["inputs"])
        src.write_text("f=0; assert(f(assert(false) 2));")
        self.run_cli(3, "unsupported", "analyze", src)

    def test_range_and_vector_members_use_the_receiver_type(self):
        source = self.write("fields.scad", """
function check(n) = let(r=[n:-2:1], v=[n,2,3])
    [r.begin,r.step,r.end,v.x,v.y,v.z] == [n,-2,1,n,2,3]
    && is_undef(r.x) && is_undef(v.begin) && is_undef("str".x)
    && is_undef(v.other) && is_undef([1].z);
""")
        args = ("analyze", source, "--contract", "check", "--inputs", '{"n":[3,5]}')
        self.run_cli(0, "no_violation", *args)
        source.write_text("function check(n)=let(r=[n:-2:1]) r.begin!=5;")
        self.assertEqual({"n": 5}, self.run_cli(1, "confirmed", *args)["analysis"]["inputs"])

    def test_unicode_character_functions(self):
        src = self.write("unicode.scad", """
function check(n) = chr() == "" && is_undef(ord()) && is_undef(ord("", assert(false) 0))
    && is_undef(ord([])) && is_undef(ord("")) && ord(s="🦊A") == 129418
    && chr(x=65.75, y=[n, [66:67]], z=[0, -1, 55296, 1114112]) == str("A", chr(n), "BC")
    && ord(chr(n)) == n;
""")
        args = ("analyze", src, "--contract", "check")
        self.run_cli(0, "no_violation", *args, "--inputs", '{"n":[65,129418,1114111]}')
        bad = self.run_cli(1, "confirmed", *args, "--inputs", '{"n":[65,55296]}')
        self.assertEqual({"n": 55296}, bad["analysis"]["inputs"])

    def test_character_range_uses_native_rounding(self):
        model = self.write("fraction.scad", "echo(len(chr([0.1:0.3:1.1])));")
        output = self.root / "range.echo"
        subprocess.run(["openscad", "-o", output, model], check=True, timeout=15)
        length = {"ECHO: 0": 0, "ECHO: 1": 1}[output.read_text().strip()]
        model.write_text(f"r=[0.1:0.3:1.1]; assert(len(chr(r))=={length} && chr(r)==chr([for (x=r) x]));")
        self.run_cli(0, "no_violation", "analyze", model)

    def test_seeded_rands_matches_native_for_each_finite_input(self):
        source = self.write("random.scad", """
function check(s) = let(x=rands(0,1,2,seed_value=s))
    x[1] == (s == 17 ? 0.8442338422244849 : 0.5626933742110578);
""")
        args = ("analyze", source, "--contract", "check", "--inputs", '{"s":[17,-1]}')
        self.run_cli(0, "no_violation", *args)
        source.write_text("function check(s) = rands(0,1,1,seed_value=s)[0] >= 0.5;")
        self.run_cli(1, "confirmed", *args)
        source.write_text("function check(s) = rands(-1,4,1,17)[0] != s;")
        self.run_cli(1, "confirmed", "analyze", source, "--contract", "check", "--inputs",
                     '{"s":[-0.09111114068112225,-0.09111114068112222]}')
        source.write_text("function check(s) = rands(0,1,1)[0] >= 0;")
        self.run_cli(3, "unsupported", *args)

    def test_continuous_trig_can_find_an_interior_witness(self):
        source = self.write("check.scad", "function check(x) = sin(180*x) <= 0.99;")
        args = ("analyze", source, "--contract", "check")
        self.run_cli(0, "no_violation", *args, "--inputs", '{"x":[0,1,2,3]}')
        report = self.run_cli(1, "confirmed", *args, "--trig-mode", "interval", "--inputs", '{"x":{"real":[0,3]}}')
        x = report["analysis"]["inputs"]["x"]
        self.assertTrue(0 < x < 3 and not float(x).is_integer())
        self.assertEqual("postcondition", report["replay"]["reason"])

    def test_square_root_of_a_continuous_input(self):
        source = self.write("sqrt.scad", "function check(x) = sqrt(x)>=0 && sqrt(x)<=2;")
        args = ("analyze", source, "--contract", "check", "--interval-max-boxes", "1")
        for mode in ("interval", "taylor"):
            result = self.run_cli(0, "no_violation", *args, "--trig-mode", mode, "--inputs", '{"x":{"real":[0,4]}}')
            self.assertEqual(0, result["analysis"]["metrics"]["pointsChecked"])
        result = self.run_cli(1, "confirmed", *args, "--trig-mode", "interval", "--inputs", '{"x":{"real":[-1,4]}}')
        self.assertLess(result["analysis"]["inputs"]["x"], 0)

    def test_interval_proof_and_box_budget(self):
        source = self.write("check.scad", "function check(a) = sin(a)+cos(a) < 1.5;")
        args = ("analyze", source, "--contract", "check", "--trig-mode", "interval",
                "--inputs", '{"a":{"real":[0,90]}}')
        result = self.run_cli(0, "no_violation", *args)
        self.assertGreater(result["analysis"]["metrics"]["boxesChecked"], 1)
        self.run_cli(3, "budget_exhausted", *args, "--interval-max-boxes", "1")

    def test_taylor_order_changes_the_bound_and_preserves_replay(self):
        source = self.write("check.scad", "function check(a) = sin(a)<0.51;")
        args = ("analyze", source, "--contract", "check", "--inputs", '{"a":{"real":[30.1,30.4]}}',
                "--trig-mode", "taylor", "--interval-max-boxes", "1")
        coarse = self.run_cli(3, "budget_exhausted", *args, "--taylor-terms", "1")
        self.assertEqual(("taylor", 1), (coarse["trigMode"], coarse["taylorTerms"]))
        fine = self.run_cli(0, "no_violation", *args)
        self.assertEqual(5, fine["taylorTerms"])
        self.assertEqual(0, fine["analysis"]["metrics"]["pointsChecked"])
        source.write_text("function check(a) = sin(a)<0.99;")
        witness = self.run_cli(1, "confirmed", "analyze", source, "--contract", "check",
                               "--inputs", '{"a":{"real":[0,180]}}', "--trig-mode", "taylor")
        self.assertEqual(90, witness["analysis"]["inputs"]["a"])
        self.run_cli(2, "error", *args, "--taylor-terms", "13")

    @unittest.skipUnless(os.name == "posix", "uses a local executable fixture")
    def test_taylor_order_is_recorded_on_machine_timeout(self):
        source = self.write("check.scad", "function check(a) = sin(a)<=1;")
        solver = self.write("slow solver", "#!/bin/sh\nexec sleep 10\n")
        solver.chmod(0o755)
        with patch.dict(os.environ, {"USVM_CVC5": str(solver)}):
            for option, count in (([], 5), (["--taylor-terms", "9"], 9)):
                report = self.run_cli(3, "budget_exhausted", "analyze", source, "--contract", "check",
                                      "--inputs", '{"a":{"real":[-180,180]}}', "--trig-mode", "taylor",
                                      "--trig-check", "cvc5", "--timeout", "1", *option)
                self.assertEqual("Symbolic machine timeout", report["reason"])
                self.assertEqual(count, report["taylorTerms"])

    @unittest.skipUnless(os.name == "posix", "uses a local executable fixture")
    def test_delta_sat_cannot_certify_a_continuous_contract(self):
        source = self.write("check.scad", "function check(a) = sin(a)<=1;")
        solver = self.write("solver fixture", "#!/bin/sh\necho 'delta-sat with delta = 0.001'\n")
        solver.chmod(0o755)
        with patch.dict(os.environ, {"USVM_DREAL": str(solver)}):
            report = self.run_cli(3, "unsupported", "analyze", source, "--contract", "check",
                                  "--trig-mode", "interval", "--trig-check", "dreal",
                                  "--inputs", '{"a":{"real":[-180,180]}}')
        self.assertEqual({"DELTA_SAT": 1}, report["analysis"]["theoryAnswers"])

    def test_interval_domain_requires_opt_in_and_finite_ordered_ends(self):
        source = self.write("check.scad", "a=0; assert(sin(a)<=1);")
        args = ("analyze", source)
        self.run_cli(2, "error", *args, "--inputs", '{"a":{"real":[0,90]}}')
        for value in ('[5,0]', '[true,5]', '[0,1e999]', '[1]', '[9007199254740993,9007199254740993]',
                      '[9007199254740993.0,9007199254740993e0]', '[1e-400,1e-400]', '[0.10000000000000000001,0.1]',
                      '[0.1,0.10000000000000000001]'):
            self.run_cli(2, "error", *args, "--trig-mode", "interval", "--inputs", '{"a":{"real":' + value + '}}')
        # Different decimal spellings may round to the same exactly representable whole double.
        bounded = self.write("positive.scad", "a=0; assert(a>0);")
        for value in ("1000000000000000128", "1000000000000000128.0", "1000000000000000128.5"):
            report = self.run_cli(0, "no_violation", "analyze", bounded, "--trig-mode", "interval",
                                  "--inputs", '{"a":{"real":[' + value + ',' + value + ']}}')
            self.assertEqual([1000000000000000128]*2, report["continuousInputs"]["a"])
        self.run_cli(2, "error", *args, "--trig-check", "cvc5")
        self.run_cli(2, "error", *args, "--interval-max-boxes", "2")

    def test_project_inspection_and_imports(self):
        source = self.write("project/main.scad", "include <settings.scad>\nuse <sizing.scad>\n")
        settings = self.write("project/settings.scad", "wall=3;\n")
        sizing = self.write("CAD library/sizing.scad", "function diameter(radius=2)=2*radius;\n")
        self.write("working directory/openscad_parser.py", "raise RuntimeError('unbundled parser')\n")

        listing = self.run_cli(0, "inspected", "inspect", source.parent)
        self.assertEqual(["main.scad", "settings.scad"], listing["files"])
        report = self.run_cli(0, "inspected", "inspect", source.parent, "--entry", source.name, "-I", sizing.parent)
        self.assertEqual({str(p) for p in (source, settings, sizing)}, set(report["files"]))
        wall, = report["parameters"]
        self.assertEqual(("wall", "3"), (wall["name"], wall["default"]))
        diameter, = report["functions"]
        self.assertEqual(("diameter", str(sizing)), (diameter["name"], diameter["source"]["origin"]))
        self.assertEqual([{"name": "radius", "default": "2"}], diameter["parameters"])

    def test_library_entry_modes_and_native_witness(self):
        source = self.write("model/entry.scad", "use <dimensions.scad>\n")
        library = self.write(
            "external/dimensions.scad",
            "function checked(x) = assert(x>0) x;\n"
            "module fitting(x) { assert(x>0); }\n"
            "function positive(x) = x>0;\n",
        )
        for mode, name, line in (("function", "checked", 1), ("module", "fitting", 2), ("contract", "positive", 3)):
            with self.subTest(mode=mode):
                report = self.run_cli(1, "confirmed", "analyze", source, "-I", library.parent,
                                      "--" + mode, name, "--inputs", '{"x":[1,0]}')
                self.assertEqual((mode, name), (report["mode"], report["entry"]))
                self.assertEqual({"x": 0}, report["analysis"]["inputs"])
                self.assertEqual(line, report["analysis"]["source"]["line"])
                self.assertEqual(str(library), report["analysis"]["source"]["origin"])
                self.assertEqual("confirmed", report["replay"]["status"])

    def test_customizer_and_relative_json_file(self):
        source = self.write("model.scad", "r=2; // [0:2:4]\nassert(r>0);\n")
        auto = self.run_cli(1, "confirmed", "analyze", source)
        self.assertEqual("customizer", auto["domainSource"])
        self.assertEqual({"r": {"min": 0, "step": 2, "max": 4}}, auto["inputDomains"])
        self.assertEqual({"r": 0}, auto["analysis"]["inputs"])

        domains = {"r": {"min": 1, "max": 5, "step": 2}}
        self.write("working directory/choices.json", json.dumps(domains))
        explicit = self.run_cli(0, "no_violation", "analyze", source, "--inputs", "@choices.json")
        self.assertEqual(domains, explicit["inputDomains"])
        self.assertEqual("explicit", explicit["domainSource"])
        defaults = self.run_cli(0, "no_violation", "analyze", source, "--inputs", "{}")
        self.assertEqual({}, defaults["inputDomains"])

    def test_limits_and_unchecked_inputs(self):
        source = self.write("model.scad", "r=2;\nassert(r>0);\n")
        self.run_cli(3, "budget_exhausted", "analyze", source, "--max-steps", "1")
        oversized = self.run_cli(2, "error", "analyze", source, "--max-nodes", "2",
                                 "--inputs", '{"r":{"min":1,"max":3}}')
        self.assertIn("--max-nodes", oversized["reason"])
        self.run_cli(2, "error", "analyze", source, "--inputs", '{"r":[1],"r":[2]}')
        unchecked = self.write("lib.scad", "function square(x=2) = x*x;\n")
        self.run_cli(3, "no_assertions_reached", "analyze", unchecked, "--function", "square")
        self.run_cli(3, "unsupported", "analyze", unchecked, "--contract", "square")
        self.run_cli(2, "error", "analyze", unchecked, "--function", "square", "--inputs", '{"other":[2]}')

    def test_unresolved_file_and_ambiguous_project(self):
        source = self.write("project/main.scad", "use <missing.scad>\n")
        self.write("project/extra.scad", "extra=1;\n")
        ambiguous = self.run_cli(2, "error", "analyze", source.parent)
        self.assertIn("--entry", ambiguous["reason"])
        missing = self.run_cli(2, "error", "inspect", source)
        self.assertIn("missing.scad", missing["reason"])


if __name__ == "__main__":
    unittest.main()
