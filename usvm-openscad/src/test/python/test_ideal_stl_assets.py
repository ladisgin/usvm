"""Computed STL paths through the installed OpenSCAD source CLI."""
from hashlib import sha256
import json
import os
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest


def tetrahedron(reflected=False):
    # Same bounds [0, 4]^3. The two solids occupy x+y+z <= 4 and y+z <= x.
    a, b, c, d = (0, 0, 0), (4, 0, 0), (0, 4, 0), (0, 0, 4)
    faces = [(a, c, b), (a, b, d), (a, d, c), (b, c, d)]
    data = bytearray(80) + struct.pack("<I", len(faces))
    for face in faces:
        if reflected:
            face = [(4 - x, y, z) for x, y, z in reversed(face)]
        data += struct.pack("<12fH", 0, 0, 0, *face[0], *face[1], *face[2], 0)
    return bytes(data)


PROBE = dict(kind="contains_box", min=[.25, .75, .5], max=[.5, 1, .75])
BODY = 'n=1; module part(i){ path=str("face_", i, ".stl"); import(file=path); } part(n);'
YES, NO, UNKNOWN, ERROR = (0, "ideal_satisfied"), (1, "ideal_violated"), (3, "inconclusive"), (2, "error")


class IdealStlAssetsTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.src = self.root / "part.scad"
        self.full = self.root / "face_1.stl"
        self.clear = self.root / "face_2.stl"
        self.full.write_bytes(tetrahedron())
        self.clear.write_bytes(tetrahedron(reflected=True))

    def check(self, body, expected, *assets, inputs=None, engine="ideal-csg", extra=()):
        self.src.write_text(body)
        flags = [arg for asset in assets for arg in ("--stl-asset", asset)]
        proc = subprocess.run([
            os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", self.src, "--inputs", json.dumps(inputs or {}),
            "--standard", "2021.01", "--backend", "CGAL", "--geometry-engine", engine,
            "--geometry", json.dumps(PROBE), *flags, *extra,
        ], capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        self.assertEqual(expected, (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        if expected == ERROR:
            self.assertNotIn("analysis", report)
            return
        a = report["analysis"]
        self.assertEqual(0, a["metrics"]["geometryEvaluations"])
        if expected == UNKNOWN:
            self.assertNotIn("witnessBox", a.get("idealCsg", {}))
        return a

    def selected(self, observation, path):
        asset, = observation["stlAssets"]
        self.assertEqual(sha256(path.read_bytes()).hexdigest() + ".stl", asset["file"])
        self.assertTrue(asset["shellVerified"])
        self.assertGreater(asset["columns"], 0)

    def test_selected_input_changes_the_solid_within_identical_bounds(self):
        for value, expected, selected in ((1, YES, self.full), (2, NO, self.clear)):
            with self.subTest(value=value):
                a = self.check(BODY, expected, self.clear, self.full, inputs={"n": [value]})
                self.assertNotIn("deferredImports", a)
                self.selected(a["idealCsg"], selected)

    def test_use_starts_a_translation_unit_and_include_keeps_the_current_one(self):
        lib = self.root / "lib"
        lib.mkdir()
        local = lib / self.full.name
        local.write_bytes(self.clear.read_bytes())
        (lib / "face.scad").write_text('module face(i){ import(str("face_", i, ".stl")); }')
        for directive, expected, selected in (("use", NO, local), ("include", YES, self.full)):
            with self.subTest(directive=directive):
                body = directive + " <lib/face.scad>\nface(1);"
                a = self.check(body, expected, self.full, local)
                self.selected(a["idealCsg"], selected)

    def test_relative_path_from_library_and_interval_translation(self):
        library = self.root / "nested" / "lib"
        library.mkdir(parents=True)
        (library / "face.scad").write_text('module face(i){ import(str("../../face_", i, ".stl")); }')
        body = "use <nested/lib/face.scad>\nt=0; translate([t,0,0]) face(1);"
        a = self.check(body, YES, self.full, inputs={"t": {"real": [-.1, .1]}},
                       extra=("-I", self.root, "--trig-mode", "interval", "--interval-max-boxes", "1"))
        self.assertEqual(0, a["metrics"]["pointsChecked"])
        self.assertTrue(a["idealCoverage"]["complete"])
        leaf, = a["idealCoverage"]["leaves"]
        self.assertEqual([-.1, .1], leaf["inputs"]["t"])
        self.selected(leaf["idealCsg"], self.full)

    def test_unknown_name_stays_deferred_even_when_file_or_digest_is_available(self):
        digest = sha256(self.full.read_bytes()).hexdigest()
        for body, assets, name in ((BODY, [], self.full.name), (BODY, [self.clear], self.full.name),
                                   ('import(str("' + digest + '", ".stl"));', [self.full], digest + ".stl"),
                                   ('import(str("absent", ".stl"));', [self.full], "absent.stl")):
            with self.subTest(name=name, assets=assets):
                for prefix, status in (("", UNKNOWN), ("cube(2); ", YES)):
                    a = self.check(prefix + body, status, *assets)
                    missing, = a["deferredImports"]
                    self.assertIn(name, missing["reason"])
                    self.assertNotIn("stlAssets", a.get("idealCsg", {}))

    def test_corrupt_cut_cannot_be_skipped_even_when_distant(self):
        # The length matches the facet count but the last face is missing.
        raw = self.full.read_bytes()
        self.full.write_bytes(raw[:84] + raw[84:134] + raw[84:-50])
        cut = 'translate([200,0,0]) import(str("face_", 1, ".stl"));'
        self.check("difference(){ cube(2); " + cut + "}", UNKNOWN, self.full)

    def test_distance_cannot_hide_a_self_intersecting_boolean_operand(self):
        # These two pyramids cross even though the edges are paired, the
        # faces have area, and the total oriented volume is positive.
        base = [(-1, -1, 0), (1, -1, 0), (1, 1, 0), (-1, 1, 0)]
        raw = bytearray(80) + struct.pack("<I", 8)
        for a, b in zip(base, base[1:] + base[:1]):
            for tip, u, v in [((2, 0, -1), a, b), ((0, 0, -2), b, a)]:
                raw += struct.pack("<12fH", 0, 0, 0, *tip, *u, *v, 0)
        self.full.write_bytes(raw)
        part = 'translate([200,0,0]) import(str("face_", 1, ".stl"));'
        for op in ("difference", "intersection"):
            body = op + "(){ cube(2); union(){ " + part + " } }"
            self.check(body, UNKNOWN, self.full, self.clear)

    @unittest.skipUnless(os.name == "posix", "requires a symlink")
    def test_cyclic_asset_reports_an_input_error(self):
        loop = self.root / "loop.stl"
        loop.symlink_to(loop.name)
        self.check(BODY, ERROR, loop)

    def test_asset_option_is_scoped_to_ideal_csg(self):
        for engine in ("symbolic", "hybrid"):
            with self.subTest(engine=engine):
                self.check(BODY, ERROR, self.full, engine=engine)
