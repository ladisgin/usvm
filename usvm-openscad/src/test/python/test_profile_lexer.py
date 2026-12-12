"""Versioned source tokens with the installed PEG, compiler and native replay."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from openscad_parser.tokens_2021 import is_identifier
from peg_machine import declarations, read_source
from source_pipeline import slider_domains


class TokenTest(unittest.TestCase):
    def test_hex_maximal_munch_and_numeric_rounding(self):
        text = "a=0xFF; b=0x1ffz; c=0x20000000000001; d=0x10000000000000000; e=1e+2;"
        for standard in ("2021.01", "2026.11-RC1", "2026-dev", "2021.01"):
            with self.subTest(standard=standard), patch.dict(os.environ, USVM_OPENSCAD_STANDARD=standard):
                a, b, c, d, e = [span.parse().expr for _, _, span in declarations(text, "test.scad")]
                self.assertEqual("0x1ffz", b.name)
                self.assertEqual(100, e.val)
                self.assertTrue(is_identifier("0x"))
                self.assertTrue(is_identifier("0XFF"))
                self.assertEqual(standard == "2021.01", is_identifier("0xFF"))
                if standard == "2021.01":
                    self.assertEqual("0xFF", a.name)
                else:
                    self.assertEqual((255, 2**53, 2**64), (a.val, c.val, d.val))

    def test_nfc_names_preserve_raw_offsets_strings_and_paths(self):
        text = '\ufeffinclude <ho\u0308he.scad>\nho\u0308he=0x10;\u00a0assert(höhe=="ho\u0308he");'
        with patch.dict(os.environ, USVM_OPENSCAD_STANDARD="2026-dev"):
            include, assignment, statement = declarations(text, "test.scad", statements=True)
            self.assertEqual("ho\u0308he.scad", include[1])
            self.assertEqual("höhe", assignment[1])
            self.assertEqual("höhe", assignment[2].parse().name.name)
            span = statement[2]
            pos = span.position(span.parse())
            self.assertEqual(text.index("assert"), pos["startOffset"])
            self.assertEqual(len(text), pos["endOffset"])
            self.assertEqual(text.splitlines()[1].index("assert") + 1, pos["column"])
            literal = next(declarations('s="ho\u0308he";', "test.scad"))[2].parse()
            self.assertEqual("ho\u0308he", literal.expr.val)

    def test_identifier_profile_and_slider(self):
        with patch.dict(os.environ, USVM_OPENSCAD_STANDARD="2026-dev"):
            for name in ("Ω", "Ω", "π", "尺寸", "3dpart", "$толщина", "ho\u0308he"):
                self.assertTrue(is_identifier(name), name)
            for name in ("µm", "🚲", "a;b", "42", "0xA", "1α", "\u0301a", "x\u200b"):
                self.assertFalse(is_identifier(name), name)
            # The decomposed combining mark must not split off the keyword true.
            node = next(declarations("x=true\u0301;", "test.scad"))[2].parse()
            self.assertEqual("trué", node.expr.name)
            with tempfile.TemporaryDirectory() as tmp:
                source = Path(tmp) / "input.scad"
                source.write_text("ho\u0308he=0xA; // [8:2:12]\n", encoding="utf-8")
                self.assertEqual({"höhe": {"min": 8, "max": 12, "step": 2}}, slider_domains(source))
        with patch.dict(os.environ, USVM_OPENSCAD_STANDARD="2021.01"):
            self.assertFalse(is_identifier("π"))

    def test_legacy_empty_positions(self):
        source = 'function f(,a,,b,,)=a+b; x=[1,/*c*/,2,,]; y=f(,1,,2); z=[,,]; s="(,,)";'
        with patch.dict(os.environ, USVM_OPENSCAD_STANDARD="2021.01"):
            f, x, y, z, string = [span.parse() for _, _, span in declarations(source, "old.scad")]
            self.assertEqual(2, len(f.parameters))
            self.assertEqual(2, len(x.expr.elements))
            self.assertEqual(2, len(y.expr.arguments))
            self.assertEqual([], z.expr.elements)
            self.assertEqual("(,,)", string.expr.val)
            self.assertEqual(2, x.expr.elements[1].val)
            self.assertEqual(source.index("2") - source.index("x="), x.expr.elements[1].position.start_offset)
        with patch.dict(os.environ, USVM_OPENSCAD_STANDARD="2026-dev"):
            with self.assertRaises(ValueError):
                next(declarations("x=[1,,2];", "new.scad"))[2].parse()

    def test_deep_singleton_vectors_preserve_positions(self):
        text = "x=" + "[\n" * 144 + "a" + "]" * 144 + ";"
        expr = next(declarations(text, "deep.scad"))[2].parse().expr
        for i in range(144):
            self.assertEqual(2 * (i + 1), expr.position.start_offset)
            self.assertEqual(i + 1, expr.position.line)
            expr, = expr.elements
        self.assertEqual("a", expr.name)
        deeper = "x=" + "[" * 257 + "a" + "]" * 257 + ";"
        with self.assertRaisesRegex(ValueError, "256 levels"):
            next(declarations(deeper, "deep.scad"))[2].parse()

    def test_nbsp_and_invalid_bytes(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "input.scad"
            for space in (b"\xc2\xa0", b"\xa0"):
                source.write_bytes(space.join([b"x", b"=", b"1;"]))
                span = next(declarations(read_source(source), str(source)))[2]
                self.assertEqual(1, span.parse().expr.val)
            for data in (b'echo("\xa0");', b'echo("\xff");'):
                source.write_bytes(data)
                with self.assertRaises(UnicodeDecodeError):
                    read_source(source)


class NativeTokenTest(unittest.TestCase):
    def exercise(self, standard, executable):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "lib.scad").write_text(
                'function fläche(höhe)=höhe<0x10;\nmodule κύβος(ширина){assert(ширина<0x10);}',
                encoding="utf-8")
            (root / "inc.scad").write_text("ho\u0308he\u00a0=\u00a00x0F;\n", encoding="utf-8")
            source = root / "main.scad"
            text = 'use <lib.scad>\ninclude <inc.scad>\n$厚み=1; assert(fläche(höhe));\n'
            source.write_text(text, encoding="utf-8")

            def run(cmd, status, code, *args):
                proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], cmd, source, "--standard",
                                       standard, "--openscad", executable, *args],
                                      capture_output=True, text=True, timeout=90)
                self.assertEqual(code, proc.returncode, (proc.stdout, proc.stderr))
                report = json.loads(proc.stdout)
                self.assertEqual(status, report["status"], report)
                return report

            report = run("inspect", "inspected", 0)
            self.assertEqual("fläche", report["functions"][0]["name"])
            self.assertEqual("κύβος", report["modules"][0]["name"])
            run("analyze", "no_violation", 0)
            for target, key in (([], "ho\u0308he"), (["--contract", "fla\u0308che"], "ho\u0308he"),
                                (["--module", "κύβος"], "ширина")):
                report = run("analyze", "confirmed", 1, *target, "--inputs", json.dumps({key: [15, 16]}))
                self.assertEqual({"ширина" if key == "ширина" else "höhe": 16}, report["analysis"]["inputs"])
                self.assertEqual("confirmed", report["replay"]["status"])
                if not target:
                    self.assertEqual(text.index("assert"), report["analysis"]["source"]["startOffset"])
            report = run("analyze", "error", 2, "--inputs", '{"höhe":[1],"ho\u0308he":[2]}')
            self.assertIn("Duplicate", report["reason"])

    @unittest.skipUnless(os.environ.get("USVM_TEST_OPENSCAD_RC1"), "Set USVM_TEST_OPENSCAD_RC1")
    def test_rc1(self):
        self.exercise("2026.11-RC1", os.environ["USVM_TEST_OPENSCAD_RC1"])

    @unittest.skipUnless(os.environ.get("USVM_TEST_OPENSCAD_DEV"), "Set USVM_TEST_OPENSCAD_DEV")
    def test_dev(self):
        self.exercise("2026-dev", os.environ["USVM_TEST_OPENSCAD_DEV"])
