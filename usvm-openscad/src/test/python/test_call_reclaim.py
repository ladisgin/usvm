"""Call reclamation must preserve finite observations and live handles."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class CallReclaimTest(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory(prefix="call reclaim ")
        self.addCleanup(workspace.cleanup)
        self.source = Path(workspace.name) / "probe.scad"

    def analyze(self, code, status, *flags, inputs='{"base":[7]}', echo=True):
        observe = ["--observe-echo"] if echo else []
        proc = subprocess.run(
            [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.source,
             "--inputs", inputs, *observe, *flags],
            capture_output=True, text=True, timeout=90,
        )
        self.assertEqual(proc.returncode, code, (proc.stdout, proc.stderr))
        report = json.loads(proc.stdout)
        self.assertEqual(report["status"], status, report)
        return report

    def compare_finite(self, inputs, *flags, status="observed"):
        reference = self.analyze(0, status, *flags, inputs=inputs)["analysis"]
        actual = self.analyze(0, status, *flags, "--reclaim-call-nodes", inputs=inputs)["analysis"]
        nodes = {"diagramNodes", "peakDiagramNodes", "reclaimedNodes"}

        def observations(result):
            metrics = {k: v for k, v in result["metrics"].items() if k not in nodes}
            # JSON distinguishes booleans from numbers even inside nested echo values.
            return json.dumps(dict(result, metrics=metrics), sort_keys=True)

        self.assertEqual(observations(actual), observations(reference))
        return actual

    def test_reclaims_numeric_and_boolean_call_temporaries(self):
        self.source.write_text("""
base=0;
function top(n)=max([for(i=[0:511]) n*1000+i]);
function valid(n)=min([for(i=[0:511]) n*1000-i])==n*1000-511;
echo([for(j=[0:15]) [top(base+j), valid(base+j)]]);
""")
        tight = ("--max-nodes", "3000")
        exhausted = self.analyze(3, "budget_exhausted", *tight)
        self.assertIn("3000 nodes", exhausted["analysis"]["reason"])
        reference = self.analyze(0, "observed", "--max-nodes", "100000")["analysis"]
        actual = self.analyze(0, "observed", *tight, "--reclaim-call-nodes")["analysis"]
        self.assertEqual(actual["echoEvents"], reference["echoEvents"])
        self.assertEqual(actual["echoEvents"][0]["arguments"][0]["value"],
                         [[n * 1000 + 511, True] for n in range(7, 23)])
        metrics = actual["metrics"]
        self.assertEqual(metrics["steps"], reference["metrics"]["steps"])
        self.assertGreater(metrics["reclaimedNodes"], 3000)
        self.assertLessEqual(metrics["peakDiagramNodes"], 3000)
        self.assertGreaterEqual(metrics["peakDiagramNodes"], metrics["diagramNodes"])

    def test_returned_closures_keep_their_own_captured_values(self):
        self.source.write_text("""
base=0;
function make(n)=let(v=max([for(i=[0:511]) n*1000+i])) function(x) v+x;
function noise(n)=min([for(i=[0:511]) n*2000-i]);
function exercise(n)=let(a=make(n), b=[make(n+1)], z=noise(n)) [a(1),b[0](2),z,a(3)];
echo(exercise(base));
""")
        actual = self.analyze(0, "observed", "--reclaim-call-nodes")["analysis"]
        self.assertEqual(actual["echoEvents"][0]["arguments"][0]["value"], [7512, 8513, 13489, 7514])
        self.assertGreater(actual["metrics"]["reclaimedNodes"], 0)

    def test_matrix_return_releases_local_values(self):
        self.source.write_text("""
base=0;
function matrix(n)=let(v=max([for(i=[0:127]) n*1000+i]))
    [[v, true, "left", undef], [n, false, "right", v+1]];
echo(matrix(base));
""")
        reference = self.analyze(0, "observed")["analysis"]
        actual = self.analyze(0, "observed", "--reclaim-call-nodes")["analysis"]
        self.assertEqual(actual["echoEvents"], reference["echoEvents"])
        value = actual["echoEvents"][0]["arguments"][0]["value"]
        self.assertEqual(value, [[7127, True, "left", None], [7, False, "right", 7128]])
        self.assertIs(value[0][1], True)
        self.assertIs(value[1][1], False)
        self.assertGreater(actual["metrics"]["reclaimedNodes"], 128)
        self.assertLess(actual["metrics"]["diagramNodes"], reference["metrics"]["diagramNodes"])

    def test_nested_closures_survive_return_and_iteration(self):
        self.source.write_text("""
