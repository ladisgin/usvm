import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class PairAxesTest(unittest.TestCase):
    def test_cli_pairs_function_parameters_under_node_budget(self):
        names = [f"{v}{i}" for v in "xy" for i in range(8)]
        total = "+".join(f"abs(x{i}-y{i})" for i in range(8))
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "pairs.scad"
            source.write_text(f"function check({','.join(names)}) = {total} <= 8;")
            args = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", source, "--contract", "check",
                    "--inputs", json.dumps({key: [0, 1] for key in names}), "--max-nodes", "1000"]
            for flags, code, status in [([], 3, "budget_exhausted"), (["--pair-axes"], 0, "no_violation")]:
                result = subprocess.run(args + flags, capture_output=True, text=True, timeout=60)
                self.assertEqual(code, result.returncode, (result.stdout, result.stderr))
                self.assertEqual(status, json.loads(result.stdout)["status"])
