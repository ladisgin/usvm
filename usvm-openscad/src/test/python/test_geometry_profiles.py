"""Path resolution, selected assets and final geometry across native profiles."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


def profiles():
    yield "2021.01", "openscad"
    for standard, key in (("2026.11-RC1", "USVM_TEST_OPENSCAD_RC1"), ("2026-dev", "USVM_TEST_OPENSCAD_DEV")):
        if key in os.environ:
            yield standard, os.environ[key]


def dxf(side):
    points = [(1, 1), (side + 1, 1), (1, side + 1)]
    lines = "".join(f"0\nLINE\n8\nA\n10\n{x}\n20\n{y}\n11\n{u}\n21\n{v}\n"
                    for (x, y), (u, v) in zip(points, points[1:] + points[:1]))
    return "0\nSECTION\n2\nENTITIES\n" + lines + "0\nENDSEC\n0\nEOF\n"


def bounds(hi, lo=(1, 1, 0)):
    return {"kind": "bounds", "min": list(lo), "max": list(hi), "tolerance": .001}


class GeometryProfileTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory(prefix="geometry profiles ")
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.model = self.root / "model.scad"

    def analyze(self, profile, source, query, status="no_violation", inputs=None, engine="symbolic"):
        self.model.write_text(source, encoding="utf-8")
        cmd = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.model,
               "--standard", profile[0], "--openscad", profile[1],
               "--geometry", json.dumps(query), "--geometry-engine", engine,
               "--inputs", json.dumps(inputs or {})]
        proc = subprocess.run(cmd, text=True, capture_output=True, timeout=90)
        self.assertEqual({"no_violation": 0, "confirmed": 1, "unsupported": 3, "inconclusive": 3}[status],
                         proc.returncode, (proc.stdout, proc.stderr))
        result = json.loads(proc.stdout)
        self.assertEqual(status, result["status"], result)
        return result

    def test_import_translation_unit(self):
        for width, folder in ((2, self.root), (4, self.root / "lib"), (6, self.root / "lib/sub")):
            folder.mkdir(exist_ok=True)
            (folder / "part.dxf").write_text(dxf(width))
        (self.root / "lib/top.scad").write_text("include <sub/body.scad>\n")
        (self.root / "lib/sub/body.scad").write_text('module m(){linear_extrude(1)import("part.dxf");}')
        for profile in profiles():
            for directive, legacy in (("include", 3), ("use", 5)):
                source = f"{directive} <lib/top.scad>\nm();"
                end = legacy if profile[0] == "2021.01" else 7
                opposite = 7 if end == legacy else legacy
                with self.subTest(profile=profile[0], directive=directive):
                    self.analyze(profile, source, bounds((end, end, 1)))
                    report = self.analyze(profile, source, bounds((opposite, opposite, 1)), "confirmed")
                    self.assertEqual([end, end, 1], report["replay"]["observation"]["max"])

    def test_fragment_asset_uses_physical_origin_in_modern_profiles(self):
        (self.root / "lib").mkdir()
        (self.root / "lib/operand.scad").write_text('import("part.dxf");')
        (self.root / "lib/part.dxf").write_text(dxf(5))
        (self.root / "part.dxf").write_text(dxf(2))
        for profile in profiles():
            with self.subTest(profile=profile[0]):
                end = 3 if profile[0] == "2021.01" else 6
                source = "linear_extrude(1) include <lib/operand.scad>"
                self.analyze(profile, source, bounds((end, end, 1)))
                report = self.analyze(profile, source, bounds((4, 4, 1)), "confirmed")
                self.assertEqual([end, end, 1], report["replay"]["observation"]["max"])

    def test_split_import_uses_file_that_closes_arguments(self):
        (self.root / "lib").mkdir()
        (self.root / "lib/part.dxf").write_text(dxf(5))
        (self.root / "part.dxf").write_text(dxf(2))
        operand = self.root / "lib/operand.scad"
        for start, middle, tail, modern in (
            ("", 'import(/* ) */', '"part.dxf");', 3),
            ('import("part.dxf", convexity=max(2,3)', ")", ";", 6),
            ('import("part.dxf")', ";", "", 3),
        ):
            operand.write_text(middle)
            source = f"linear_extrude(1) {start}include <lib/operand.scad>{tail}"
            for profile in profiles():
                with self.subTest(profile=profile[0], middle=middle):
                    end = 3 if profile[0] == "2021.01" else modern
                    report = self.analyze(profile, source, bounds((9 - end, 9 - end, 1)), "confirmed")
                    self.assertEqual([end, end, 1], report["replay"]["observation"]["max"])

    def test_split_data_and_measurement_calls(self):
        from test_measurements import DRAWING
        (self.root / "lib").mkdir()
        (self.root / "lib/part.json").write_text('{"v":2}')
        (self.root / "part.json").write_text('{"v":1}')
        (self.root / "part.dxf").write_text(DRAWING)
        (self.root / "lib/part.dxf").write_text(DRAWING.replace("14\n3\n", "14\n0\n"))
        for profile in profiles():
            if profile[0] == "2021.01":
                continue
            for function, arguments, field, root_value, lib_value in (
                ("import", '"part.json"', ".v", 1, 2),
                ("dxf_dim", 'file="part.dxf",name="width"', "", 5, 4),
            ):
                for start, middle, tail, expected in (
                    ("", function + "(", arguments + ");", root_value),
                    (function + "(", arguments + ")", ";", lib_value),
                ):
                    with self.subTest(profile=profile[0], middle=middle):
                        (self.root / "lib/part.scad").write_text(middle)
                        self.model.write_text(f"n={start}include <lib/part.scad>{tail}\nassert(n{field}!={expected});")
                        cmd = [os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.model,
                               "--standard", profile[0], "--openscad", profile[1]]
                        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=90)
                        self.assertEqual(1, proc.returncode, (proc.stdout, proc.stderr))
                        self.assertEqual("confirmed", json.loads(proc.stdout)["status"])

    def test_selected_asset(self):
        for name, size in (("a", 2), ("b", 4)):
            (self.root / (name + ".dxf")).write_text(dxf(size))
        source = 'a=true;linear_extrude(1)import(a?"a.dxf":"b.dxf");'
        for profile in profiles():
            with self.subTest(profile=profile[0]):
                small = bounds((3, 3, 1))
                report = self.analyze(profile, source, small, "confirmed", {"a": [True, False]})
                self.assertIs(report["analysis"]["inputs"]["a"], False)
                self.assertEqual([5, 5, 1], report["replay"]["observation"]["max"])
                missing = source.replace("b.dxf", "absent.dxf")
                self.analyze(profile, missing, small, inputs={"a": [True]})
                self.analyze(profile, missing, small, "unsupported", {"a": [False]})

    def test_import_profile_arguments(self):
        self.model.write_text("cube([2,3,4]);")
        subprocess.run(["openscad", "-o", self.root / "part.stl", self.model],
                       check=True, capture_output=True, timeout=30)
        (self.root / "part.dxf").write_text(dxf(2))
        for profile in profiles():
            with self.subTest(profile=profile[0]):
                expected = bounds((2, 3, 4), (0, 0, 0)) if profile[0] == "2021.01" else (
                    bounds((1, 1.5, 2), (-1, -1.5, -2)))
                self.analyze(profile, 'import("part.stl",center=true);', expected)
                if profile[0] == "2026-dev":
                    # Filtering by the absent layer would remove the shape.
                    self.analyze(profile, 'linear_extrude(1)import("part.dxf",layername="B");', bounds((3, 3, 1)))
                    self.analyze(profile, 'import("part.dxf",layername=assert(false)"B");',
                                 bounds((3, 3, 1)), "confirmed")

    def test_known_warnings_and_unrelated_failure(self):
        cube = bounds((1, 1, 1), (0, 0, 0))
        for profile in profiles():
            with self.subTest(profile=profile[0]):
                for engine in ("symbolic", "native"):
                    self.analyze(profile, 'color("Blue",a=1) cube();', cube, engine=engine)
                    self.analyze(profile, 'translate(["x",2])translate([1,undef])cube();', cube, engine=engine)
                    self.analyze(profile, 'sphere(r=-1,d=2);', {"kind": "nonempty", "dimension": 3}, engine=engine)
                # An accepted warning must not swallow later errors.
                self.analyze(profile, 'color("Blue",a=1) cube();import("missing.stl");', cube,
                             "inconclusive", engine="native")
                self.analyze(profile, 'translate([1,2,undef]) cube();', cube, "inconclusive", engine="native")

    def test_legacy_embedded_origin(self):
        (self.root / "part.dxf").write_text(dxf(2))
        for engine in ("symbolic", "native"):
            self.analyze(("2021.01", "openscad"), 'linear_extrude(file="part.dxf",origin=[2,3]);',
                         bounds((1, 0, 100), (-1, -2, 0)), engine=engine)

    def test_first_root_preorder(self):
        for profile in profiles():
            with self.subTest(profile=profile[0]):
                for engine in ("symbolic", "native"):
                    self.analyze(profile, '!translate([3,0,0])!cube(); !cube(5);',
                                 bounds((4, 1, 1), (3, 0, 0)), engine=engine)
                    self.analyze(profile, 'translate([3,0,0])!cube(); !cube(5);',
                                 bounds((1, 1, 1), (0, 0, 0)), engine=engine)
                report = self.analyze(profile, 'w=1; !cube(w); !cube(1);', bounds((1, 1, 1), (0, 0, 0)),
                                      "confirmed", {"w": [1, 2]})
                self.assertEqual({"w": 2}, report["analysis"]["inputs"])
                report = self.analyze(profile, '!cube(); !assert(false) cube(2);', bounds((1, 1, 1), (0, 0, 0)),
                                      "confirmed")
                self.assertEqual("assertion", report["replay"]["reason"])
