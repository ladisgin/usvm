"""Binding order and repeated positional heights across the three OpenSCAD profiles."""
import itertools
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from peg_machine import compile_source


class LinearExtrusionTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.source = Path(folder.name) / "model.scad"
        self.standard = "2021.01"
        self.exe = "openscad"

    def analyze(self, source, status, *args):
        self.source.write_text(source)
        proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.source,
                               "--standard", self.standard, "--openscad", self.exe, *args],
                              capture_output=True, text=True, timeout=90)
        code = {"confirmed": 1, "no_violation": 0, "observed": 0, "unsupported": 3}[status]
        self.assertEqual(code, proc.returncode, (source, proc.stdout, proc.stderr))
        report = json.loads(proc.stdout)
        self.assertEqual(status, report["status"], (source, report))
        return report

    def compare_echo(self, source):
        report = self.analyze(source, "observed", "--observe-echo")
        actual = [e["arguments"][0]["value"] for e in report["analysis"]["echoEvents"]]
        trace = self.source.with_suffix(".echo")
        subprocess.run([self.exe, "-o", trace, self.source], check=True, timeout=30)
        expected = [json.loads(line[6:]) for line in trace.read_text().splitlines() if line.startswith("ECHO: ")]
        self.assertEqual(expected, actual)
        return expected

    def check_profile(self):
        # Obtain the profile's actual order independently, including C++ library
        # differences between builds bearing the same 2021.01 version string.
        orders = list(itertools.permutations(("center=false", "height=$fn", "$fn=11")))
        models = ["linear_extrude(" + ",".join(order) + ") square([p,1]);" for order in orders]
        prefix = "$fn=4; p=1;\n"
        trace = self.compare_echo(prefix + "\n".join(m.replace("height=$fn", "height=echo($fn) $fn")
                                                    for m in models))
        self.assertEqual(6, len(trace))
        self.assertTrue(set(trace) <= {4, 11})
        if self.standard != "2021.01":
            self.assertEqual([4] * 6, trace)
        for model, height in zip(models, trace):
            with self.subTest(model=model):
                query = dict(kind="bounds", min=[None]*3, max=[None, None, height], tolerance=0.001)
                self.analyze(prefix + model, "no_violation", "--geometry", json.dumps(query),
                             "--inputs", '{"p":[1,2]}', "--geometry-engine", "hybrid")
        check = prefix + "\n".join(m.replace("height=$fn", "height=assert($fn==4) $fn") for m in models)
        for flags in ((), ("--observe-echo",)):
            report = self.analyze(check, "confirmed" if 11 in trace else "no_violation", *flags)
            if 11 in trace:
                self.assertEqual(2 + trace.index(11), report["replay"]["source"]["line"])
        # Opposite Z constraint, including one-box continuous checks.
        wrong = 11 if trace[0] == 4 else 4
        query = dict(kind="bounds", min=[None]*3, max=[None, None, wrong], tolerance=0.001)
        for mode in ("symbolic", "hybrid", "interval", "taylor"):
            with self.subTest(mode=mode):
                args = ("--geometry-engine", mode, "--inputs", '{"p":[1,2]}')
                if mode in ("interval", "taylor"):
                    args = ("--trig-mode", mode, "--inputs", '{"p":{"real":[1,2]}}', "--interval-max-boxes", "1")
                report = self.analyze(prefix + models[0], "confirmed", "--geometry", json.dumps(query), *args)
                self.assertEqual(trace[0], report["replay"]["observation"]["max"][2])

        legacy = self.standard == "2021.01"
        positional = "p=12; x=p; linear_extrude(assert(x==p) 1){x=13; square();}"
        inputs = ("--inputs", '{"p":[12,13]}')
        for flags in ((), ("--observe-echo",)):
            report = self.analyze(positional, "confirmed" if legacy else "no_violation", *inputs, *flags)
            if legacy:
                self.assertEqual({"p": 12}, report["analysis"]["inputs"])
                self.assertEqual(2, report["analysis"]["metrics"]["assertionChecks"])
            self.analyze(positional.replace("assert", "height=assert"), "no_violation", *inputs, *flags)
        self.assertEqual([12, 13] if legacy else [12], self.compare_echo(positional.replace("assert(x==p)", "echo(x)")))

    def test_legacy(self):
        self.check_profile()

    @unittest.skipUnless(os.environ.get("USVM_TEST_OPENSCAD_RC1"), "Set USVM_TEST_OPENSCAD_RC1")
    def test_rc1(self):
        self.standard, self.exe = "2026.11-RC1", os.environ["USVM_TEST_OPENSCAD_RC1"]
        self.check_profile()

    @unittest.skipUnless(os.environ.get("USVM_TEST_OPENSCAD_DEV"), "Set USVM_TEST_OPENSCAD_DEV")
    def test_dev(self):
        self.standard, self.exe = "2026-dev", os.environ["USVM_TEST_OPENSCAD_DEV"]
        self.check_profile()

    def test_legacy_positional_fallback(self):
        self.assertEqual([12, 18, 12, 19, 13, 12, 17, 17, 5], self.compare_echo("""
x=12;
linear_extrude(echo(x) x,height=7) {x=echo(18) 13; square();}
linear_extrude(echo(x) x,height=undef) {x=echo(19) 13; square();}
linear_extrude(echo(x) x,0,7) {x=13; square();}
linear_extrude(echo(17) 2,$fs=5) echo($fs);
"""))
        self.compare_echo("linear_extrude($fa=3,$fs=$fa,height=1) echo($fs);")
        self.analyze('f="profile.dxf"; linear_extrude(f) assert(false);', "unsupported")

    def test_unverified_legacy_map(self):
        self.source.write_text("linear_extrude(center=false,height=$fn,$fn=11) assert(false);")
        for bad in ('ECHO: "height"\n', 'ECHO: "height"\nECHO: "$fn"\nECHO: "height"\n'):
            with patch("scad_profile._run", return_value=bad):
                program = compile_source(self.source, {})
                self.assertIn("Unverified linear_extrude argument order", json.dumps(program["goal"]))