base=0;
function make(n)=let(v=max([for(i=[0:63]) n*1000+i])) [[n, [function(x) v+x]]];
function exercise(n)=let(
    a=[for(j=[0:1]) let(t=max([for(i=[0:31]) n*100+j+i])) make(t)],
    f=a[0][0][1][0], g=a[1][0][1][0],
    noise=max([for(i=[0:255]) n*2000+i])
) [f(1),g(2),noise,f(3)];
echo(exercise(base));
""")
        for bases in ([7], [7, 8]):
            with self.subTest(bases=bases):
                actual = self.compare_finite(json.dumps({"base": bases}))
                self.assertEqual([event["arguments"][0]["value"] for event in actual["echoEvents"]], [
                    [n * 100000 + 31064, n * 100000 + 32065, n * 2000 + 255, n * 100000 + 31066]
                    for n in bases])

    def test_comprehension_reclaims_each_let_without_user_calls(self):
        self.source.write_text("""
base=0;
echo([for(j=[0:31]) let(xs=[for(i=[0:127]) (base+j)*1000+i]) [min(xs),max(xs)]]);
""")
        tight = ("--max-nodes", "1500")
        exhausted = self.analyze(3, "budget_exhausted", *tight)
        self.assertIn("1500 nodes", exhausted["analysis"]["reason"])
        reference = self.analyze(0, "observed")["analysis"]
        actual = self.analyze(0, "observed", *tight, "--reclaim-call-nodes")["analysis"]
        self.assertEqual(actual["echoEvents"], reference["echoEvents"])
        self.assertEqual(actual["echoEvents"][0]["arguments"][0]["value"],
                         [[n * 1000, n * 1000 + 127] for n in range(7, 39)])
        self.assertEqual(actual["metrics"]["steps"], reference["metrics"]["steps"])
        self.assertGreater(actual["metrics"]["reclaimedNodes"], 1500)
        self.assertLessEqual(actual["metrics"]["peakDiagramNodes"], 1500)

    def test_cached_tail_default_allows_later_call_and_loop_reclamation(self):
        # The first call leaves the handle for 731 in the tail-site cache,
        # but returns 732. Later calls and iterations must preserve this
        # cached handle while releasing their own unrelated temporaries.
        prefix = """
base=0; n=2;
function cached(n,d=max([for(i=[0:31]) n*100+i]))=n==0 ? d+1 : cached(0);
function heavy(x)=max([for(i=[0:127]) x*1000+i]);
"""
        calls = "[" + ",".join(f"heavy(base+{i})" for i in range(32)) + "]"
        loop = "[for(j=[0:31]) let(xs=[for(i=[0:127]) (base+j)*1000+i]) max(xs)]"
        for first, expr in (("cached(base)", calls), ("[for(k=[0]) cached(base+k)][0]", loop)):
            with self.subTest(expr=expr):
                self.source.write_text(prefix + f"echo({first});\necho({expr});\necho(cached(base+3));\n")
                reference = self.analyze(0, "observed")["analysis"]
                actual = self.analyze(0, "observed", "--max-nodes", "1500", "--reclaim-call-nodes")["analysis"]
                self.assertEqual(actual["echoEvents"], reference["echoEvents"])
                self.assertEqual([e["arguments"][0]["value"] for e in actual["echoEvents"]],
                                 [732, [n * 1000 + 127 for n in range(7, 39)], 732])
                metrics = actual["metrics"]
                self.assertEqual(metrics["steps"], reference["metrics"]["steps"])
                self.assertGreater(reference["metrics"]["diagramNodes"], 1500)
                self.assertGreater(metrics["reclaimedNodes"], 1500)
                self.assertLessEqual(metrics["peakDiagramNodes"], 1500)

    def test_legacy_tail_rewrites_remain_visible_to_cached_closure(self):
        # Tail calls rewrite x in place. The closure sees the final value
        # even after another call reuses unrelated temporary handles.
        self.source.write_text("""
base=0; x=90;
function capture(n,x=10,hold=function() x)=n==0 ? hold : capture(n-1,x+n);
saved=capture(base);
echo(saved());
function noise(n)=max([for(i=[0:127]) n*1000+i]);
echo([for(i=[1:4]) noise(base+i)]);
echo(saved());
""")
        reference = self.analyze(0, "observed")["analysis"]
        actual = self.analyze(0, "observed", "--reclaim-call-nodes")["analysis"]
        self.assertEqual(actual["echoEvents"], reference["echoEvents"])
        self.assertEqual([e["arguments"][0]["value"] for e in actual["echoEvents"]],
                         [38, [8127, 9127, 10127, 11127], 38])
        self.assertGreater(actual["metrics"]["reclaimedNodes"], 0)

    def test_multi_axis_call_and_iteration_results_under_node_limit(self):
        self.source.write_text("""
