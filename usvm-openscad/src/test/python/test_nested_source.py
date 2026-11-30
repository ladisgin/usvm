"""End-to-end scope regressions for declarations inside module blocks."""

import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class NestedDeclarationTest(unittest.TestCase):
    def check(self, program, status):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "scope.scad"
            source.write_text(program)
            run = subprocess.run(
                [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", source],
                capture_output=True,
                text=True,
                timeout=60,
            )
            self.assertEqual(
                status, json.loads(run.stdout)["status"], (run.stdout, run.stderr)
            )

    def test_definition_scope_forward_initializers_and_loop_shadow(self):
        self.check(
            """
a=31;
function f()=-1;
module m(v) {
    early=f(); a=7; later=f();
    function f(b=a)=[a,v,b];
    assert(early==[31,2,31] && later==[7,2,7]);
    for(a=[4]) assert(f()==[7,2,7]);
}
m(2);
""",
            "no_violation",
        )

    def test_recursive_siblings_and_capture_through_another_module(self):
        self.check(
            """
module m(k) {
    function even(n) = n==0 ? k : odd(n-1);
    function odd(n) = n==0 ? -k : even(n-1);
    module inner(k=5) { assert(even(4)==k); }
    inner();
}
m(3);
""",
            "confirmed",
        )

    def test_nested_module_executes_selected_child(self):
        self.check(
            "module m() { module inner() { children(); } inner() assert(false); } m();",
            "confirmed",
        )

    def test_recursive_deferred_children_capture_the_defining_activations(self):
        self.check(
            """
module outer(p) {
    module rec(n) {
        function count() = $children;
        assert(count() == (n == 2 ? 3 : 1));
        if (n > 0) rec(n-1) let($v=$v+n) children(n == 2 ? [2,0,2] : 0);
        else let($v=10) children();
    }
    rec(2) {
        assert(p == 7 && $v == 13) echo("first");
        assert(false);
        assert(p == 7 && $v == 13) echo("third");
    }
}
outer(7);
""",
            "no_violation",
        )

    def test_reentrant_block_restores_outer_slots(self):
        self.check(
            """
module count(n) {
  function local()=n;
  if(n>0) count(n-1);
  assert(local()==n);
}
count(3);
""",
            "no_violation",
        )
