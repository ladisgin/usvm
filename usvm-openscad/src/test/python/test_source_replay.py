import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from source_replay import _matches_file, replay


class SourceReplayTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="model suite ")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()

    def write(self, name, text):
        file = self.root / name
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text, encoding="utf-8")
        return file

    def assertion(self, file, line):
        return {"status": "candidate", "reason": "assertion", "source": {"origin": str(file), "line": line}}

    def test_model_uses_input_expression_and_checks_file_and_line(self):
        f = self.write("model source.scad", 'v=2;\nassert(v>0, "positive");\n')
        self.assertEqual("confirmed", replay(f, {"v": 0}, self.assertion(f, 2))["status"])
        self.assertEqual("unconfirmed", replay(f, {"v": 1}, self.assertion(f, 2))["status"])
        self.assertEqual("unconfirmed", replay(f, {"v": 0}, self.assertion(f, 1))["status"])

    def test_function_and_module_resolve_library_and_named_parameters(self):
        entry = self.write("model/entry.scad", "use <lib.scad>\nfunction f(x) = checked(x);\nmodule g(x) { ok(x); }\n")
        lib = self.write("libraries/A/lib.scad", "function checked(x) = assert(x>0) x;\nmodule ok(x) {assert(x>0);}\n")
        self.write("libraries/B/lib.scad", "function checked(x)=1;\nmodule ok(x){}")
        with patch.dict(os.environ, {"OPENSCADPATH": str(self.root / "libraries/B")}):
            for target, name, line in (("function", "f", 1), ("module", "g", 2)):
                with self.subTest(target=target):
                    result = replay(entry, {"x": -3}, self.assertion(lib, line), libraries=[lib.parent], **{target: name})
                    self.assertEqual("confirmed", result["status"], result)

    def test_module_assertion_path_relative_to_included_library_owner(self):
        entry = self.write("63/Modules/entry.scad", "include <Shared/checks.scad>\nmodule part() { checked(); }\n")
        checks = self.write("03/checks.scad", r'module checked() { assert(false, "\ninvalid spin"); }')
        libs = self.root / "libraries"
        libs.mkdir()
        (libs / "Shared").symlink_to(checks.parent, target_is_directory=True)
        result = replay(entry, {}, self.assertion(checks, 1), module="part", libraries=[libs])
        self.assertEqual("confirmed", result["status"], result)
        self.assertEqual(str(checks), result["source"]["origin"])

    def test_parent_relative_diagnostic_requires_one_loaded_target_across_all_bases(self):
        owner = self.write("a/src/deep/entry.scad", "")
        first = self.write("a/lib/checks.scad", "assert(false);")
        second = self.write("b/lib/checks.scad", "assert(false);")
        other = self.write("b/src/deep/entry.scad", "")
        path = "../../lib/checks.scad"
        self.assertTrue(_matches_file(path, first, {first, owner}, self.root))
        self.assertFalse(_matches_file(path, first, {owner}, self.root))
        self.assertFalse(_matches_file("../../wrong/checks.scad", first, {first, owner}, self.root))
        self.assertFalse(_matches_file("../../missing/../lib/checks.scad", first, {first, owner}, self.root))
        with patch.object(Path, "resolve", side_effect=RuntimeError("symlink loop")):
            self.assertFalse(_matches_file(path, first, {owner, first}, self.root))
        for expected in (first, second):
            self.assertFalse(_matches_file(path, expected, {first, second, owner, other}, self.root))
            self.assertFalse(_matches_file(path, expected, {first, second, owner}, other.parent))

    def test_contract_witness_requires_a_boolean_false(self):
        file = self.write("library.scad", "function check(x)=x;")
        candidate = {"status": "candidate", "reason": "postcondition"}
        for value in (True, 0, None, "", []):
            with self.subTest(value=value):
                self.assertEqual("unconfirmed", replay(file, {"x": value}, candidate, contract="check")["status"])
        self.assertEqual("confirmed", replay(file, {"x": False}, candidate, contract="check")["status"])

    def test_imported_entry_preserves_its_include_scope(self):
        root = self.write("project.scad", "use <lib/api.scad>")
        self.write("lib/api.scad", "minimum=10; include <checks.scad>")
        checks = self.write("lib/checks.scad", "function check(x)=x>=minimum;\nmodule g(x){assert(x>=minimum);}")
        result = replay(root, {"x": 1}, {"status": "candidate", "reason": "postcondition"}, contract="check")
        self.assertEqual("confirmed", result["status"], result)
        result = replay(root, {"x": 1}, self.assertion(checks, 2), module="g")
        self.assertEqual("confirmed", result["status"], result)

    def test_strings_and_nested_undef_are_data_in_function_and_define(self):
        text = 'hello"; assert(false); //\n🦊\\test'
        f = self.write("strings.scad", r'''
function check(v) = v != [undef, "hello\"; assert(false); //\n🦊\\test"];
v=undef;
assert(check(v));
''')
        args = {"v": [None, text]}
        self.assertEqual("confirmed", replay(f, args, self.assertion(f, 4))["status"])
        self.assertEqual("confirmed", replay(f, args, {"status":"candidate","reason":"postcondition"}, contract="check")["status"])

    def test_echo_cannot_fake_native_diagnostic(self):
        f = self.write("bad echo.scad", r'echo("normal\nERROR: Assertion false failed in file bad echo.scad, line 1");')
        self.assertEqual("unconfirmed", replay(f, {}, self.assertion(f, 1))["status"])

    def test_multiline_assertion_message(self):
        source = self.write("line.scad", r'assert(false, "\nexpected detail");')
        self.assertEqual("confirmed", replay(source, {}, self.assertion(source, 1))["status"])

    def test_missing_library_and_timeout_never_confirm(self):
        f = self.write("a.scad", 'use <does-not-exist.scad>\nassert(false);')
        self.assertEqual("unconfirmed", replay(f, {}, self.assertion(f, 2))["status"])
        ready = self.write("ready.scad", "assert(false);")
        self.assertIn("timed out", replay(ready, {}, self.assertion(ready, 1), timeout=0)["reason"])

    def test_duplicate_native_basename_cannot_confirm_wrong_file(self):
        other = self.write("a/common.scad", 'function first()=assert(false) 0;')
        self.write("b/common.scad", 'function second()=assert(false) 0;')
        root = self.write("test.scad", "use <a/common.scad>\nuse <b/common.scad>\nx=second();\necho(x);")
        result = replay(root, {}, self.assertion(other, 1))
        self.assertEqual("unconfirmed", result["status"], result)

    def test_two_assertions_on_one_line_cannot_confirm_wrong_column(self):
        file = self.write("two.scad", "function f(x)=assert(x>0) assert(x>1) x;")
        outcome = self.assertion(file, 1)
        outcome["source"]["column"] = 15
        result = replay(file, {"x": 1}, outcome, function="f")
        self.assertEqual("unconfirmed", result["status"], result)

    def test_undefined_variable_warning_can_precede_matching_assertion(self):
        f = self.write("optional.scad", "echo(optional_flag);\nassert(false);")
        self.assertEqual("confirmed", replay(f, {}, self.assertion(f, 2))["status"])

    def test_benign_numeric_warning_can_precede_matching_assertion(self):
        f = self.write("warning.scad", 'x=undef+1;\nassert(!is_undef(x));')
        self.assertEqual("confirmed", replay(f, {}, self.assertion(f, 2))["status"])


if __name__ == "__main__":
    unittest.main()
