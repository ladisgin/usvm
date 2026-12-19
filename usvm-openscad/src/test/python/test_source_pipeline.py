"""End-to-end tests of the installed usvm-openscad application."""
import json
import math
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

    def test_discrete_input_guards_cover_steps_and_replay_interior_witnesses(self):
        source = self.write("discrete.scad", """
function steps(x) = let(s=sign(x), q=round(x))
    (s==0 ? x==0 : s<0 ? x<0 : x>0) &&
    (x<=-1.5 ? q<=-2 : x<=-0.5 ? q==-1 : x<0.5 ? q==0 : x<1.5 ? q==1 : q>=2);
function nonzero(x) = sign(x)!=0;
function skip(x) = 17!=round(x);
""")
        for mode in ("interval", "taylor"):
            args = ("analyze", source, "--inputs", '{"x":{"real":[-1300,500]}}',
                    "--trig-mode", mode, "--interval-max-boxes", "1", "--contract")
            result = self.run_cli(0, "no_violation", *args, "steps")
            stats = result["analysis"]["metrics"]
            self.assertEqual((1, 0), (stats["boxesChecked"], stats["pointsChecked"]))
            for name, witness in (("nonzero", 0), ("skip", 17)):
                report = self.run_cli(1, "confirmed", *args, name)
                self.assertEqual({"x": witness}, report["analysis"]["inputs"])

    def test_stored_sign_and_round_follow_input_guards_in_geometry(self):
        source = self.write("dimensions.scad", """
x=0; s=sign(x); q=round(x);
cube([x>0 ? s : x<0 ? -s : 1, x>=0.5 && x<1.5 ? q : 1, 1]);
""")
        bounds = {"kind": "bounds", "min": [0,0,0], "max": [1,1,1], "tolerance": 0.001}
        report = self.run_cli(0, "no_violation", "analyze", source, "--geometry", json.dumps(bounds),
                              "--inputs", '{"x":{"real":[-10,10]}}', "--trig-mode", "interval",
                              "--interval-max-boxes", "1")
        stats = report["analysis"]["metrics"]
        self.assertEqual((1, 0, 0), (stats["boxesChecked"], stats["pointsChecked"], stats["geometryEvaluations"]))
        self.assertGreater(stats["geometryBoxChecks"], 0)

    def test_assertion_coverage_is_per_input_and_per_series_entry(self):
        source = self.write("reach.scad", "p=0; k=0;\nif(p<=k) assert(p>=0);")
        rows = [{"p": [0, 1, 2, 3], "k": [k]} for k in (0, 2, 3)]
        args = ("analyze", source, "--series", json.dumps(rows), "--reuse-ir", "--reuse-jvm", "--pair-axes")
        plain = self.run_cli(0, "complete", *args)["results"]
        measured = self.run_cli(0, "complete", *args, "--assertion-coverage")["results"]
        self.assertEqual(3, len(measured))
        for before, after, count in zip(plain, measured, (1, 3, 4)):
            self.assertNotIn("assertionCoverage", before["analysis"])
            self.assertEqual("no_violation", after["status"])
            coverage = after["analysis"]["assertionCoverage"]
            self.assertTrue(coverage["complete"])
            self.assertEqual(4, coverage["totalModels"])
            self.assertEqual([(2, count)], [(site["source"]["line"], site["reachedModels"])
                                           for site in coverage["sites"]])

    def test_coverage_preserves_unreached_and_confirmed_outcomes(self):
        source = self.write("reach.scad", "x=0;\nif(x>0) assert(x<2);")
        args = ("analyze", source, "--assertion-coverage", "--inputs")
        empty = self.run_cli(3, "no_assertions_reached", *args, '{"x":[0]}')
        coverage = empty["analysis"]["assertionCoverage"]
        self.assertTrue(coverage["complete"])
        self.assertEqual([(2, 0)], [(site["source"]["line"], site["reachedModels"])
                                   for site in coverage["sites"]])
        self.assertEqual(0, empty["analysis"]["metrics"]["assertionChecks"])
        failed = self.run_cli(1, "confirmed", *args, '{"x":[0,1,2]}')
        self.assertEqual({"x": 2}, failed["analysis"]["inputs"])
        partial = failed["analysis"]["assertionCoverage"]
        self.assertFalse(partial["complete"])
        self.assertEqual(2, partial["sites"][0]["reachedModels"])

    def test_coverage_keeps_unvisited_columns_distinct_and_labels_early_stop(self):
        source = self.write("columns.scad", "p=0; if(p<2) assert(true); if(p>0) assert(true); if(p>3) assert(true);")
        inputs = ("--inputs", '{"p":[0,0,1,2,3]}', "--assertion-coverage")
        report = self.run_cli(0, "no_violation", "analyze", source, *inputs)
        coverage = report["analysis"]["assertionCoverage"]
        self.assertTrue(coverage["complete"])
        self.assertEqual([(14, 3), (36, 3), (58, 0)], sorted(
            (site["source"]["column"], site["reachedModels"]) for site in coverage["sites"]))

        stopped = self.write("stopped.scad", "p=0; assert(p>0);\nassert(true);")
        failed = self.run_cli(1, "confirmed", "analyze", stopped, *inputs)
        coverage = failed["analysis"]["assertionCoverage"]
        self.assertFalse(coverage["complete"])
        self.assertEqual([(1, 5), (2, 0)], [(site["source"]["line"], site["reachedModels"])
                                            for site in coverage["sites"]])

    def test_coverage_requires_a_finite_machine_query(self):
        source = self.write("reach.scad", "x=1; assert(x>0); cube(x);")
        for flags in (("--trig-mode", "interval", "--inputs", '{"x":{"real":[1,2]}}'),
                      ("--geometry-engine", "native", "--geometry", '{"kind":"nonempty","dimension":3}')):
            report = self.run_cli(2, "error", "analyze", source, "--assertion-coverage", *flags)
            self.assertIn("--assertion-coverage", report["reason"])

    def test_syntax_probe_validates_include_closure_once(self):
        from peg_machine import SourceProject
        source = self.write("root.scad", "include <sub/part.scad> use <lib.scad> assert(f()==a);")
        part = self.write("sub/part.scad", "include <nested.scad>")
        nested = self.write("sub/nested.scad", "a=1;")
        lib = self.write("lib.scad", "function f()=1;")
        probes = []
        run = subprocess.run

        def record(args, **kwargs):
            probes.append(Path(args[-1]).read_text())
            return run(args, **kwargs)

        with patch("peg_machine.subprocess.run", side_effect=record):
            project = SourceProject(source, [])
        self.assertEqual(set(project.files), {source, part, nested, lib})
        self.assertEqual(probes, [f"use <{source}>\nuse <{lib}>\n"])
        with patch("source_replay._dependencies", return_value={source}):
            with patch("peg_machine.subprocess.run", side_effect=record):
                SourceProject(source, [])
        self.assertEqual(len(probes), 3)
        self.assertIn(f"use <{nested}>", probes[-1])
        nested.write_text("a=;")
        with self.assertRaisesRegex(ValueError, "validation failed"):
            SourceProject(source, [])

    def test_invalid_utf8_ord_and_iteration_are_checked_in_original_source(self):
        source = self.root / "bytes.scad"
        source.write_bytes(b's="\xff";assert(is_undef(ord(s)));\n'
                           b'assert(is_undef(ord("A\xff")));\n'
                           b'echo([for(c="A\xa4\xc4\xd6\xdc\xdfZ")ord(c)]);')
        report = self.run_cli(0, "no_violation", "analyze", source, "--observe-echo")
        self.assertEqual([65, None, None, None, 90], report["analysis"]["echoEvents"][0]["arguments"][0]["value"])
        source.write_bytes(b's="\xff";assert(!is_undef(ord(s)));')
        report = self.run_cli(1, "confirmed", "analyze", source)
        self.assertEqual(6, report["analysis"]["source"]["startOffset"])
        self.assertEqual(1, report["replay"]["source"]["line"])
        self.run_cli(0, "no_violation", "analyze", source, "--inputs", '{"s":["ÿ"]}')

    def test_invalid_utf8_cannot_escape_ordinal_use(self):
        from peg_machine import compile_source
        source = self.root / "bytes.scad"
        for data in (b's="\xff";assert(is_undef(s));', b'echo("\xff");',
                     b'assert(len("\xff")==1);', b'assert([for(c="\xff")c]==[]);',
                     b'function ord(x)=x; assert(is_undef(ord("\xff")));'):
            with self.subTest(source=data):
                source.write_bytes(data)
                with self.assertRaisesRegex(ValueError, "Invalid UTF-8"):
                    compile_source(source, {}, observe_echo=True)

    def test_native_multiply_add_rounding_in_constant_dot_products(self):
        expressions = """let(a=[-1,1+2^-27], b=[1,1-2^-27], m=[[1],[b[1]]])
            [a*b==0, ([a]*b)[0]==0, (a*m)[0]==0, ([a]*m)[0][0]==0,
             norm([0.1,2.1])==2.1023796041628637]"""
        source = self.write("products.scad", f"function products() = {expressions};\necho(products());")
        output = self.root / "products.echo"
        subprocess.run(["openscad", "-o", output, source], check=True, timeout=30)
        expected = json.loads(output.read_text().strip().removeprefix("ECHO: "))
        self.assertEqual(5, len(expected))
        source.write_text(f"function products() = {expressions};\n"
                          f"function check(x) = products() == {json.dumps(expected)};")
        args = ("analyze", source, "--contract", "check", "--inputs")
        self.run_cli(0, "no_violation", *args, '{"x":[1]}')
        self.run_cli(0, "no_violation", *args, '{"x":{"real":[1,2]}}', "--trig-mode", "interval")

    def test_cross_rounding_matches_native_in_both_orientations(self):
        # Scale away the tiny residual before echo so a nonzero minor prints as an exact integer.
        definition = """function minors(p) = let(u=1+p*2^-28, v=1-p*2^-28)
            [cross([u,1],[1,v]), cross([0,u,1],[0,1,v]).x,
             cross([1,0,u],[v,0,1]).y, cross([u,1,0],[1,v,0]).z,
             cross([1,u],[v,1]), cross([0,1,u],[0,v,1]).x,
             cross([u,0,1],[1,0,v]).y, cross([1,u,0],[v,1,0]).z] * 2^56;"""
        source = self.write("cross.scad", definition + "\necho([minors(0),minors(1)]);")
        output = self.root / "cross.echo"
        subprocess.run(["openscad", "-o", output, source], check=True, timeout=30)
        expected = json.loads(output.read_text().strip().removeprefix("ECHO: "))
        self.assertEqual([0] * 8, expected[0])
        self.assertEqual(8, len(expected[1]))
        source.write_text(definition + f"\np=0; expected={json.dumps(expected)}; assert(minors(p)==expected[p]);")
        args = ("analyze", source, "--inputs", '{"p":[0,1]}')
        self.run_cli(0, "no_violation", *args)
        source.write_text(definition + "\np=0; assert(minors(p)==minors(0));")
        if any(expected[1]):
            report = self.run_cli(1, "confirmed", *args)
            self.assertEqual({"p": 1}, report["analysis"]["inputs"])
        else:
            self.run_cli(0, "no_violation", *args)

    def test_local_lambda_observes_assignment_at_invocation(self):
        for body, domain, witness in (
            ("module m(){f=function() x; x=p; assert(f()==1);} m();", [1, 2], 2),
            ("module m(){f=function() x; a=f(); x=p; assert(a==f());} m();", [1, 2], 2),
            ("function read(p)=let(f=function() x,x=p) f(); assert(read(p)==1);", [1, 2], 2),
            ("function make(p)=let(f=function() x,x=p) f; g=make(p); assert(g()==1);", [1, 2], 2),
            ("module m(){f=function() x; x=p; assert(f()==2);} m();", [2, 1], 1),
            ("module m(){f=function() x; x=p; assert(f()==2);} m();", [1, 2], 1),
        ):
            with self.subTest(body=body, domain=domain):
                source = self.write("local.scad", "p=1; x=1;\n" + body)
                report = self.run_cli(1, "confirmed", "analyze", source, "--inputs", json.dumps({"p": domain}))
                self.assertEqual({"p": witness}, report["analysis"]["inputs"])
                self.assertEqual(2, report["analysis"]["source"]["line"])

    def test_local_capture_is_per_activation_and_path(self):
        source = self.write("frames.scad", """
            p=1; x=1;
            function make(p)=let(f=function() y,y=p) f;
            a=make(p); b=make(p+1);
            assert(a()==p && b()==p+1);
            assert(let(f=function() x) let(x=p) f()==1);
            assert(let(a=x,x=p) a==1);
            assert(let(f=function() x,x=p,x=9) f()==p);
            assert(let(fs=[function() x],f=fs[0],a=f(),x=p) [a,f()]==[1,p]);
            function pair(x,p)=let(f=function() x,a=f(),x=p) [a,f()];
            assert(pair(7,p)==[7,p]);
            assert(let(f=function() x,x=p==1 ? 2*p : 3*p) f()==(p==1 ? 2*p : 3*p));
            module m(){f=function() x; function g()=f(); x=p; assert(g()==p);} m();
        """)
        self.run_cli(0, "no_violation", "analyze", source, "--inputs", '{"p":[1,2]}', "--share-bindings")
        self.run_cli(0, "no_violation", "analyze", source, "--inputs", '{"p":[2]}', "--reclaim-call-nodes")

    def test_unknown_call_before_a_captured_binding_does_not_evaluate_arguments(self):
        source = self.write("late.scad", """
            assert(let(a=x(assert(false) 1), g=function() x, x=2) is_undef(a) && g()==2);
            assert(let(g=function() x, a=x(), x=2) is_undef(a) && g()==2);
            assert(let(x=function() 7) let(g=function() x, a=x(), x=2) a==7 && g()==2);
        """)
        self.run_cli(0, "no_violation", "analyze", source)

    def test_local_lambda_drives_geometry(self):
        source = self.write("width.scad", "p=1; x=1; module m(){f=function() x; x=p; cube([f(),1,1]);} m();")
        query = {"kind": "bounds", "min": [0, 0, 0], "max": [1, 1, 1], "tolerance": 0.001}
        for engine in ("symbolic", "hybrid"):
            with self.subTest(engine=engine):
                report = self.run_cli(1, "confirmed", "analyze", source, "--inputs", '{"p":[1,2]}',
                                      "--geometry", json.dumps(query), "--geometry-engine", engine)
                self.assertEqual({"p": 2}, report["analysis"]["inputs"])
                self.assertEqual([2, 1, 1], report["replay"]["observation"]["max"])

    def test_finite_numeric_boundary_witnesses(self):
        for predicate, domain, witness in (
            ("[1:1:p]==[1:1:3.1]", [3, 4], 4),
            ("[1:1:p]==[1:1:3.1]", [4, 3], 4),
            ("[1:1:p]!=[1:1:3.1]", [3, 4], 3),
            ('str(p==0 ? 1.23457 : 1.234565)=="1.23457"', [0, 1], 1),
            ("!is_num(pow(1,0/p)) || p==1", [0, 1], 0),
        ):
            with self.subTest(predicate=predicate, domain=domain):
                source = self.write("numeric.scad", f"p=0;\nassert({predicate});")
                report = self.run_cli(1, "confirmed", "analyze", source, "--inputs", json.dumps({"p": domain}))
                self.assertEqual({"p": witness}, report["analysis"]["inputs"])

    def test_recursive_children_remain_lazy_and_obey_execution_budgets(self):
        source = self.write("recursive.scad", """
depth = 3;
module first(n) {
    if (n > 0) second(n) children(1);
    else children(1);
}
module second(n) {
    first(n-1) {
        assert(false);
        children();
    }
}
first(depth) { assert(false); echo(depth); }
""")
        args = ("analyze", source, "--inputs", '{"depth":[0,1,3]}', "--observe-echo")
        report = self.run_cli(0, "observed", *args, "--max-steps", "3000", "--max-call-depth", "30")
        values = [e["arguments"][0]["value"] for e in report["analysis"]["echoEvents"]]
        self.assertCountEqual([0, 1, 3], values)
        for flag, limit in (("--max-call-depth", "4"), ("--max-steps", "50")):
            with self.subTest(flag=flag):
                self.run_cli(3, "budget_exhausted", *args, flag, limit)

    def test_echo_and_faces_share_the_selected_call_arguments(self):
        source = self.write("observations.scad", """
module mesh(x) {
    echo(selected=x, extra=extra);
    polyhedron(points=[[0,0,0],[x,0,0],[0,extra,0]], faces=[[0,2,1]]);
}
mesh(x=echo("discarded") 1, 7, extra=3);
""")
        report = self.run_cli(0, "observed", "analyze", source, "--polyhedron-faces", "--observe-echo")
        analysis = report["analysis"]
        self.assertEqual({"points": [[0,0,0],[7,0,0],[0,3,0]], "faces": [[0,2,1]]}, analysis["polyhedron"])
        self.assertEqual([[{"name": "selected", "value": 7}, {"name": "extra", "value": 3}]],
                         [event["arguments"] for event in analysis["echoEvents"]])

    def test_path_specific_echo_order_and_expression_value(self):
        library = self.write("echo/lib.scad",
            'function select(x) = (echo("guard", x) x > 0) ? (echo(positive=x) x+1) : 9;\n')
        source = self.write("trace.scad", """use <echo/lib.scad>
x=0;
module show(x) {
  if (x >= 0) echo(select(x), result=x*2) echo("child");
  if (false && (echo("unreachable condition") true)) echo("unreachable module");
}
show(x);
""")
        report = self.run_cli(0, "observed", "analyze", source, "--observe-echo",
                              "--inputs", '{"x":[-1,0,2,2]}')
        records = report["analysis"]["echoEvents"]
        self.assertFalse(any(e["inputs"]["x"] == -1 for e in records))
        for index, x in enumerate([-1, 0, 2, 2]):
            events = [e for e in records if e["choices"] == [index]]
            expected = []
            if x >= 0:
                expected.append((library, 1, 23, [(None, "guard"), (None, x)]))
                if x > 0:
                    expected.append((library, 1, 50, [("positive", x)]))
                expected.extend([(source, 4, 15, [(None, x+1 if x > 0 else 9), ("result", x*2)]),
                                 (source, 4, 43, [(None, "child")])])
            actual = [(Path(e["source"]["origin"]), e["source"]["line"], e["source"]["column"],
                       [(a["name"], a["value"]) for a in e["arguments"]]) for e in events]
            self.assertEqual(expected, actual)
            self.assertTrue(all(e["inputs"] == {"x": x} for e in events))
            for event in events:
                loc = event["source"]
                self.assertTrue(Path(loc["origin"]).read_text()[loc["startOffset"]:loc["endOffset"]].startswith("echo("))
            native = subprocess.run(["openscad", "-D", f"x={x}", "-o", self.cwd / "trace.echo", source],
                                    capture_output=True, check=True)
            lines = (self.cwd / "trace.echo").read_text().splitlines()
            expected_lines = []
            if x >= 0:
                expected_lines.append(f'ECHO: "guard", {x}')
                if x > 0:
                    expected_lines.append(f"ECHO: positive = {x}")
                expected_lines.extend([f"ECHO: {x+1 if x > 0 else 9}, result = {x*2}", 'ECHO: "child"'])
            self.assertEqual(expected_lines, lines, native.stderr)

    def test_echo_arguments_run_once_and_budget_preserves_prefix(self):
        source = self.write("args.scad", """function mark(x) = echo(x) x;
echo(mark(1), v=mark(2), v=undef) echo();
""")
        report = self.run_cli(0, "observed", "analyze", source, "--observe-echo")
        args = [[(a["name"], a["value"]) for a in e["arguments"]] for e in report["analysis"]["echoEvents"]]
        self.assertEqual([[(None, 1)], [(None, 2)], [(None, 1), ("v", 2), ("v", None)], []], args)
        limited = self.run_cli(3, "budget_exhausted", "analyze", source, "--observe-echo", "--max-echo-records", "2")
        self.assertEqual(report["analysis"]["echoEvents"][:2], limited["analysis"]["echoEvents"])
        default = self.run_cli(3, "no_assertions_reached", "analyze", source)
        self.assertNotIn("echoEvents", default["analysis"])

    def test_echo_matches_native_binding_and_ignored_operands(self):
        source = self.write("binding-order.scad", """function id(a,b)=a;
function mk()=function() echo("closure") 1;
q=id(mk(),mk());
echo(q());
module m(x=42) { function inner(z)=z; echo(inner(echo("inner") x)); }
m(echo("actual") 3);
g=function(x) x;
echo(g(echo("invoke") 4));
echo(search(string_or_vector=echo("s") [1], match_value=echo("v") 1));
hull(echo("unused hull operand") 2) echo("child");
cube(1, false, echo("unused cube operand") 3);
union(echo("unused union operand") 1) echo("union child");
""")
        report = self.run_cli(0, "observed", "analyze", source, "--observe-echo")
        values = [e["arguments"][0]["value"] for e in report["analysis"]["echoEvents"]]
        self.assertEqual(["closure", 1, "actual", "inner", 3, "invoke", 4, "s", "v", [[]], "child", "union child"], values)
        native = self.cwd / "bindings.echo"
        subprocess.run(["openscad", "-o", native, source], check=True)
        lines = [line.removeprefix("ECHO: ") for line in native.read_text().splitlines() if line.startswith("ECHO: ")]
        self.assertEqual(values, [json.loads(line) for line in lines])

    def test_boolean_modules_ignore_arguments_but_reach_child_assertions(self):
        for name in ("union", "difference", "intersection"):
            for condition in ("true", "false"):
                with self.subTest(module=name, condition=condition):
                    source = self.write("ignored.scad", f"{name}(assert({condition}) 0) cube();")
                    report = self.run_cli(3, "no_assertions_reached", "analyze", source)
                    self.assertEqual(0, report["analysis"]["metrics"]["assertionChecks"])
            with self.subTest(module=name):
                source = self.write("child.scad", f"{name}() assert(false) cube();")
                report = self.run_cli(1, "confirmed", "analyze", source)
                self.assertEqual(1, report["analysis"]["metrics"]["assertionChecks"])

    def test_boolean_modules_preserve_echo_and_geometry_of_children(self):
        query = {"kind": "bounds", "min": [0, 0, 0], "max": [1, 1, 1], "tolerance": 0.001}
        for name in ("union", "difference", "intersection"):
            with self.subTest(module=name):
                source = self.write("children.scad", f'{name}(assert(false) 0) echo("child") cube();')
                report = self.run_cli(0, "observed", "analyze", source, "--observe-echo")
                self.assertEqual(["child"], [e["arguments"][0]["value"] for e in report["analysis"]["echoEvents"]])
                self.run_cli(0, "no_violation", "analyze", source, "--geometry", json.dumps(query))

    def test_user_defined_union_still_binds_its_argument(self):
        source = self.write("override.scad", "module union(x) { assert(x > 0); children(); }\nunion(-1) cube();")
        self.run_cli(1, "confirmed", "analyze", source)

    def test_offset_fragment_argument_scope_matches_openscad(self):
        source = self.write("offset.scad", """
$fa=12;
offset(r=echo($fa) 1, $fa=45) { $fa=99; echo($fa); square(1); }
offset($fa=45, r=echo($fa) 1) { echo($fa); square(1); }
""")
        report = self.run_cli(0, "observed", "analyze", source, "--observe-echo")
        observed = [event["arguments"][0]["value"] for event in report["analysis"]["echoEvents"]]
        native = self.cwd / "offset.echo"
        subprocess.run(["openscad", "-o", native, source], check=True)
        self.assertEqual([45, 45, 12, 45], observed)
        self.assertEqual(observed, [int(line.removeprefix("ECHO: ")) for line in native.read_text().splitlines()])

    def test_extrude_fragment_scope_matches_openscad(self):
        source = self.write("fragments.scad", """
$fa=2;
$fs=1;
precision=3;
rotate_extrude($fs=precision) { $fs=7; echo($fs); translate([3,0]) circle(1); }
linear_extrude($fa=6,$fs=$fa) { $fa=7; echo([$fa,$fs]); square(1); }
rotate_extrude($fs=$fa,$fa=6) { $fa=7; echo([$fa,$fs]); translate([3,0]) circle(1); }
linear_extrude($fs=5,$fn=$fs) { echo([$fn,$fs]); square(1); }
linear_extrude(height=echo($fs) 2,$fs=5) square(1);
linear_extrude($fs=5,height=echo($fs) 2) square(1);
echo([$fa,$fs]);
""")
        report = self.run_cli(0, "observed", "analyze", source, "--observe-echo")
        observed = [event["arguments"][0]["value"] for event in report["analysis"]["echoEvents"]]
        native = self.cwd / "fragments.echo"
        subprocess.run(["openscad", "-o", native, source], check=True, timeout=30)
        expected = [json.loads(line[6:]) for line in native.read_text().splitlines() if line.startswith("ECHO: ")]
        self.assertEqual([3, [6, 2], [6, 6], [1, 5], 5, 1, [2, 1]], expected)
        self.assertEqual(expected, observed)
        self.run_cli(3, "no_assertions_reached", "analyze", source)

    def test_extrude_unverified_special_bindings_remain_unsupported(self):
        for args in ("$other=1", "$fs=1,$fs=2", 'file="a.dxf",$fs=5',
                     'unverified=3,height=$fn,$fn=6'):
            with self.subTest(args=args):
                source = self.write("unverified.scad", f"linear_extrude({args}) echo($fs);")
                self.run_cli(3, "unsupported", "analyze", source, "--observe-echo")

    def test_extrude_does_not_apply_offset_argument_order(self):
        source = self.write("extrude.scad", """
$fn=12;
linear_extrude(center=true, height=assert($fn==45) 2, $fn=45) square(1);
""")
        self.run_cli(1, "confirmed", "analyze", source)

    def test_echo_special_and_discarded_actuals(self):
        source = self.write("actuals.scad", """function f(x)=x;
cube(echo($fn) 1, $fn=42);
cube($fn=41, size=echo($fn) 1);
echo(f(echo($fn) $fn, $fn=48));
echo(f($fn, $fn=49));
echo(f(x=echo("shadowed") 1, x=2));
echo(f(1, echo("excess") 2));
g=function(x) x;
echo(g(3, echo("unused") 4));
""")
        report = self.run_cli(0, "observed", "analyze", source, "--observe-echo")
        values = [e["arguments"][0]["value"] for e in report["analysis"]["echoEvents"]]
        self.assertEqual([42, 0, 48, 48, 49, 2, 1, 3], values)
        native = self.cwd / "actuals.echo"
        subprocess.run(["openscad", "-o", native, source], check=True)
        self.assertEqual(values, [json.loads(line[6:]) for line in native.read_text().splitlines()
                                  if line.startswith("ECHO: ")])

    def test_echo_order_independent_special_actuals(self):
        source = self.write("specials.scad", """$fn=12;
n=3;
module show(x, $fn=64) { echo([x,$fn]); }
module pitch(a,b) { echo([a,b,$pitch]); }
show(n+1);
show(n*2,$fn=$fn);
show([n,2],$fn=n+5);
pitch(n+1,2*n,$pitch=[n,n+1]);
cylinder(r=n,h=2*n,$fn=$fn);
linear_extrude(height=n,$fn=$fn) { $fn=99; echo($fn); square(1); }
rotate_extrude(angle=n,$fn=2*n) { $fn=echo($fn+1) 99; echo($fn); square(1); }
echo($fn);
""")
        report = self.run_cli(0, "observed", "analyze", source, "--observe-echo",
                              "--inputs", '{"n":[3,5]}')
        for n in (3, 5):
            values = [event["arguments"][0]["value"] for event in report["analysis"]["echoEvents"]
                      if event["inputs"]["n"] == n]
            native = self.cwd / "specials.echo"
            subprocess.run(["openscad", "-o", native, "-D", f"n={n}", source], check=True)
            expected = [json.loads(line[6:]) for line in native.read_text().splitlines()
                        if line.startswith("ECHO: ")]
            self.assertEqual([[n+1, 64], [n*2, 64], [[n, 2], n+5], [n+1, 2*n, [n, n+1]],
                              12, 2*n+1, 2*n, 12], expected)
            self.assertEqual(expected, values)

    def test_special_self_reference_is_independent_of_observation(self):
        source = self.write("forward.scad", """$fn=12;
module check($fn=64) { assert($fn == 64); }
check($fn=$fn);
""")
        for flags in ([], ["--observe-echo"]):
            self.run_cli(0, "no_violation", "analyze", source, *flags)

    def test_self_binding_is_visible_to_sibling_arguments(self):
        source = self.write("sibling.scad", """$fn=12;
module check(x,$fn=17) { assert(x != $fn); }
check(x=$fn,$fn=$fn);
""")
        for flags in ([], ["--observe-echo"]):
            self.run_cli(1, "confirmed", "analyze", source, *flags)

    def test_parent_module_nan_matches_selected_executable(self):
        probe = self.write("cast.scad", 'module m(){x=parent_module(0/0); echo(is_undef(x),x=="m");} m();')
        out = self.root / "cast.echo"
        subprocess.run(["openscad", "-o", out, probe], check=True, timeout=30)
        code, status = {"ECHO: false, true": (1, "confirmed"),
                        "ECHO: true, false": (0, "no_violation")}.get(out.read_text().strip(), (3, "unsupported"))
        for index in ("p/p", "arg=p/p"):
            source = self.write("parent.scad", f"""p=1;
module m(){{
    assert(is_undef(parent_module({index})));
}}
m();
""")
            for flags in ([], ["--observe-echo"]):
                result = self.run_cli(code, status, "analyze", source, "--inputs", '{"p":[1,0]}', *flags)
                if status == "confirmed":
                    self.assertEqual({"p": 0}, result["analysis"]["inputs"])
                    self.assertEqual(3, result["analysis"]["source"]["line"])

    def test_parent_module_continuous_index(self):
        source = self.write("index.scad", """p=0;
module outer(){ inner(); }
module inner(){ assert(parent_module(p)==(p<1 ? "inner" : "outer")); }
outer();
""")
        for lo, hi in ((.1, .9), (1.1, 1.9)):
            self.run_cli(0, "no_violation", "analyze", source,
                         "--inputs", json.dumps({"p": {"real": [lo, hi]}}),
                         "--trig-mode", "interval", "--interval-max-boxes", "1")

    def test_parent_module_preserves_other_indices(self):
        source = self.write("selector.scad", """
module outer() { nested(); }
module nested() {
    assert(parent_module(-0.9)=="nested" && parent_module(arg=1.5)=="outer" && parent_module()=="outer");
    assert(is_undef(parent_module(false)) && is_undef(parent_module([0/0])) && is_undef(parent_module(1/0)));
    assert(is_undef([1,2][0/0]) && is_undef("ab"[0/0]) && is_undef([2:4][0/0]));
}
outer();
""")
        self.run_cli(0, "no_violation", "analyze", source)

    @unittest.skipUnless(os.name == "posix", "requires an executable script")
    def test_parent_module_requires_unambiguous_nan_probe(self):
        fake = self.write("openscad", '#!/bin/sh\necho "$PRETEND_ECHO" > "$2"\n')
        fake.chmod(0o700)
        nan = ["op", "/", ["lit", 0], ["lit", 0]]
        key = ["op", "parent_selector", nan]
        path = self.write("parent.json", json.dumps({"inputs": {}, "goal": ["op", "==", key, ["lit", 0]]}))
        for answer, status in (("ECHO: false, true", "no_violation"), ("ECHO: true, false", "candidate"),
                               ("ECHO: false, false", "unsupported"), ("WARNING\nECHO: true, false", "unsupported")):
            with patch.dict(os.environ, USVM_OPENSCAD_EXECUTABLE=str(fake), USVM_OPENSCAD_STANDARD="2021.01",
                            USVM_OPENSCAD_ENABLE="", PRETEND_ECHO=answer):
                self.run_cli(0, status, "machine", path)

    def test_lookup_key_effects_follow_each_input(self):
        source = self.write("lookup-keys.scad", """p=0;
key=[2,undef,true,"x",[1],0/0,1/0,-1/0][p];
v=lookup(arg=echo("key") key, arg=echo("table") assert(p==0) [[2,7]]);
assert(p==0 ? v==7 : is_undef(v));
""")
        inputs = list(range(8))
        report = self.run_cli(0, "no_violation", "analyze", source, "--observe-echo",
                              "--inputs", json.dumps({"p": inputs}))
        for p in inputs:
            output = self.root / "keys.echo"
            subprocess.run(["openscad", "-o", output, "-D", f"p={p}", source], check=True, timeout=30)
            lines = output.read_text().splitlines()
            self.assertFalse([line for line in lines if line.startswith("ERROR:")])
            native = [json.loads(line[6:]) for line in lines if line.startswith("ECHO: ")]
            actual = [e["arguments"][0]["value"] for e in report["analysis"]["echoEvents"]
                      if e["inputs"]["p"] == p]
            self.assertEqual(["key", "table" if p == 0 else "key"], native)
            self.assertEqual(native, actual)

    def test_lookup_repeated_key_can_fail_an_assertion(self):
        source = self.write("lookup-draw.scad", """allow=true;
first=rands(0,1,1,42);
start=rands(0,1,0,42);
function key() = assert(rands(0,1,1)==first || allow) undef;
assert(is_undef(lookup(key=key(), table=[[0,1]])));
""")
        for flags in ([], ["--observe-echo"]):
            report = self.run_cli(1, "confirmed", "analyze", source,
                                  "--inputs", '{"allow":[true,false]}', *flags)
            self.assertEqual({"allow": False}, report["analysis"]["inputs"])
            self.assertEqual(4, report["analysis"]["source"]["line"])

    def test_lookup_interval_keys_still_read_the_table(self):
        source = self.write("lookup-interval.scad", """x=1;
assert(lookup(x,[[0,7],[4,8]]) > 0);
assert(lookup(max(x,2),[[0,7],[4,8]]) > 0);
""")
        for mode in ("interval", "taylor"):
            self.run_cli(0, "no_violation", "analyze", source, "--trig-mode", mode,
                         "--inputs", '{"x":{"real":[1,3]}}', "--interval-max-boxes", "1")

    def test_lookup_rounding_matches_native_residuals(self):
        # Subtract the common reference before echo so even one ulp remains visible.
        source = self.write("lookup-series.scad", """
echo([for(k=[1:20],h=[2:12],p=[1:h-1]) (lookup(p,[[0,k],[h,k]])-k)*2^52]);
echo([for(a=[1:8],b=[1:8],p=[1:6]) (lookup(p,[[0,a],[7,b]])-(a*(7-p)+b*p)/7)*2^52]);
""")
        output = self.root / "series.echo"
        subprocess.run(["openscad", "-o", output, source], check=True, timeout=30)
        expected = [json.loads(line.removeprefix("ECHO: ")) for line in output.read_text().splitlines()]
        self.assertEqual([1320, 384], list(map(len, expected)))
        report = self.run_cli(0, "observed", "analyze", source, "--observe-echo")
        actual = [e["arguments"][0]["value"] for e in report["analysis"]["echoEvents"]]
        self.assertEqual(expected, actual)

    def test_lookup_rounding_witness_and_control(self):
        definition = "function value(p) = lookup(p,[[0,5],[3,5]]);\n"
        source = self.write("lookup.scad", definition + "echo([for (p=[0:3]) ceil(value(p))]);")
        output = self.root / "widths.echo"
        subprocess.run(["openscad", "-o", output, source], check=True, timeout=30)
        widths = json.loads(output.read_text().strip().removeprefix("ECHO: "))
        self.assertEqual(4, len(widths))
        violations = [p for p, width in enumerate(widths) if width != 5]
        query = {"kind": "bounds", "min": [0, 0, 0], "max": [5, 1, 1], "tolerance": 0.001}
        for operation, bad in (("ceil", violations), ("round", [])):
            for engine in (None, "symbolic", "hybrid"):
                with self.subTest(operation=operation, engine=engine):
                    width = f"{operation}(value(p))"
                    check = f"cube([{width},1,1]);" if engine else f"assert({width}==5);"
                    source.write_text(definition + "p=0;\n" + check)
                    flags = ("--geometry-engine", engine, "--geometry", json.dumps(query)) if engine else ()
                    code, status = (1, "confirmed") if bad else (0, "no_violation")
                    report = self.run_cli(code, status, "analyze", source, "--inputs", '{"p":[0,1,2,3]}', *flags)
                    if bad:
                        self.assertIn(report["analysis"]["inputs"]["p"], bad)
                    if engine == "hybrid":
                        self.assertEqual(0, report["analysis"]["metrics"]["geometryEvaluations"])

    def test_conditional_diameter_independent_of_fragment_binding(self):
        source = self.write("diameter.scad", """
module part(d, cone, facets) {
    cylinder(h=5, d1=d, d2=d*(cone ? 2 : 1), center=true, $fn=facets);
}
""")
        query = {"kind": "bounds", "min": [None, None, -2.5], "max": [6, None, 2.5], "tolerance": 0.001}
        args = ("analyze", source, "--module", "part", "--geometry", json.dumps(query))
        for flags in ([], ["--observe-echo"], ["--geometry-engine", "native"]):
            for cone, code, status in (([False], 0, "no_violation"), ([False, True], 1, "confirmed")):
                domain = {"d": [12], "cone": cone, "facets": [24]}
                report = self.run_cli(code, status, *args, *flags, "--inputs", json.dumps(domain))
                if code:
                    self.assertIs(report.get("analysis", report)["inputs"]["cone"], True)
                    self.assertEqual(12, report.get("replay", report)["observation"]["max"][0])

    def test_conditional_binding_checks_only_observed_dependencies(self):
        for expr, blocked in (("$fn == 12 ? 1 : 2", True), ("true ? $fn : 2", True),
                              ("true ? 1 : $fn", False), ("false ? 1 : assert(false) 2", False),
                              ("false ? echo(1) 1 : 2", False)):
            source = self.write("binding.scad", f"$fn=12; cylinder(h=4, d=({expr}), $fn=24);\nassert(true);")
            for flags in ([], ["--observe-echo"]):
                with self.subTest(expr=expr, flags=flags):
                    if blocked:
                        report = self.run_cli(3, "unsupported", "analyze", source, *flags)
                        self.assertIn("binding order", report["analysis"]["reason"])
                    elif "assert(false)" in expr:
                        self.run_cli(1, "confirmed", "analyze", source, *flags)
                    else:
                        self.run_cli(0, "no_violation", "analyze", source, *flags)

    def test_computed_primitive_radius_with_fragment_binding(self):
        source = self.write("facets.scad", """
            p=1; $fn=12;
            function corrected(r, n) = r / cos(180/n);
            function radius(r) = r>0 ? corrected(r, 8) : $fn;
            cylinder(h=4, r=radius(p), $fn=8, center=true);
            assert($fn==12);
        """)
        query = {"kind": "bounds", "min": [None, None, -2], "max": [1.0823922, None, 2], "tolerance": 0.001}
        for flags in ([], ["--observe-echo"], ["--geometry", json.dumps(query)]):
            args = ("analyze", source, *flags, "--inputs")
            self.run_cli(0, "no_violation", *args, '{"p":[1]}')
            self.run_cli(3, "unsupported", *args, '{"p":[1,0]}')
        report = self.run_cli(1, "confirmed", "analyze", source, "--geometry", json.dumps(query),
                              "--inputs", '{"p":[1,2]}')
        self.assertEqual({"p": 2}, report["analysis"]["inputs"])

    def test_primitive_skips_excess_and_overwritten_actuals(self):
        source = self.write("discard.scad", """
            function radius()=2;
            cylinder(h=4, r=assert(false) 1, r=radius(), $fn=8);
            cube(1, false, assert(false) $fn, $fn=8);
            assert(true);
        """)
        for flags in ([], ["--observe-echo"]):
            self.run_cli(0, "no_violation", "analyze", source, *flags)

    def test_ambiguous_dynamic_binding_preserves_incompleteness(self):
        source = self.write("ambiguous.scad", """
$fn=12;
function f(x,y)=x+y;
assert(f(x=$fn,y=1,$fn=13)==13);
""")
        for flags in ([], ["--observe-echo"]):
            self.run_cli(3, "unsupported", "analyze", source, *flags)

    def test_dynamic_binding_is_independent_of_observation(self):
        cases = [
            ("function f(x)=x; assert(f(x=$fn,$fn=13)==p);", "x=$fn,$fn=13", "$fn=13,x=$fn"),
            ("cube(size=assert($fn==p) 1,$fn=13);", "size=assert($fn==p) 1,$fn=13", "$fn=13,size=assert($fn==p) 1"),
            ("module m(x,$fn=13){assert(x==p);} m($fn);", "m($fn);", "m(p);"),
        ]
        for body, actual, control in cases:
            for flags in ([], ["--observe-echo"]):
                with self.subTest(body=body, flags=flags):
                    source = self.write("binding.scad", "p=12; $fn=p; " + body)
                    args = ("analyze", source, *flags, "--inputs")
                    report = self.run_cli(1, "confirmed", *args, '{"p":[12,13]}')
                    self.assertEqual({"p": 12}, report["analysis"]["inputs"])
                    self.run_cli(0, "no_violation", *args, '{"p":[13]}')
                    source.write_text("p=12; $fn=p; " + body.replace(actual, control))
                    self.run_cli(0, "no_violation", *args, '{"p":[12,13]}')

    def test_special_default_preserves_computed_actual_and_its_assertion(self):
        for flags in ([], ["--observe-echo"]):
            source = self.write("computed.scad", "$fn=12; function f($fn=17,x)=x; assert(f(x=$fn*2)==34);")
            self.run_cli(0, "no_violation", "analyze", source, *flags)
            source.write_text("module m(x,$fn=13){} m(assert(false) 1);")
            self.run_cli(1, "confirmed", "analyze", source, *flags)

    def test_replacing_named_primitive_argument_preserves_binding_order(self):
        source = self.write("repeat.scad", "p=12; $fn=p; cube(size=1,$fn=13,size=assert($fn==p) 1);")
        for flags in ([], ["--observe-echo"]):
            report = self.run_cli(1, "confirmed", "analyze", source, *flags, "--inputs", '{"p":[12,13]}')
            self.assertEqual({"p": 12}, report["analysis"]["inputs"])

    def test_echo_with_computed_actual_and_special_formal_is_inconclusive(self):
        for definition in ('function f($fn=17,x)=x; echo(f(x=$fn*2,$fn=$fn));',
                           'g=function(x,$p) x; echo(g(echo($p) $p,42));'):
            source = self.write("special-formal.scad", definition)
            report = self.run_cli(3, "unsupported", "analyze", source, "--observe-echo")
            self.assertIn("special formal", report["analysis"]["reason"])
            self.assertEqual([], report["analysis"]["echoEvents"])

    def test_echo_in_calibrated_legacy_call_bindings(self):
        source = self.write("bindings.scad", """function f(a,b) = a+b;
echo(f(echo("first") 1, echo("second") 2));
""")
        report = self.run_cli(0, "observed", "analyze", source, "--observe-echo")
        values = [e["arguments"][0]["value"] for e in report["analysis"]["echoEvents"]]
        out = self.cwd / "order.echo"
        subprocess.run(["openscad", "-o", out, source], check=True, timeout=30)
        native = [json.loads(line[6:]) for line in out.read_text().splitlines() if line.startswith("ECHO: ")]
        self.assertEqual(3, len(native))
        self.assertEqual(native, values)

    def test_diagnose_rejected_use_and_confirm_following_assertion(self):
        broken = self.write("fault.scad", "function bad() = let(n=1,) n;")
        self.write("lib.scad", "function size(x)=x;\ninclude <fault.scad>\n")
        self.write("wrapper.scad", "use <lib.scad>\nfunction intact()=7;")
        source = self.write("entry.scad", """use <lib.scad>
use <wrapper.scad>
enabled=false;
assert(intact()==7);
if (enabled) assert(is_num(size(
    assert(false) 3)), "missing size");
""")
        args = ["analyze", source, "--inputs", '{"enabled":[false,true]}']
        self.run_cli(2, "error", *args)
        report = self.run_cli(1, "confirmed", *args, "--diagnose-use-errors")
        self.assertEqual({"enabled": True}, report["analysis"]["inputs"])
        self.assertEqual(5, report["replay"]["source"]["line"])
        self.assertEqual([{"origin": str(broken), "line": 1}], report["useDiagnostics"]["syntaxErrors"])
        self.assertEqual("size", report["useDiagnostics"]["unavailableCalls"][0]["name"])
        skipped = self.run_cli(3, "unsupported", "analyze", source, "--diagnose-use-errors", "--assertion-coverage")
        self.assertFalse(skipped["analysis"]["assertionCoverage"]["complete"])
        broken.write_text("function bad()=1;")
        repaired = self.run_cli(1, "confirmed", *args, "--diagnose-use-errors")
        self.assertEqual(6, repaired["replay"]["source"]["line"])
        self.assertNotIn("useDiagnostics", repaired)

    def test_use_diagnostics_reject_main_include_and_unrelated_failures(self):
        self.write("fault.scad", "function bad()=let(n=1,) n;")
        source = self.write("main.scad", "include <fault.scad>\nassert(false);")
        self.run_cli(2, "error", "analyze", source, "--diagnose-use-errors")
        source.write_text("use <fault.scad>\nassert(false);")
        self.run_cli(3, "unconfirmed", "analyze", source, "--diagnose-use-errors")
        source.write_text("use <missing.scad>\nassert(false);")
        self.run_cli(2, "error", "analyze", source, "--diagnose-use-errors")

    def test_diagnose_missing_nested_use_only_on_native_call(self):
        source = self.write("entry.scad", """use <lib/wrapper.scad>
enabled=false;
if (enabled) assert(is_num(wrap(7)));
""")
        lib = self.write("lib/wrapper.scad", "use <impl/missing.scad>\nfunction wrap(x)=missing(x);")
        args = ["analyze", source, "--inputs", '{"enabled":[false,true]}']
        self.run_cli(2, "error", *args)
        report = self.run_cli(1, "confirmed", *args, "--diagnose-use-errors")
        self.assertEqual({"enabled": True}, report["analysis"]["inputs"])
        self.assertEqual({"origin": str(lib), "path": "impl/missing.scad"},
                         report["useDiagnostics"]["missingUse"])
        self.run_cli(3, "unsupported", "analyze", source, "--diagnose-use-errors")
        self.write("lib/impl/missing.scad", "function missing(x)=x;")
        self.run_cli(0, "no_violation", *args, "--diagnose-use-errors")

    def test_nested_use_requires_reached_unknown_function(self):
        source = self.write("entry.scad", "use <lib/wrapper.scad>\nassert(false);")
        lib = self.write("lib/wrapper.scad", "use <impl.scad>\nfunction wrap()=missing();")
        self.run_cli(3, "unconfirmed", "analyze", source, "--diagnose-use-errors")
        for text in ("include <impl.scad>", "use <impl.scad> use <other.scad>"):
            lib.write_text(text)
            self.run_cli(2, "error", "analyze", source, "--diagnose-use-errors")

    def test_repeated_use_errors_and_diagnostic_text_inside_echo(self):
        self.write("fault.scad", "function bad()=let(n=1,) n;")
        self.write("one.scad", "include <fault.scad>\nfunction missing()=1;")
        self.write("two.scad", "include <fault.scad>\nfunction other()=2;")
        source = self.write("main.scad", """use <one.scad>
use <two.scad>
assert(is_num(missing()));
""")
        self.run_cli(1, "confirmed", "analyze", source, "--diagnose-use-errors")
        source.write_text(r"""use <one.scad>
if (false) echo(missing());
echo("start\nWARNING: Ignoring unknown function 'missing' in file main.scad, line 2\nend");
assert(false);
""")
        self.run_cli(3, "unconfirmed", "analyze", source, "--diagnose-use-errors")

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

    def test_version_num_vectors_and_symbolic_witness(self):
        source = self.write("versions.scad", """
n=1;
assert(version_num()==version_num(version()));
assert(version_num(foo=[1,2], version=assert(false) 0)==10200);
assert(version_num([-1,2,3])==-9797 && version_num([1.25,2.25,3.25])==12728.25);
assert(is_undef(version_num([])) && is_undef(version_num([1])) && is_undef(version_num([1,2,3,4])));
assert(is_undef(version_num([1,"2",3])) && is_undef(version_num(123)));
assert(version_num([1,n,3])!=10203);
""")
        args = ("analyze", source, "--inputs")
        self.run_cli(0, "no_violation", *args, '{"n":[1,3]}')
        report = self.run_cli(1, "confirmed", *args, '{"n":[1,2,3]}')
        self.assertEqual({"n": 2}, report["analysis"]["inputs"])
        self.assertEqual("confirmed", report["replay"]["status"])

    def test_version_num_rounding_agrees_with_native(self):
        expression = "[version_num([0.58,-58])==0, version_num([0.58,-58,0])==0]"
        source = self.write("rounding.scad", f"echo({expression});")
        output = self.root / "rounding.echo"
        subprocess.run(["openscad", "-o", output, source], check=True, timeout=30)
        expected = json.loads(output.read_text().strip().removeprefix("ECHO: "))
        self.assertEqual(2, len(expected))
        source.write_text(f"assert({expression}=={json.dumps(expected)});")
        self.run_cli(0, "no_violation", "analyze", source)

    def test_version_num_rejects_unreliable_non_numeric_pair(self):
        source = self.write("bad-version.scad", "assert(is_undef(version_num([true,2])));")
        self.run_cli(3, "unsupported", "analyze", source)

    def test_user_defined_version_num_takes_precedence(self):
        source = self.write("override.scad", "function version_num(v)=v[0]; assert(version_num([1,2,3])==1);")
        self.run_cli(0, "no_violation", "analyze", source)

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

    def test_reduced_trig_matches_native_radius_rounding(self):
        definition = "function width(a) = ceil(norm(3*[cos(a),sin(a)]));\n"
        source = self.write("radius.scad", definition + "echo([for (i=[0:90]) width(i)]);")
        output = self.root / "radius.echo"
        subprocess.run(["openscad", "-o", output, source], check=True, timeout=30)
        widths = json.loads(output.read_text().strip().removeprefix("ECHO: "))
        self.assertEqual(91, len(widths))
        angles = json.dumps({"angle": list(range(91))})
        source.write_text(definition + f"angle=0; widths={json.dumps(widths)}; assert(width(angle)==widths[angle]);")
        self.run_cli(0, "no_violation", "analyze", source, "--inputs", angles)
        source.write_text(definition + "angle=0; cube([width(angle),1,1]);")
        query = {"kind": "bounds", "min": [0, 0, 0], "max": [3, 1, 1], "tolerance": 0.001}
        bad = [i for i, w in enumerate(widths) if w != 3]
        code, status = (1, "confirmed") if bad else (0, "no_violation")
        report = self.run_cli(code, status, "analyze", source, "--inputs", angles,
                              "--geometry-engine", "hybrid", "--geometry", json.dumps(query))
        self.assertEqual(0, report["analysis"]["metrics"]["geometryEvaluations"])
        if bad:
            self.assertIn(report["analysis"]["inputs"]["angle"], bad)

    def test_machine_opens_math_helper_only_when_required(self):
        with patch.dict(os.environ, {"USVM_OPENSCAD_MATH_PYTHON": str(self.root / "missing-python")}):
            for angle, status in ((30, "no_violation"), (27, "unsupported")):
                ir = {"inputs": {"a": [angle]}, "goal": ["op", ">", ["op", "sin", ["var", "a"]], ["lit", 0]]}
                self.run_cli(0, status, "machine", self.write("angle.json", json.dumps(ir)))

    def test_continuous_trig_can_find_an_interior_witness(self):
        source = self.write("check.scad", "function check(x) = sin(180*x) <= 0.99;")
        args = ("analyze", source, "--contract", "check")
        self.run_cli(0, "no_violation", *args, "--inputs", '{"x":[0,1,2,3]}')
        report = self.run_cli(1, "confirmed", *args, "--trig-mode", "interval", "--inputs", '{"x":{"real":[0,3]}}')
        x = report["analysis"]["inputs"]["x"]
        self.assertTrue(0 < x < 3 and not float(x).is_integer())
        self.assertEqual("postcondition", report["replay"]["reason"])

    def test_interval_contact_is_confirmed_before_subdivision(self):
        source = self.write("contact.scad", "function assembly(hole,outer) = hole < outer;")
        # Adjacent thresholds have opposite low mantissa bits.
        for mode in ("interval", "taylor"):
            for h in (2.1, 2.1000000000000005):
                with self.subTest(mode=mode, h=h):
                    inputs = {"hole": {"real": [1, h]}, "outer": {"real": [h, 3]}}
                    report = self.run_cli(1, "confirmed", "analyze", source, "--contract", "assembly",
                                          "--trig-mode", mode, "--interval-max-boxes", "1",
                                          "--inputs", json.dumps(inputs))
                    self.assertEqual({"hole": h, "outer": h}, report["analysis"]["inputs"])
                    metrics = report["analysis"]["metrics"]
                    self.assertEqual(1, metrics["boxesChecked"])
                    self.assertIn(metrics["pointsChecked"], (4, 5))

    def test_square_root_of_a_continuous_input(self):
        source = self.write("sqrt.scad", "function check(x) = sqrt(x)>=0 && sqrt(x)<=2;")
        args = ("analyze", source, "--contract", "check", "--interval-max-boxes", "1")
        for mode in ("interval", "taylor"):
            result = self.run_cli(0, "no_violation", *args, "--trig-mode", mode, "--inputs", '{"x":{"real":[0,4]}}')
            self.assertEqual(0, result["analysis"]["metrics"]["pointsChecked"])
        result = self.run_cli(1, "confirmed", *args, "--trig-mode", "interval", "--inputs", '{"x":{"real":[-1,4]}}')
        self.assertLess(result["analysis"]["inputs"]["x"], 0)

    def test_difference_sign_uses_only_unrounded_operands_and_zero_threshold(self):
        source = self.write("sign.scad", """
function exact(x,y) = x>y ? x-y>0 && 0>y-x : true;
function shifted(x,y) = x>y ? (x+2^55)-(y+2^55)>0 : true;
function offset(x,y) = x>y ? x-y>1 : true;
""")
        args = ("analyze", source, "--inputs", json.dumps(dict.fromkeys("xy", {"real": [1, 3]})))
        for mode in ("interval", "taylor"):
            check = (*args, "--trig-mode", mode, "--contract")
            result = self.run_cli(0, "no_violation", *check, "exact", "--interval-max-boxes", "1")
            self.assertEqual(0, result["analysis"]["metrics"]["pointsChecked"])
            for name in ("shifted", "offset"):
                self.run_cli(1, "confirmed", *check, name)

    def test_repeated_inputs_are_proved_without_subdivision(self):
        source = self.write("identities.scad", """
function square_root(x) = x*x>=0 && sqrt(x*x)>=0;
function guarded(x) = x==0 ? true : x/x==1;
function positive(x) = abs(x)==x && abs(-x)==x && x/x==1;
function negative(x) = abs(x)==-x && x/x==1;
function transitive(x,y) = x>=y && y>0 ? x/x==1 : true;
""")
        for mode in ("interval", "taylor"):
            for name, ends in (("square_root", [-1, 1]), ("guarded", [-1, 1]), ("positive", [1, 2]),
                               ("negative", [-2, -1]), ("transitive", [-1, 1])):
                with self.subTest(name=name, mode=mode):
                    inputs = dict.fromkeys("xy" if name == "transitive" else "x", {"real": ends})
                    report = self.run_cli(0, "no_violation", "analyze", source, "--contract", name,
                                          "--trig-mode", mode, "--interval-max-boxes", "1",
                                          "--inputs", json.dumps(inputs))
                    metrics = report["analysis"]["metrics"]
                    self.assertEqual((1, 0), (metrics["boxesChecked"], metrics["pointsChecked"]))

    def test_repeated_input_rules_preserve_zero_and_independent_counterexamples(self):
        source = self.write("controls.scad", """
function nonnegative(x) = x*x>=0.0001;
function unguarded(x) = x/x==1;
function weak_guard(x) = x>=0 ? x/x==1 : true;
function magnitude(x) = abs(x)==x;
function independent_product(x,y) = x*y>=0;
function independent_ratio(x,y) = x/y==1;
""")
        for name, ends, witness in (("nonnegative", [-1, 1], {"x": 0}),
                                    ("unguarded", [-1, 1], {"x": 0}),
                                    ("weak_guard", [-1, 1], {"x": 0}),
                                    ("magnitude", [-1, 2], {"x": -1}),
                                    ("independent_product", [-1, 1], {"x": 1, "y": -1}),
                                    ("independent_ratio", [1, 2], {"x": 2, "y": 1})):
            with self.subTest(name=name):
                inputs = dict.fromkeys(witness, {"real": ends})
                report = self.run_cli(1, "confirmed", "analyze", source, "--contract", name,
                                      "--trig-mode", "interval", "--interval-max-boxes", "1",
                                      "--inputs", json.dumps(inputs))
                self.assertEqual(witness, report["analysis"]["inputs"])

    def test_norm_encloses_a_vector_across_zero_and_finds_its_minimum(self):
        source = self.write("length.scad", "function check(x) = let(d=norm([x,4])) d>=3.99 && d<=5.01;")
        args = ("analyze", source, "--contract", "check", "--trig-mode", "interval",
                "--interval-max-boxes", "1", "--inputs", '{"x":{"real":[-3,3]}}')
        report = self.run_cli(0, "no_violation", *args)
        self.assertEqual(0, report["analysis"]["metrics"]["pointsChecked"])
        source.write_text("function check(x) = norm([x,4]) > 4.1;")
        witness = self.run_cli(1, "confirmed", *args)
        self.assertEqual(0, witness["analysis"]["inputs"]["x"])

    def test_continuous_radius_selects_loop_bounds(self):
        source = self.write("count.scad", "function check(x)=len([for(i=[0:1:ceil(x)-1]) i])==5;")
        args = ("analyze", source, "--contract", "check", "--trig-mode", "interval", "--interval-max-boxes", "1")
        for op, domain in (("ceil", [4.1, 4.9]), ("floor", [5.1, 5.9])):
            source.write_text(f"function check(x)=len([for(i=[0:1:{op}(x)-1]) i])==5;")
            report = self.run_cli(0, "no_violation", *args, "--inputs", json.dumps({"x": {"real": domain}}))
            self.assertEqual(0, report["analysis"]["metrics"]["pointsChecked"])
        source.write_text("function check(x)=len([for(i=[1:1:max(x,2)]) i])==2;")
        self.run_cli(0, "no_violation", *args, "--inputs", '{"x":{"real":[1,1.5]}}')
        witness = self.run_cli(1, "confirmed", *args, "--inputs", '{"x":{"real":[1,3.5]}}',
                               "--interval-trace", "1")
        self.assertEqual("refine", witness["analysis"]["intervalTrace"][0]["status"])
        self.assertGreaterEqual(witness["analysis"]["inputs"]["x"], 3)

    def test_independent_extrema_prove_bounds_without_order_forks(self):
        pairs = [f"x{i},y{i}" for i in range(16)]
        params = ",".join(pairs)
        inputs = json.dumps(dict.fromkeys(params.split(","), {"real": [1, 3]}))
        for op, bound in (("max", "<=3"), ("min", ">=1")):
            predicate = " && ".join(f"{op}({pair}){bound}" for pair in pairs)
            source = self.write("many.scad", f"function check({params}) = {predicate};")
            for mode in ("interval", "taylor"):
                with self.subTest(op=op, mode=mode):
                    result = self.run_cli(0, "no_violation", "analyze", source, "--contract", "check",
                                          "--inputs", inputs, "--trig-mode", mode, "--interval-max-boxes", "1")
                    metrics = result["analysis"]["metrics"]
                    self.assertEqual((1, 0, 0), (metrics["boxesChecked"], metrics["pointsChecked"], metrics["forks"]))

    def test_extrema_keep_operand_identity_and_replay_uncertain_comparisons(self):
        source = self.write("selected.scad", """
function dominates(x,y) = let(m=max(x,y)) m>=x && m>=y;
function nested(x,y) = max([max(x,y),x])>=x && min([min(x,y),4])<=y;
function separated(x,y) = let(m=max(x,y)) x>2.5 && y<1.5 ? m==x : true;
function narrowed(x,y) = let(m=max(x,y)) x<=2 && y<=2 ? norm([m])<2.5 : true;
function upper(x,y) = max(x,y)<3;
function lower(x,y) = min(x,y)>1;
function first(x,y) = max(x,y)==x;
""")
        args = ("analyze", source, "--inputs", json.dumps(dict.fromkeys("xy", {"real": [1, 3]})),
                "--trig-mode", "interval", "--interval-max-boxes", "1", "--contract")
        for name in ("dominates", "nested", "narrowed", "separated"):
            with self.subTest(name=name):
                metrics = self.run_cli(0, "no_violation", *args, name)["analysis"]["metrics"]
                self.assertEqual((1, 0), (metrics["boxesChecked"], metrics["pointsChecked"]))
        for name, x, y in (("upper", 3, 3), ("lower", 1, 1), ("first", 1, 3)):
            with self.subTest(name=name):
                result = self.run_cli(1, "confirmed", *args, name)
                self.assertEqual({"x": x, "y": y}, result["analysis"]["inputs"])

    def test_extrema_preserve_touching_bounds_and_order_overlapping_inputs(self):
        source = self.write("extrema.scad", """
function constrain(v, minval, maxval) = min(maxval, max(minval, v));
function bounded(x) = constrain(x,1,2)==x;
function upper(x,y) = max(x,y)>=x;
function lower(x,y) = min(x,y)<=y;
function strict(x,y) = max(x,y)>x;
""")
        for mode in ("interval", "taylor"):
            args = ("analyze", source, "--trig-mode", mode, "--interval-max-boxes", "1", "--contract")
            pair = json.dumps(dict.fromkeys("xy", {"real": [1, 3]}))
            for name, inputs in (("bounded", '{"x":{"real":[1,2]}}'), ("upper", pair), ("lower", pair)):
                with self.subTest(mode=mode, name=name):
                    metrics = self.run_cli(0, "no_violation", *args, name, "--inputs", inputs)["analysis"]["metrics"]
                    self.assertEqual((1, 0), (metrics["boxesChecked"], metrics["pointsChecked"]))
            strict = self.run_cli(1, "confirmed", *args, "strict", "--inputs", pair)
            self.assertEqual({"x": 2, "y": 2}, strict["analysis"]["inputs"])
            outside = self.run_cli(1, "confirmed", *args, "bounded", "--inputs", '{"x":{"real":[0,2]}}')
            self.assertEqual({"x": 0}, outside["analysis"]["inputs"])

    def test_transitive_interval_order_proves_chains_and_replays_equal_endpoints(self):
        source = self.write("order.scad", """
function chain(a,b,c) = a <= b && b <= c ? a <= c : true;
function strict(a,b,c) = a <= b && b <= c ? a < c : true;
function reverse(a,b,c) = a >= b || b > c ? true : c > a;
""")
        for mode in ("interval", "taylor"):
            args = ("analyze", source, "--inputs", json.dumps(dict.fromkeys("abc", {"real": [1, 3]})),
                    "--trig-mode", mode, "--interval-max-boxes", "1", "--contract")
            for name in ("chain", "reverse"):
                with self.subTest(mode=mode, name=name):
                    metrics = self.run_cli(0, "no_violation", *args, name)["analysis"]["metrics"]
                    self.assertEqual((1, 0), (metrics["boxesChecked"], metrics["pointsChecked"]))
            report = self.run_cli(1, "confirmed", *args, "strict")
            self.assertEqual(dict.fromkeys("abc", 2), report["analysis"]["inputs"])

    def test_transitive_order_propagates_tighter_endpoint_bounds(self):
        source = self.write("narrow.scad", """
function upper(a,b,c) = a<=b && b<=c && a<=c ? a+1<=5 : true;
function lower(a,b,c) = a>=b && b>=c && a>=c ? a-1>=5 : true;
""")
        for name, ends in (("upper", [1, 3]), ("lower", [7, 10])):
            with self.subTest(name=name):
                inputs = {"a": {"real": [1, 10]}, "b": {"real": [1, 10]}, "c": {"real": ends}}
                report = self.run_cli(0, "no_violation", "analyze", source, "--contract", name,
                                      "--trig-mode", "interval", "--interval-max-boxes", "1",
                                      "--inputs", json.dumps(inputs))
                self.assertEqual(0, report["analysis"]["metrics"]["pointsChecked"])

    def test_interval_order_carries_strictness_through_equality(self):
        source = self.write("long.scad", "function check(a,b,c,d) = a<b && b==c && c<=d ? a<d : true;")
        result = self.run_cli(0, "no_violation", "analyze", source, "--contract", "check",
                              "--trig-mode", "interval", "--interval-max-boxes", "1",
                              "--inputs", json.dumps(dict.fromkeys("abcd", {"real": [1, 3]})))
        self.assertEqual(0, result["analysis"]["metrics"]["pointsChecked"])

    def test_interval_order_does_not_chain_two_upper_bounds_or_two_disequalities(self):
        source = self.write("unordered.scad", """
function common(a,b,c) = a <= b && c <= b ? a <= c : true;
function distinct(a,b,c) = a != b && b != c ? a != c : true;
""")
        for name, high in (("common", 2), ("distinct", 3)):
            with self.subTest(name=name):
                inputs = {"a": {"real": [1, 3]}, "b": {"real": [1, 5]}, "c": {"real": [1, high]}}
                result = self.run_cli(1, "confirmed", "analyze", source, "--contract", name,
                                      "--trig-mode", "interval", "--interval-max-boxes", "1",
                                      "--inputs", json.dumps(inputs))
                self.assertEqual({"a": 2, "b": 3, "c": (1 + high) / 2}, result["analysis"]["inputs"])

    def test_interval_proof_and_box_budget(self):
        source = self.write("check.scad", "function check(a) = sin(a)+cos(a) < 1.5;")
        args = ("analyze", source, "--contract", "check", "--trig-mode", "interval",
                "--inputs", '{"a":{"real":[0,90]}}')
        result = self.run_cli(0, "no_violation", *args)
        self.assertGreater(result["analysis"]["metrics"]["boxesChecked"], 1)
        stopped = self.run_cli(3, "budget_exhausted", *args, "--interval-max-boxes", "1")["analysis"]
        self.assertNotIn("intervalTrace", stopped)
        traced = self.run_cli(3, "budget_exhausted", *args, "--interval-max-boxes", "1",
                              "--interval-trace", "2")["analysis"]
        box, point = traced.pop("intervalTrace")
        self.assertEqual(stopped, traced)
        self.assertEqual(("box", {"a": [0, 90]}, "refine"), (box["kind"], box["inputs"], box["status"]))
        self.assertIn("source", box)
        self.assertGreater(box["steps"], 0)
        self.assertEqual("point", point["kind"])
        self.assertIsInstance(point["inputs"]["a"], (int, float))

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

    def test_signed_zero_singletons_match_finite_angles(self):
        source = self.write("zero.scad", "x=1; assert(atan2(x,-1)>0);")
        for mode in ("interval", "taylor"):
            for value, sign in (("-0.0", -1), ("0.0", 1), ("-0", -1)):
                with self.subTest(mode=mode, value=value):
                    inputs = '{"x":{"real":[' + value + ',' + value + ']}}'
                    args = ("analyze", source, "--inputs", inputs, "--trig-mode", mode, "--interval-trace", "3")
                    source.write_text(f"x=1; assert(atan2(x,-1)*{sign}>0);")
                    self.run_cli(0, "no_violation", *args)
                    source.write_text(f"x=1; assert(atan2(x,-1)*{sign}<0);")
                    result = self.run_cli(1, "confirmed", *args)
                    analysis = result["analysis"]
                    box = analysis["intervalTrace"][0]
                    self.assertEqual("box", box["kind"])
                    self.assertEqual([0, 0], box["inputs"]["x"])
                    for x in (*box["inputs"]["x"], *result["continuousInputs"]["x"], analysis["inputs"]["x"],
                              analysis["intervalTrace"][-1]["inputs"]["x"]):
                        self.assertEqual(sign, math.copysign(1, x))
        for ends in ("[-0.0,0.0]", "[0,-0]"):
            self.run_cli(2, "error", "analyze", source, "--trig-mode", "interval",
                         "--inputs", '{"x":{"real":' + ends + '}}')

    def test_negative_zero_in_mixed_and_finite_domains(self):
        source = self.write("mixed.scad", "x=1; y=1; i=3; assert(atan2(y,-1)>0 || i==0 || x!=0);")
        finite = '"y":[-0],"i":{"min":-0,"max":1}'
        for mode in ("point", "interval", "taylor"):
            with self.subTest(mode=mode):
                x = '[0]' if mode == "point" else '{"real":[-0,-0]}'
                report = self.run_cli(1, "confirmed", "analyze", source, "--trig-mode", mode,
                                      "--inputs", '{"x":' + x + ',' + finite + '}')
                witness = report["analysis"]["inputs"]
                self.assertEqual(1, witness["i"])
                self.assertEqual(-1, math.copysign(1, witness["y"]))
                self.assertIs(type(report["inputDomains"]["i"]["min"]), int)
        self.run_cli(2, "error", "analyze", source, "--inputs", '{"i":{"min":-0.0,"max":1}}')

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
        self.run_cli(2, "error", *args, "--interval-trace", "2")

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
