"""Source-level semantics requiring both the PEG frontend and the machine."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from peg_machine import compile_source, discover


class SourceCompilerTest(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.root = Path(workspace.name).resolve()

    def write(self, name, text):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf8")
        return path

    def run_model(self, source, domains=None, **kwargs):
        program = compile_source(source, domains or {}, **kwargs)
        path = self.write("program.json", json.dumps(program))
        run = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "machine", path],
                             capture_output=True, text=True, check=True)
        return json.loads(run.stdout)

    def test_dynamic_configuration_in_iterations_and_geometry(self):
        src = self.write("model.scad", "function f()=$fn; for ($fn=[5]) assert(f()==0);")
        self.assertEqual("candidate", self.run_model(src)["status"])
        src = self.write("model.scad", "function f()=$fn; assert([for ($fn=[5,6]) f()]==[5,6]);")
        self.assertEqual("no_violation", self.run_model(src)["status"])
        src = self.write("model.scad", "translate([0,0,0], $fn=5) assert($fn==0);")
        self.assertEqual("unsupported", self.run_model(src)["status"])

    def test_builtin_arity_only_affects_reachable_paths(self):
        src = self.write("model.scad", "x=false; if(x) echo(len([1],3)); assert(true);")
        self.assertEqual("no_violation", self.run_model(src)["status"])
        self.assertEqual("unsupported", self.run_model(src, {"x": [True]})["status"])

    def test_independent_lexical_scopes_and_use(self):
        for n, name in ((1, "first"), (2, "second")):
            self.write(f"{name}/common.scad", f"x={n}; function helper()=x; function {name}()=helper(); assert(false);")
        entry = self.write("model.scad", "use <first/common.scad>\nuse <second/common.scad>\n"
                           "x=3; assert(first()==1 && second()==2 && x==3);")
        self.assertEqual("no_violation", self.run_model(entry)["status"])
        self.assertEqual("candidate", self.run_model(entry, {"x": [4]})["status"])

    def test_include_runs_at_include_site_and_use_globals_only_when_called(self):
        inc = self.write("pkg/part.scad", "assert(flag);")
        self.write("pkg/utils.scad", "bad=assert(false) 0; function f()=1;")
        entry = self.write("model.scad", "use <utils.scad>\nflag=true;\ninclude <part.scad>\n")
        roots = [inc.parent]
        self.assertEqual("no_violation", self.run_model(entry, libraries=roots)["status"])
        result = self.run_model(entry, {"flag": [False]}, libraries=roots)
        self.assertEqual(str(inc), result["source"]["origin"])
        self.assertEqual("candidate", self.run_model(entry, function="f", libraries=roots)["status"])

    def test_eager_globals_and_overrides(self):
        src = self.write("model.scad", "early=later; later=2; x=assert(false) 0; x=4;\n"
                         "assert(is_undef(early) && later==2 && x==4);")
        self.assertEqual("no_violation", self.run_model(src)["status"])
        self.assertEqual("candidate", self.run_model(src, {"x": [1]})["status"])

    def test_contract_and_entry_defaults(self):
        src = self.write("math.scad", "a=2; function ok(x=a, y=[1, 2])=x==y[1];\n"
                         "function numeric()=1; module gate(x=a){assert(x>0);}")
        functions = discover(src)["functions"]
        self.assertEqual(["a", "[1, 2]"], [p["default"] for p in functions[0]["parameters"]])
        self.assertEqual("no_violation", self.run_model(src, contract="ok")["status"])
        self.assertEqual("unsupported", self.run_model(src, contract="numeric")["status"])
        self.assertEqual("candidate", self.run_model(src, {"x": [-1]}, module="gate")["status"])

    def test_child_assertions_are_deferred_and_retain_caller_scope(self):
        src = self.write("geometry.scad", "module pick(x) { assert($children==2); children(x); }\n"
                         "module outer(p) { pick(1) {assert(false); translate([0,0,0]) assert(p>0);} }\n"
                         "x=2; outer(x);\ncube(1) assert(false);")
        self.assertEqual("no_violation", self.run_model(src)["status"])
        result = self.run_model(src, {"x": [0, 1]})
        self.assertEqual("candidate", result["status"])
        self.assertEqual(2, result["source"]["line"])

    def test_module_assignment_order_and_supplied_default_side_effects(self):
        src = self.write("model.scad", "b=10; module m() {a=b; b=2; x=assert(false) 1; x=3; "
                         "assert(a==10 && b==2 && x==3);} m();")
        self.assertEqual("no_violation", self.run_model(src)["status"])
        src = self.write("model.scad", "module m(x=assert(false) 1){children();} m(7){cube();}")
        self.assertEqual("candidate", self.run_model(src)["status"])

    def test_modifier_and_fractional_child_index(self):
        src = self.write("model.scad", "module m(){assert($children==2); children(1.99);}"
                         "m(){*cube();assert(false);assert(true);}")
        self.assertEqual("no_violation", self.run_model(src)["status"])
        src = self.write("model.scad", "module m(){children(-0.5);} m() assert(false);")
        self.assertEqual("candidate", self.run_model(src)["status"])

    def test_csg_dynamic_settings_and_anonymous_blocks(self):
        src = self.write("model.scad", "function ispreview()=$preview; a=0;"
                         "{a=2; assert(ispreview() && a==2);}"
                         "let($preview=false) assert(!ispreview()); assert(ispreview());")
        self.assertEqual("no_violation", self.run_model(src)["status"])

    def test_malformed_directive_is_a_source_diagnostic(self):
        src = self.write("model.scad", "use <forgot-to-close.scad")
        with self.assertRaisesRegex(ValueError, "Unterminated use"):
            compile_source(src, {})

    def test_stored_function_values_and_tables_are_inert_until_used(self):
        src = self.write("closures.scad",
                         "early=f; f=function(x=assert(false) 1) assert(false) x; alias=f;"
                         'table=[["test",alias]]; '
                         "function check(f=7)=is_undef(early) && f==7;"
                         "function read()=is_undef(table); function call()=f(1);")
        self.assertEqual("no_violation", self.run_model(src, contract="check")["status"])
        with src.open("a", encoding="utf8") as file:
            file.write("function local()=let(f=function() 7) is_undef(f);")
        for name in ("read", "call", "local"):
            with self.subTest(entry=name):
                self.assertEqual("unsupported", self.run_model(src, function=name)["status"])
        src = self.write("closures.scad", "f=function() 2; assert(f==3);")
        self.assertEqual("no_violation", self.run_model(src, {"f": [3]})["status"])
        src = self.write("closures.scad", "table=[assert(false) 1, function() 2]; assert(true);")
        self.assertEqual("candidate", self.run_model(src)["status"])
