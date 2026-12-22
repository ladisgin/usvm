"""Inspect possible top-level geometry calls at source defaults, without running the model."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch


class ModelEntryTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.source = Path(tmp.name).resolve() / "part.scad"

    def inspect(self, source, *options, code=0):
        run = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "inspect", source, *options],
                             capture_output=True, text=True, timeout=60, env=dict(os.environ, OPENSCADPATH=""))
        self.assertEqual(code, run.returncode, (run.stdout, run.stderr))
        report = json.loads(run.stdout)
        self.assertEqual("inspected" if code == 0 else "error", report["status"], report)
        return report

    def entry(self, text, status, name=None, reason=None):
        self.source.write_text(text, encoding="utf-8")
        entry = self.inspect(self.source, "--model-entry")["modelEntry"]
        self.assertEqual(status, entry["status"], entry)
        if status == "absent":
            self.assertEqual({"status": "absent"}, entry)
        else:
            self.assertEqual(name, entry["name"], entry)
            self.assertEqual(reason, entry["reason"], entry)
        return entry

    def test_declarations_and_diagnostics_alone_are_not_model_calls(self):
        self.entry("""
            // part();
            module part() { cube(1); }
            function f(x) = x + 1;
            echo("part();");
            assert(true);
        """, "absent")

    def test_include_runs_statements_but_use_only_exposes_modules(self):
        library = self.source.with_name("lib.scad")
        library.write_text("module part() { cube(); }\n  part();\n", encoding="utf-8")
        self.entry("use <lib.scad>", "absent")
        call = self.entry("use <lib.scad>\npart();", "active", "part", "module")
        self.assertEqual(str(self.source), call["source"]["origin"])
        call = self.entry("include <lib.scad>", "active", "part", "module")
        pos = call["source"]
        self.assertEqual((str(library), 2, 3), (pos["origin"], pos["line"], pos["column"]))

    def test_included_demo_uses_final_global_and_retains_call_location(self):
        library = self.source.with_name("demo.scad")
        library.write_text("show=false;\nif(show) square(3);\n", encoding="utf-8")
        call = self.entry("include <demo.scad>\nif(false) cube();", "disabled", "square", "branch")
        self.assertEqual(str(library), call["source"]["origin"])
        self.entry("include <demo.scad>\nshow=true;", "active", "square", "primitive")

    def test_active_else_can_select_a_module_that_emits_nothing(self):
        call = self.entry("""all=false; each_part=false;
            module generate(kind) { if (kind == "part") cube(); }
            if (all) for (i=[1:3]) generate(i);
            else if (each_part) sphere();
            else generate("unmatched");
        """, "active", "generate", "module")
        self.assertEqual(5, call["source"]["line"])

    def test_wrappers_and_negated_flag(self):
        self.entry("off=false; if(!off) echo(1) assert(true) render() translate([1,0,0]) circle(2);",
                   "active", "circle", "primitive")
        self.entry("module render() { cube(); } render();", "active", "render", "module")

    def test_legacy_extrusion_can_supply_its_own_profile(self):
        for name in ("linear_extrude", "rotate_extrude", "dxf_linear_extrude", "dxf_rotate_extrude"):
            with self.subTest(name=name):
                self.entry(f'{name}(file="part.dxf");', "active", name, "primitive")
                self.entry(f'{name}("part.dxf");', "active", name, "primitive")
        self.entry('linear_extrude(height=5,"part.dxf");', "active", "linear_extrude", "primitive")
        self.entry('rotate_extrude(angle=90,"part.dxf");', "active", "rotate_extrude", "primitive")
        self.entry('linear_extrude(2,"layer");', "absent")
        self.entry("linear_extrude(2);", "absent")
        self.entry("linear_extrude(2) square(4);", "active", "square", "primitive")
        self.entry('module linear_extrude(file) {} linear_extrude(file="part.dxf");',
                   "active", "linear_extrude", "module")

    def test_modifiers(self):
        for modifier, status, reason in (("*", "disabled", "disable"), ("%", "disabled", "background"),
                                         ("#", "active", "primitive"), ("!", "active", "primitive")):
            with self.subTest(modifier=modifier):
                self.entry(modifier + "cube();", status, "cube", reason)

    def test_root_can_escape_background_but_not_exclusion(self):
        for call in ("!%cube();", "%!cube();", "%translate([2,0]) !cube();"):
            self.entry(call, "active", "cube", "primitive")
        self.entry("*%!cube();", "disabled", "cube", "disable")
        self.entry("!translate([2,0]) %cube();", "disabled", "cube", "background")
        self.entry("%if(false) !cube();", "disabled", "cube", "branch")
        self.entry("%union() { %cube(); !circle(); }", "active", "circle", "primitive")

    def test_shadowed_global_does_not_decide_a_local_guard(self):
        for scope in ("let(show=true) if(show) cube();", "if(true) { show=true; if(show) cube(); }"):
            with self.subTest(scope=scope):
                self.entry("show=false; " + scope, "indeterminate", "cube", "condition")

    def test_literal_loops_reach_the_call_without_expansion(self):
        for loop in ("for", "intersection_for"):
            for values in ("[0,180]", "[[0,1],[-1,0]]", "[10:90:280]", "[3:1]", "[3:-1:1]", "[-1:0.1:-1]"):
                with self.subTest(loop=loop, values=values):
                    self.entry(f"{loop}(a={values}) rotate(a) cube();", "active", "cube", "primitive")
        self.entry("for(i=[1:2],j=[true,false]) cube();", "active", "cube", "primitive")
        self.entry("if(false) for(i=[1:2]) cube();", "disabled", "cube", "branch")

    def test_legacy_lexer_can_drop_underflowed_literals(self):
        for values in ("[1e-315]", "[1e-324]"):
            self.entry(f"a=1; for(i={values}) cube();", "indeterminate", "cube", "loop")
        self.entry("a=1; for(i=[0.0e-324]) cube();", "active", "cube", "primitive")
        # With a unary minus the dropped literal leaves invalid syntax.
        self.source.write_text("for(i=[-1e-324]) cube();")
        self.assertNotIn("modelEntry", self.inspect(self.source, "--model-entry", code=2))

    def test_native_module_range_limit_counts_both_endpoints(self):
        for loop in ("for", "intersection_for"):
            for expr in ("[0:9998]", "[9998:-1:0]"):
                self.entry(f"{loop}(i={expr}) cube();", "active", "cube", "primitive")
            for expr in ("[0:9999]", "[9999:-1:0]", "[0:99999]"):
                self.entry(f"{loop}(i={expr}) cube();", "indeterminate", "cube", "loop")

    def test_implicit_descending_range_depends_on_dialect(self):
        from model_entry import _nonempty_iterable
        from openscad_parser.ast import getASTfromString

        first, second = getASTfromString("a=[3:1]; b=[3:-1:1];", origin="range.scad")
        for dialect in ("2021.01", "2026.11-RC1", "2026-dev"):
            with patch.dict(os.environ, USVM_OPENSCAD_STANDARD=dialect):
                self.assertEqual(dialect == "2021.01", _nonempty_iterable(first.expr))
                self.assertTrue(_nonempty_iterable(second.expr))

    def test_complex_guards_and_uncertain_loops(self):
        self.entry("x=2; if(x>0) cube();", "indeterminate", "cube", "condition")
        for values in ("[]", "[each []]", "[for(j=[]) j]", "[1:0:2]", "[3:1:1]", "[0:-1:2]",
                       "[0:100000]", "[0:n]", "[n]", "[1],j=[]"):
            with self.subTest(values=values):
                self.entry(f"n=2; for(i={values}) cube();", "indeterminate", "cube", "loop")
        self.entry("intersection_for(i=items) cube();", "indeterminate", "cube", "loop")
        self.entry("if(missing) for(i=[1]) cube();", "indeterminate", "cube", "condition")

    def test_string_branch_uses_plain_global_literals(self):
        self.entry('part="Both"; if(part!="Top") cube();', "active", "cube", "primitive")
        self.entry('part="Top"; if("Top"==part) square(); else sphere();', "active", "square", "primitive")
        self.entry('x=""; y=""; if(x!=y) cube();', "disabled", "cube", "branch")
        self.entry('part="top"; if(!(part=="Top")) circle();', "active", "circle", "primitive")

    def test_string_branch_respects_shadowing_and_dynamic_or_escaped_operands(self):
        for call in ('let(part="Top") if(part=="Top")', 'for(part=["Top"]) if(part=="Top")',
                     'translate([0,0]) if(part==str("Top"))', 'if($part=="Both")', r'if(part=="B\u006fth")'):
            with self.subTest(call=call):
                self.entry('part="Both"; $part="Both"; ' + call + ' cube();', "indeterminate", "cube", "condition")

    def test_first_active_wins_then_first_indeterminate_then_first_disabled(self):
        text = "if(false) square(); if(false) cube();"
        self.entry(text, "disabled", "square", "branch")
        text += " missing(); unknown();"
        self.entry(text, "indeterminate", "missing", "unknown_module")
        self.entry(text + " sphere(); cylinder();", "active", "sphere", "primitive")

    def test_opt_in_only_and_requires_a_file_with_source_defaults(self):
        self.source.write_text("cube();", encoding="utf-8")
        self.assertNotIn("modelEntry", self.inspect(self.source))
        self.inspect(self.source, "--model-entry", "--customizer", code=2)
        self.inspect(self.source.parent, "--model-entry", code=2)
        info = self.inspect(self.source.parent, "--entry", self.source.name, "--model-entry")
        self.assertEqual("active", info["modelEntry"]["status"])

    def test_missing_dependency_is_an_error(self):
        self.source.write_text("include <missing_model_entry.scad>\ncube();", encoding="utf-8")
        info = self.inspect(self.source, "--model-entry", code=2)
        self.assertNotIn("modelEntry", info)
        self.assertIn("missing_model_entry.scad", info["reason"])
