"""A binary STL is an input to ideal CSG. All checks run before meshing."""
from hashlib import sha256
import json
import os
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest


def annulus():
    """Square tube. Both end faces have a hole through the centre of the AABB."""
    rings = [[(x*r, y*r, z) for x, y in ((-1,-1), (1,-1), (1,1), (-1,1))]
             for r, z in ((3,0), (3,2), (1,2), (1,0))]
    faces = []
    for a, b in zip(rings, rings[1:] + rings[:1]):
        for i in range(4):
            j = (i + 1) % 4
            faces.extend(((a[i], a[j], b[j]), (a[i], b[j], b[i])))
    return bytes(80) + struct.pack("<I", len(faces)) + b"".join(
        struct.pack("<12fH", 0, 0, 0, *a, *b, *c, 0) for a, b, c in faces)


MESH = 'import("tube.stl");'
VOLUME = dict(kind="nonempty", dimension=3)
WALL = dict(kind="contains_box", min=[1.5,-.25,.5], max=[2.5,.25,1.5])
BORE = dict(kind="disjoint_box", min=[-.6,-.6,.5], max=[.6,.6,1.5])
YES, NO, UNKNOWN = (0, "ideal_satisfied"), (1, "ideal_violated"), (3, "inconclusive")


class IdealStlTest(unittest.TestCase):
    def check(self, body, query, expected, *, continuous=False, data=None):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "tube.scad"
            path.write_text("d=0;\n" + body)
            path.with_suffix(".stl").write_bytes(annulus() if data is None else data)
            inputs = {"d": {"real": [-.2, .2]}} if continuous else {}
            flags = ["--trig-mode", "interval", "--interval-max-boxes", "1", "--ideal-resolution", "1"]
            proc = subprocess.run([
                os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", path, "--inputs", json.dumps(inputs),
                "--standard", "2021.01", "--backend", "CGAL", "--geometry-engine", "ideal-csg",
                "--geometry", json.dumps(query), *(flags if continuous else ()),
            ], capture_output=True, text=True, timeout=60)
        result = json.loads(proc.stdout)
        self.assertEqual(expected, (proc.returncode, result["status"]), result)
        self.assertNotIn("replay", result)
        a = result["analysis"]
        self.assertEqual(0, a["metrics"]["geometryEvaluations"])
        if expected == UNKNOWN:
            self.assertNotIn("witnessBox", a.get("idealCsg", {}))
            return a
        if continuous:
            self.assertEqual(0, a["metrics"]["pointsChecked"])
            self.assertTrue(a["idealCoverage"]["complete"])
            leaf, = a["idealCoverage"]["leaves"]
            obs = leaf["idealCsg"]
        else:
            obs = a["idealCsg"]
        asset, = obs["stlAssets"]
        self.assertEqual(sha256(annulus()).hexdigest() + ".stl", asset["file"])
        self.assertEqual(32, asset["triangles"])
        self.assertGreater(obs["stlVisits"], asset["triangles"])
        return obs

    def test_hole_and_material_on_both_sides_of_a_diagonal(self):
        self.check(MESH, WALL, YES)
        self.check(MESH, BORE, YES)
        self.check(MESH, dict(BORE, kind="intersects_box"), NO)
        witness = self.check(MESH, VOLUME, YES)["witnessBox"]
        self.assertTrue(any(witness["min"][i] > 1 or witness["max"][i] < -1 for i in (0, 1)))
        # Shared face diagonal goes through the projected lower corner.
        self.check(MESH, dict(WALL, min=[1.5,1.5,.5], max=[2,2,1]), YES)
        self.check(MESH, dict(WALL, min=[1,-.25,.5]), UNKNOWN)

    def test_transform_and_boolean_roles(self):
        body = "translate([d,0,0]) scale([-1,1,1]) " + MESH
        self.check(body, WALL, YES, continuous=True)
        self.check(body, BORE, YES, continuous=True)
        stock = "cube([8,8,6],center=true);"
        cut = "difference(){" + stock + MESH + "}"
        self.check(cut, WALL, NO)
        self.check(cut, dict(BORE, kind="contains_box"), YES)
        self.check("intersection(){" + stock + MESH + "}", WALL, YES)

    def test_missing_facet_and_corrupt_count_cannot_prove_volume(self):
        data = annulus()
        for raw in (data[:-50], data[:80] + struct.pack("<I", 31) + data[84:-50]):
            self.check(MESH, VOLUME, UNKNOWN, data=raw)
            self.check("difference(){cube(8); translate([200,0,0]) " + MESH + "}", WALL, UNKNOWN, data=raw)