base=0; width=0;
function bounds(n,k)=let(xs=[for(i=[0:63]) n*1000+k*100+i]) [[min(xs),max(xs)],[n,true,undef]];
echo([for(j=[0:15]) bounds(base+10*j,width)]);
""")
        inputs = '{"base":[7,8,7],"width":[3,4]}'
        tight = ("--max-nodes", "3000")
        exhausted = self.analyze(3, "budget_exhausted", *tight, inputs=inputs)
        self.assertIn("3000 nodes", exhausted["analysis"]["reason"])
        full = self.compare_finite(inputs)
        actual = self.analyze(0, "observed", *tight, "--reclaim-call-nodes", inputs=inputs)["analysis"]
        self.assertEqual(json.dumps(actual, sort_keys=True), json.dumps(full, sort_keys=True))
        self.assertCountEqual([e["choices"] for e in actual["echoEvents"]],
                              [[i, j] for i in range(3) for j in range(2)])
        for event in actual["echoEvents"]:
            base, width = event["inputs"]["base"], event["inputs"]["width"]
            self.assertEqual(event["arguments"][0]["value"], [
                [[n * 1000 + width * 100, n * 1000 + width * 100 + 63], [n, True, None]]
                for n in range(base, base + 160, 10)])
        metrics = actual["metrics"]
        self.assertEqual(metrics["completedModels"], 6)
        self.assertEqual(metrics["forks"], 0)
        self.assertGreater(metrics["reclaimedNodes"], 3000)
        self.assertLessEqual(metrics["peakDiagramNodes"], 3000)

    def test_split_keeps_values_needed_by_suspended_sibling(self):
        # Both masks predate the call. The true branch still needs v when the
        # false branch returns and starts allocating unrelated temporaries.
        self.source.write_text("""
base=0; a=base<2; b=base>=2;
function split(n)=let(v=[for(i=[0:31]) n*1000+i]) a ? max(v) : b;
function noise(n)=min([for(i=[0:127]) n*2000-i]);
echo(split(base));
echo(noise(base));
""")
        actual = self.compare_finite('{"base":[0,1,2,3]}')
        self.assertEqual(actual["metrics"]["forks"], 1)
        self.assertGreater(actual["metrics"]["reclaimedNodes"], 0)
        for n in range(4):
            self.assertEqual([e["arguments"][0]["value"] for e in actual["echoEvents"]
                              if e["inputs"]["base"] == n], [n * 1000 + 31 if n < 2 else True, n * 2000 - 127])

    def test_coverage_keeps_union_of_guards_from_separate_calls(self):
        self.source.write_text("""
base=0;
function checked(n)=let(xs=[for(i=[0:63]) n*1000+i]) assert(max(xs)>0) true;
echo(base<2 ? (base==0 ? checked(base) : true) : (base==2 ? checked(base) : true));
""")
        actual = self.compare_finite('{"base":[0,1,2,3]}', "--assertion-coverage", status="no_violation")
        coverage = actual["assertionCoverage"]
        self.assertTrue(coverage["complete"])
        self.assertEqual([site["reachedModels"] for site in coverage["sites"]], [2])

    def test_seeded_random_position_survives_return_and_later_reclamation(self):
        self.source.write_text("""
base=0;
function seed(n)=let(first=rands(0,1,2,n)) max([for(i=[0:31]) n*1000+i]);
function noise(n)=min([for(i=[0:63]) n*2000-i]);
echo(seed(base));
echo(noise(base));
echo(rands(0,1,1)[0]);
echo(rands(0,1,3,base)[2]);
""")
        actual = self.compare_finite('{"base":[7,8]}')
        self.assertGreater(actual["metrics"]["reclaimedNodes"], 0)
        for n in (7, 8):
            values = [e["arguments"][0]["value"] for e in actual["echoEvents"] if e["inputs"]["base"] == n]
            self.assertEqual(values[2], values[3])

    def test_rejects_continuous_or_native_execution(self):
        self.source.write_text("base=0; assert(base>0); cube(base);")
        for inputs, flags in (
            ('{"base":{"real":[1,2]}}', ("--trig-mode", "interval")),
            ('{"base":[7]}', ("--geometry-engine", "native", "--geometry", '{"kind":"nonempty","dimension":3}')),
        ):
            with self.subTest(flags=flags):
                report = self.analyze(2, "error", *flags, "--reclaim-call-nodes", inputs=inputs, echo=False)
                self.assertIn("--reclaim-call-nodes", report["reason"])
