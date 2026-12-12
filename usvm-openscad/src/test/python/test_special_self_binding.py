"""Legacy actuals see the dynamic defaults of the callee."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class SpecialSelfBindingTest(unittest.TestCase):
    def analyze(self, source, status, *flags):
        with tempfile.TemporaryDirectory() as tmp:
            model = Path(tmp) / "section.scad"
            model.write_text(source, encoding="utf-8")
            result = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", model,
                                     "--standard", "2021.01", *flags],
                                    text=True, capture_output=True, timeout=90)
            self.assertEqual({"confirmed": 1, "unsupported": 3, "no_violation": 0}[status],
                             result.returncode, (result.stdout, result.stderr))
            data = json.loads(result.stdout)
            self.assertEqual(status, data["status"], data)
            return data

    def test_section_reads_computed_default_once(self):
        source = """
            $fn=2;
            function section(n,angle,$fn=echo("default") max($fn,5))=[n,angle,$fn];
            module gear(n=16,angles=[0,20]) {
                value=section(n=n,angle=angles[1],$fn=$fn);
                assert(value==[16,20,5]);
                assert($fn==2);
            }
            gear();
        """
        for flags in ([], ["--observe-echo"]):
            data = self.analyze(source, "no_violation", *flags)
            if flags:
                events = data["analysis"]["echoEvents"]
                self.assertEqual(["default"], [e["arguments"][0]["value"] for e in events])
            wrong = source.replace("16,20,5", "16,20,2")
            data = self.analyze(wrong, "confirmed", *flags)
            self.assertEqual("confirmed", data["replay"]["status"])

    def test_unknown_binding_order_remains_unsupported(self):
        prefix = """
            $fn=2;
            function read()=$fn;
            function section(x,$fn=max($fn,5))=[x,$fn];
        """
        for call in ("section(read(),$fn=$fn)", "section($fn,$fn=8)", "section(1,$fn=read())"):
            self.analyze(prefix + "assert(" + call + "==[2,2]);", "unsupported")


if __name__ == "__main__":
    unittest.main()
