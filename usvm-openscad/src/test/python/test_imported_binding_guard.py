"""Legacy use calls may compute a special argument independently of its siblings."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from peg_machine import compile_source
from source_pipeline import run_machine


class ImportedBindingGuardTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.source = Path(work.name) / "main.scad"
        self.library = self.source.with_name("lib.scad")
        self.library.write_text("module cap(r) echo([r,$fn,$fa]);")
        env = patch.dict(os.environ, USVM_OPENSCAD_STANDARD="2021.01", USVM_OPENSCAD_EXECUTABLE="openscad",
                         USVM_OPENSCAD_MACHINE=os.environ["USVM_OPENSCAD_TEST_CLI"])
        env.start()
        self.addCleanup(env.stop)

    def analyze(self, body, inputs=None, observe=True):
        self.source.write_text("use <lib.scad>\n$fa=2; function read()=$fa;\n" + body)
        return run_machine(compile_source(self.source, inputs or {}, observe_echo=observe), 60)

    def test_computed_angle_uses_caller_resolution(self):
        result = self.analyze("""
            module peg() { r=.1; cap(r,$fa=360/$fn); }
            peg($fn=4);
            echo($fa);
        """)
        self.assertEqual("no_violation", result["status"], result)
        native = self.source.with_suffix(".echo")
        subprocess.run(["openscad", "-o", native, self.source], check=True, timeout=30)
        expected = [json.loads(line[6:]) for line in native.read_text().splitlines() if line.startswith("ECHO: ")]
        self.assertEqual([[.1, 4, 90], 2], expected)
        self.assertEqual(expected, [event["arguments"][0]["value"] for event in result["echoEvents"]])

    def test_imported_function_keeps_ordinary_globals_lexical(self):
        self.library.write_text("n=5; function cap(r)=[r,n,$fa];")
        safe = self.analyze("n=4; $fn=n; assert(cap(n,$fa=360/$fn)==[4,5,90]);")
        self.assertEqual("no_violation", safe["status"], safe)
        blocked = self.analyze("$fn=4; echo(cap(.1,$fa=360/$fn,$fn=8));")
        self.assertEqual("unsupported", blocked["status"], blocked)
        self.assertIn("Dynamic argument binding order: $fn", blocked["reason"])

    def test_only_reached_sibling_reads_are_ambiguous(self):
        for expr in ("$fa", "read()"):
            body = f"p=0; $fn=4; cap(p==0 ? .1 : {expr},$fa=360/$fn);"
            for observe in (False, True):
                with self.subTest(expr=expr, observe=observe):
                    safe = self.analyze(body, {"p": [0]}, observe)
                    self.assertEqual("no_violation", safe["status"], safe)
                    mixed = self.analyze(body, {"p": [0, 1]}, observe)
                    self.assertEqual("unsupported", mixed["status"], mixed)
                    self.assertIn("Dynamic argument binding order: $fa", mixed["reason"])

    def test_special_globals_formals_and_children_keep_their_guards(self):
        body = "$fn=4; cap(.1,$fa=360/$fn);"
        for declaration, call, reason in (
            ("$fn=8; module cap(r){}", body, "Dynamic argument binding order"),
            ("module cap(r,$fn=8){}", body, "special formal"),
            ("module cap(r){}", "$fn=4; cap(.1,$children=360/$fn);", "Dynamic argument binding order"),
        ):
            with self.subTest(declaration=declaration):
                self.library.write_text(declaration)
                result = self.analyze(call)
                self.assertEqual("unsupported", result["status"], result)
                self.assertIn(reason, result["reason"])
        with self.assertRaisesRegex(ValueError, "Expected domains"):
            self.analyze(body, {"$fn": [4]})

    def test_observable_argument_order_remains_guarded(self):
        result = self.analyze('$fn=4; cap(echo("r") .1, $fa=echo("angle") 360/$fn);')
        self.assertEqual("unsupported", result["status"], result)
        self.assertIn("Echo in arguments with unspecified binding order", result["reason"])
