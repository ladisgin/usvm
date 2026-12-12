"""The fast paths must produce the same AST and locations as the bundled PEG."""
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from openscad_parser import getOpenSCADParser, strict_commas
from openscad_parser.ast import getASTfromString
from peg_machine import Slice, SourceProject, _literal_table, declarations


class DeclarationParsingTest(unittest.TestCase):
    def test_data_table_matches_peg_with_positions(self):
        entry = '["M1/8, []", [0, -0.0, .95, 17., - 2.5e-3, 3E+4, [[], "µ",],]],\n'
        fragment = "TABLE = [\n" + entry * 6 + "];"
        prefix = "x=1;\n   "
        span = Slice("parts.scad", prefix + fragment, len(prefix), len(prefix + fragment))
        reference, = getASTfromString(fragment, origin=span.origin)
        with patch("openscad_parser.ast.getASTfromString", side_effect=AssertionError):
            node = span.parse()
        self.assertEqual(node, reference)
        number = node.expr.elements[2].elements[1].elements[1]
        pos = span.position(number)
        self.assertEqual((5, 18), (pos["line"], pos["column"]))
        self.assertEqual(span.text[pos["startOffset"]:pos["endOffset"]], "-0.0")
        self.assertEqual(type(number).__name__, "UnaryMinusOp")

    def test_only_literal_vectors_take_the_shortcut(self):
        self.assertIsNone(_literal_table("if=[1,2];", "test.scad"))
        # Strict commas apply to arguments, not to literal vectors.
        with strict_commas():
            vector = 'T=[["a",1,],];'
            self.assertEqual(_literal_table(vector, "t.scad"), getASTfromString(vector, origin="t.scad")[0])
        for item in ("a", "[a:b]", "[for(x=[1]) x]", "1+2", "assert(false) 2", "1e2x",
                     r'"escaped\"quote"', "1/*comment*/", "1 2", "1,,2", "1,", "[1", "1];x=[2"):
            fragment = "T=[" + item + ",3];"
            self.assertIsNone(_literal_table(fragment, "test.scad"), item)
        fragment = "T=[" + "0," * 160 + "assert(false) 9];"
        span = Slice("test.scad", fragment, 0, len(fragment))
        self.assertEqual(span.parse(), getASTfromString(fragment, origin=span.origin)[0])

    def test_number_tokens_follow_the_active_profile(self):
        fragment = "T=[0x10,0xffffffffffffffffffff];"
        for mode in ("2021.01", "2026.11-RC1", "2026-dev"):
            with self.subTest(mode=mode), patch.dict(os.environ, USVM_OPENSCAD_STANDARD=mode):
                fast = _literal_table(fragment, "data.scad")
                if mode == "2021.01":
                    self.assertIsNone(fast)
                else:
                    self.assertEqual(fast, getASTfromString(fragment, origin="data.scad")[0])

    def test_one_grammar_per_project_and_fresh_positions(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "model.scad"
            source.write_text("a=/*one*/ 3;\ninclude <lib.scad>\nc=a+b;")
            (root / "lib.scad").write_text("\n  b=4;")
            with patch("openscad_parser.getOpenSCADParser", wraps=getOpenSCADParser) as build:
                for _ in range(2):
                    project = SourceProject(source, [])
                    for span in project.scope(project.root).globals.values():
                        expected, = getASTfromString(span.text[span.start:span.end], origin=span.origin)
                        self.assertEqual(project.node(span), expected)
                self.assertEqual(build.call_count, 2)

    def test_dialect_and_comma_mode_do_not_leak(self):
        parsers = {}
        span = next(declarations("a=0xF;", "version.scad"))[2]
        for mode in ("2021.01", "2026-dev", "2021.01"):
            with patch.dict(os.environ, USVM_OPENSCAD_STANDARD=mode):
                self.assertEqual(span.parse(parsers), span.parse())
        call = next(declarations("a=f(1,);", "comma.scad"))[2]
        self.assertEqual(call.parse(parsers), call.parse())
        with strict_commas(), self.assertRaisesRegex(ValueError, "PEG"):
            call.parse(parsers)
        self.assertEqual(call.parse(parsers), call.parse())


if __name__ == "__main__":
    unittest.main()
