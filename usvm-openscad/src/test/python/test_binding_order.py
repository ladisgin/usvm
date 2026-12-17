"""Check the 2021 binding map against native output without assuming a particular C++ hash."""
import itertools
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from peg_machine import compile_source
from scad_profile import legacy_binding_orders
from source_pipeline import run_machine


class BindingOrderTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.source = self.root / "bindings.scad"
        env = patch.dict(os.environ, USVM_OPENSCAD_STANDARD="2021.01", USVM_OPENSCAD_EXECUTABLE="openscad",
                         USVM_OPENSCAD_MACHINE=os.environ["USVM_OPENSCAD_TEST_CLI"])
        env.start()
        self.addCleanup(env.stop)

    def compare(self, text):
        self.source.write_text(text)
        native = self.root / "native.echo"
        subprocess.run(["openscad", "-o", native, self.source], check=True, timeout=30)
        lines = native.read_text().splitlines()
        self.assertFalse([s for s in lines if s.startswith("ERROR:")])
        expected = [json.loads(s[6:]) for s in lines if s.startswith("ECHO: ")]
        self.assertTrue(expected)
        result = run_machine(compile_source(self.source, {}, observe_echo=True), 60)
        self.assertEqual("no_violation", result["status"], result)
        values = [event["arguments"][0]["value"] for event in result["echoEvents"]]
        self.assertEqual(expected, values)

    def test_permutations_of_four_labels(self):
        source = ['function f(a,b,c,d)=[a,b,c,d];',
                  'g=function(a,b,c,d)[a,b,c,d];',
                  'module m(a,b,c,d) echo([a,b,c,d]);']
        for labels in itertools.permutations("abcd"):
            args = ",".join(f'{label}=echo("{label}") {i}' for i, label in enumerate(labels))
            source.append(f'echo(f({args})); echo(g({args})); m({args});')
        self.compare("\n".join(source))

    def test_default_effects_and_overwritten_parameters(self):
        self.compare("""
            function f(a=echo("da") 0,b=echo("db") 1)=a+b;
            g=function(a=echo("da") 0,b=echo("db") 1) a+b;
            echo(f(echo("old") 2,b=echo("b") 3,a=echo("a") 4));
            echo(g(echo("old") 2,b=echo("b") 3,a=echo("a") 4));
            echo(f(echo("a") 7));
            echo(g(echo("a") 7));
        """)

    def test_nested_unsupported_order_stays_guarded(self):
        self.source.write_text("""
            function f(a,b)=a+b;
            function g(x,y)=x+y;
            assert(f(g(rands(0,1,1,1)[0], rands(0,1,1,2)[0]), rands(0,1,1,3)[0]) > 0);
        """)
        with patch("scad_profile.legacy_binding_orders", return_value={"a,b": ["b","a"]}):
            result = run_machine(compile_source(self.source, {}), 60)
        self.assertEqual("unsupported", result["status"], result)
        self.assertIn("binding order", result["reason"])

    def test_bad_probes_keep_the_guard(self):
        for output in ("", "ECHO: 0, 0\nECHO: 0, 0", "ECHO: 0, 2\nECHO: 0, 1", "WARNING: unexpected"):
            with self.subTest(output=output), patch("scad_profile._run", return_value=output):
                self.assertEqual({}, legacy_binding_orders({("x","y")}))
        with patch("scad_profile._run") as run:
            self.assertEqual({}, legacy_binding_orders({("x", "bad)"), ("x", "$a")}))
            run.assert_not_called()
