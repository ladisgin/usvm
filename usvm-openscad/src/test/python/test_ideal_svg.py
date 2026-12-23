"""Ideal spatial properties of an embedded closed SVG and its straight extrusion."""
import json
from hashlib import sha256
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


RECT = "M1 2 L9 2 9 8 1 8z"
NOTCH = "M1 2 L9 2 9 8 1 8 1 6 7 6 7 4 1 4z"
BODY = 'linear_extrude(height=2) import("part.svg",center=true);'
BOX = dict(kind="contains_box", min=[-3.8,.1,.4], max=[-3.5,.2,.6])
MATERIAL = dict(kind="nonempty", dimension=3)
YES, NO, UNKNOWN = (0, "ideal_satisfied"), (1, "ideal_violated"), (3, "inconclusive")


class IdealSvgTest(unittest.TestCase):
    def check(self, expected, path=RECT, body=BODY, query=BOX, *, options="", flags=(), continuous=False,
              assets=None):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "part.scad"
            source.write_text("t=1;\n" + body)
            source.with_suffix(".svg").write_text(
                f'<svg xmlns="http://www.w3.org/2000/svg" width="20mm" height="12mm" {options}>'
                f'<path d="{path}" fill="none" stroke="#000" stroke-width=".1"/></svg>')
            for name, content in (assets or {}).items():
                source.with_name(name).write_bytes(content)
            inputs = {"t": {"real": [.5, 2]}} if continuous else {}
            if continuous:
                flags = (*flags, "--trig-mode", "interval", "--interval-max-boxes", "1", "--ideal-resolution", "2")
            proc = subprocess.run([os.environ["USVM_OPENSCAD_TEST_CLI"], "analyze", source,
                                   "--inputs", json.dumps(inputs), "--geometry-engine", "ideal-csg",
                                   "--geometry", json.dumps(query), *flags],
                                  capture_output=True, text=True, timeout=60)
        report = json.loads(proc.stdout)
        self.assertEqual(expected, (proc.returncode, report["status"]), report)
        self.assertNotIn("replay", report)
        analysis = report["analysis"]
        self.assertEqual(0, analysis["metrics"]["geometryEvaluations"])
        if continuous:
            self.assertEqual(0, analysis["metrics"]["pointsChecked"])
        return analysis

    def test_same_envelope_different_fill_and_shifted_origin(self):
        self.check(YES)
        self.check(NO, NOTCH)
        self.check(YES, NOTCH, query=dict(BOX, kind="disjoint_box"))
        self.check(NO, body=BODY.replace("true", "false"))
        self.check(YES, body=BODY.replace("true", "false"),
                   query=dict(BOX, min=[1.2,9.3,.4], max=[1.5,9.6,.6]))
        self.check(YES, "m1,2 8,0 c0,1 0,5 0,6 l-8,0z")
        self.check(UNKNOWN, "M1 2 L9 2 9 8 1 8 C5 6 5 4 1 2z")

    def test_an_unsupported_asset_cannot_certify_an_interior(self):
        self.check(UNKNOWN, RECT[:-1], query=MATERIAL)
        self.check(UNKNOWN, options='viewBox="0 0 10 6"', query=MATERIAL)
        self.check(UNKNOWN, body=BODY.replace("center=true", "center=true,dpi=10"))
        self.check(UNKNOWN, body="scale([0,1,1]) " + BODY, query=MATERIAL)
        self.check(UNKNOWN, body=BODY.replace("import", "offset(delta=-1) import"), query=MATERIAL)

    def test_unsupported_embedded_contours_allow_only_independent_proofs(self):
        assets = {
            "cam.svg": b'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 8 8"><g/></svg>',
            "hex.svg": b'<svg xmlns="http://www.w3.org/2000/svg" width="8mm" height="8mm">'
                       b'<polygon points="0 0 1 1 2 0"/></svg>',
        }
        cam = ('difference(){ linear_extrude(3) import("cam.svg");'
               'translate([0,0,1]) linear_extrude(2) import("hex.svg"); }')
        post = "translate([-5,-1,0]) cube(3);"
        expected = [dict(reason="Ideal volume: unsupported SVG contour",
                         source=dict(asset=sha256(data).hexdigest() + ".svg")) for data in assets.values()]
        for continuous in (False, True):
            for query in (MATERIAL, BOX):
                with self.subTest(continuous=continuous, query=query):
                    result = self.check(YES, body="translate([t,0,0]) " + cam + post,
                                        query=query, continuous=continuous, assets=assets)
                    self.assertCountEqual(expected, result["deferredImports"])
        for body in (cam, "difference(){" + post + cam + "}", "intersection(){" + post + cam + "}"):
            result = self.check(UNKNOWN, body=body, assets=assets)
            self.assertEqual(expected[0]["reason"], result["reason"])
            self.assertCountEqual(expected, result["deferredImports"])
        self.check(UNKNOWN, body=cam + post, query=dict(BOX, min=[1,1,1], max=[2,2,2]), assets=assets)
        for body in ("%" + cam + post, cam + "!" + post):
            self.assertNotIn("deferredImports", self.check(YES, body=body, assets=assets))
        bad = cam.replace('"cam.svg"', '"cam.svg",dpi=10')
        self.check(UNKNOWN, body=bad + post, assets=assets)

    def test_positive_offset_and_subtraction_over_a_real_interval(self):
        expanded = BODY.replace("import", "offset(delta=t) import")
        self.check(YES, body=expanded, continuous=True)
        cut = "difference(){" + expanded + "translate([-6,-6,-1]) cube([12,12,4]);}"
        self.check(NO, body=cut, continuous=True)
        self.check(UNKNOWN, body=cut, query=MATERIAL)
        # An expanded mask can reach beyond the import's original envelope.
        stock = "translate([-6,-6,-1]) cube([12,12,4]);"
        outside = dict(BOX, min=[4.1,.1,.4], max=[4.2,.2,.6])
        self.check(UNKNOWN, body="difference(){" + stock + expanded + "}", query=outside, continuous=True)
        self.check(YES, body="difference(){" + stock + BODY + "}", query=outside, continuous=True)

    def test_omitted_mirror_is_opt_in_and_keeps_the_profile_warning(self):
        flags = ("--ideal-default-mirror",)
        warning = ["WARNING: Unable to convert mirror(undef) parameter to a vec3 or vec2 of numbers"]
        mirrored = "mirror() translate([3,0,0]) " + BODY
        self.check(UNKNOWN, body=mirrored)
        for continuous in (False, True):
            result = self.check(YES, body=mirrored, flags=flags, continuous=continuous)
            self.assertEqual(warning, result["idealWarnings"])
        bad = self.check(UNKNOWN, RECT[:-1], body=mirrored, flags=flags)
        self.assertEqual(warning, bad["idealWarnings"])
        self.assertNotIn("idealWarnings", self.check(UNKNOWN, body="mirror(undef) " + BODY, flags=flags))
        self.assertNotIn("idealWarnings", self.check(YES, body="if(false) mirror() cube(1); " + BODY, flags=flags))
