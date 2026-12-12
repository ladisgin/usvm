"""Source-level semantics requiring both the PEG frontend and the machine."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from peg_machine import compile_source, discover, lower_assertion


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

    def test_generated_loop_slot_cannot_capture_a_numbered_name(self):
        # iterator1 at serial 2 and iterator at serial 12 used to both become #iterator12.
        padding = "".join(f"b{i}=0;" for i in range(9))
        source = f"a=0; iterator1=42; {padding} assert([for([7]) iterator1] == [42]);"
        goal = lower_assertion(source, "iterators.scad", [])
        path = self.write("program.json", json.dumps({"inputs": {}, "goal": goal}))
        run = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "machine", path],
                             capture_output=True, text=True, check=True)
        self.assertEqual("no_violation", json.loads(run.stdout)["status"])

    def test_named_assert_bindings_and_native_string_escapes(self):
        src = self.write("escapes.scad", r"""
            assert(message="named", condition=true);
            function checked() = assert(condition=true) 42;
            assert(checked()==42);
            assert(["\a","\0","\x00","\u0042","\U01f600","\uD800"] == ["a","0"," ","B","😀"," "]);
        """)
        self.assertEqual("no_violation", self.run_model(src)["status"])
        src = self.write("nested.scad", 'assert(message=assert(false) "x", condition=true);')
        self.assertEqual("candidate", self.run_model(src)["status"])

    def test_dynamic_configuration_in_iterations_and_geometry(self):
        src = self.write("model.scad", "function f()=$fn; for ($fn=[5]) assert(f()==0);")
        self.assertEqual("candidate", self.run_model(src)["status"])
        src = self.write("model.scad", "function f()=$fn; assert([for ($fn=[5,6]) f()]==[5,6]);")
        self.assertEqual("no_violation", self.run_model(src)["status"])
        src = self.write("model.scad", "translate([0,0,0], $fn=5) assert($fn==0);")
        self.assertEqual("candidate", self.run_model(src)["status"])

    def test_builtin_arity_only_affects_reachable_paths(self):
        src = self.write("model.scad", "x=false; if(x) assert(!is_undef(len([1],3))); assert(true);")
        self.assertEqual("no_violation", self.run_model(src)["status"])
        self.assertEqual("candidate", self.run_model(src, {"x": [True]})["status"])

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

    def test_repeated_library_calls_with_data_globals_fit_diagram_budget(self):
        dimensions = "".join(f"dim{i}={i}+1;\n" for i in range(25))
        self.write("lib.scad", dimensions + "function span()=dim0;")
        entry = self.write("model.scad", "use <lib.scad>\nfor (i=[1:100]) assert(span()==1);")
        run = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", entry, "--max-nodes", "500"],
                             capture_output=True, text=True)
        self.assertEqual(0, run.returncode, (run.stdout, run.stderr))
        self.assertEqual("no_violation", json.loads(run.stdout)["status"])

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

    def test_degrees_cross_and_exponential(self):
        src = self.write("math.scad", "assert(cos(90)==0 && sin(-30)==-0.5 && tan(45)==1);"
                         "assert(asin(0.5)==30 && atan(1)==45 && atan2(1,0)==90);"
                         "assert(exp(0)==1 && log(100)==2 && ln(1)==0 && exp(1000)>1e300);"
                         "assert(cross([1,2],[3,4])==-2 && cross([1,0,0],[0,1,0])==[0,0,1]);")
        self.assertEqual("no_violation", self.run_model(src)["status"])

    def test_stateful_comprehension_preserves_initial_scope_and_update_order(self):
        src = self.write("loop.scad", "n=1; j=7; assert([for(i=0; i<n; i=i+1,j=i) [i,j]]"
                         " == (n==0 ? [] : n==1 ? [[0,7]] : [[0,7],[1,1]]));")
        self.assertEqual("no_violation", self.run_model(src, {"n": [0, 1, 2]})["status"])
        self.assertEqual("candidate", self.run_model(src, {"n": [3]})["status"])

    def test_higher_order_argument_captures_its_defining_invocation(self):
        src = self.write("lambda.scad", "function apply(f,y)=is_function(f) ? f(y):0;"
                         "function g(y)=apply(function(x)y+x, 7); assert(g(v)==7+v); v=0;")
        self.assertEqual("no_violation", self.run_model(src, {"v": [-1, 3]})["status"])

    def test_user_argument_binding_matches_openscad(self):
        self.write("lib.scad", """
            extra=25;
            function values(a=7,b=8,c=extra)=[a,b,c,extra];
            module check(a=7,b=8,c=extra) {
                function nested(arg=c)=[arg,extra];
                assert(nested()==[25,11] && nested(extra=6)==[25,6]);
                assert([a,b,c,extra]==[2,8,25,11]);
                children();
            }
        """)
        src = self.write("model.scad", """
            use <lib.scad>
            extra=11;
            assert(values(c=1,2)==[2,8,1,25]);
            assert(values(1,2,3,assert(false) 0)==[1,2,3,25]);
            assert(values(1,a=2,extra=undef)==[2,8,25,undef]);
            check(a=assert(false) 0,2,extra=extra);
            check(a=assert(false) 0,2,extra=extra) assert(extra==11);
        """)
        self.assertEqual("no_violation", self.run_model(src)["status"])
        native = self.root / "model.echo"
        subprocess.run(["openscad", "-o", native, src], check=True, timeout=30)
        self.assertNotIn("ERROR:", native.read_text())

    def test_extended_binding_with_special_actual_is_inconclusive(self):
        calls = [("b", "b=9,b=$s,$s=8"), ("b", "b=$s,extra=9,$s=8"),
                 ("b,$s=8", "b=9,b=$s")]
        for formals, args in calls:
            with self.subTest(formals=formals, args=args):
                src = self.write("order.scad", f"$s=3; function f({formals})=b; assert(f({args})==3);")
                self.assertEqual("unsupported", self.run_model(src)["status"])
                output = self.root / "order.echo"
                subprocess.run(["openscad", "-o", output, src], check=True, timeout=30)
                self.assertIn("ERROR: Assertion", output.read_text())

    def test_extended_binding_with_imported_special(self):
        self.write("settings.scad", "$s=8; function f(b)=b; module m(b){assert(b==3); children();}")
        for call in ("assert(f(b=9,b=$s)==3);", "m(b=9,b=$s) cube();"):
            with self.subTest(call=call):
                src = self.write("order.scad", "use <settings.scad>\n$s=3;" + call)
                self.assertEqual("unsupported", self.run_model(src)["status"])
                output = self.root / "order.echo"
                subprocess.run(["openscad", "-o", output, src], check=True, timeout=30)
                self.assertIn("ERROR: Assertion", output.read_text())

    def test_dynamic_configuration_and_repeated_formals(self):
        src = self.write("params.scad", "function inner()=$setting; function f(a=3,b=4,a)=a;"
                         "assert(is_undef(inner())); let($setting=6) assert(inner()==6);"
                         "assert(is_undef(f()) && f(1)==1 && f(1,2,3)==3);")
        self.assertEqual("no_violation", self.run_model(src)["status"])

    def test_deferred_block_assignments_run_in_call_scope(self):
        src = self.write("child.scad", "x=1; module m(v){assert(v==2 && x==1 && $s==3);"
                         "let($s=4) children(0);} m(x){x=2; $s=3; assert(x==2 && $s==4);}")
        self.assertEqual("no_violation", self.run_model(src)["status"])
        src = self.write("child.scad", "module ignore(){} ignore(){x=assert(false) 1; cube();}")
        self.assertEqual("candidate", self.run_model(src)["status"])

    def test_recursive_lambda_default_and_callable_namespace(self):
        src = self.write("f.scad", "function go(n)=let(f=function(x,k=0) x==0?k:f(x-1,k+1)) f(n);"
                         "function clamp(x,min,max)=max(min(x,max),min);"
                         "assert(go(3)==3 && clamp(7,1,5)==5);")
        self.assertEqual("no_violation", self.run_model(src)["status"])

    def test_capture_and_dynamic_defaults_follow_native_scope(self):
        samples = [
            "assert(let(f=let($v=5) function() $v) f()==5);",
            "module rec(n,cb=undef){function v()=n; if(n==1) rec(2,function()v()); "
            "else assert(cb()==2);} rec(1);",
            "function f($q=4,x=$q)=x; $q=5; assert(f($q=8)==5);",
            "assert(1/sin(-0.0)==1/0);",
            "function f()=$parent_modules; module m(){let($parent_modules=8) assert(f()==1);} m();",
        ]
        for text in samples:
            with self.subTest(text=text):
                self.assertEqual("candidate", self.run_model(self.write("model.scad", text))["status"])
        src = self.write("for.scad", "assert([for(i=0;i<3;i=i+1,i=i+1)i]==[0,2]);")
        self.assertEqual("candidate", self.run_model(src)["status"])

    def test_parent_module_stack_tracks_calls_and_deferred_children(self):
        src = self.write("stack.scad", "module p(){children();} module q(){"
                         "assert($parent_modules==2 && parent_module(0)==\"q\" && parent_module()==\"p\");}"
                         "assert(is_undef($parent_modules)); p() translate([0,0]) q();")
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
        self.assertEqual("no_violation", self.run_model(src, function="local")["status"])
        self.assertEqual("no_violation", self.run_model(src, function="read")["status"])
        self.assertEqual("candidate", self.run_model(src, function="call")["status"])
        src = self.write("closures.scad", "f=function() 2; assert(f==3);")
        self.assertEqual("no_violation", self.run_model(src, {"f": [3]})["status"])
        src = self.write("closures.scad", "table=[assert(false) 1, function() 2]; assert(true);")
        self.assertEqual("candidate", self.run_model(src)["status"])
