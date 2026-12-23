"""Ideal spatial properties of embedded SVG profiles and their straight extrusions."""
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
INTERVAL = [.5, 2]


def svg(shape, *, unit="mm", view_box="0 0 20 12"):
    return (f'<svg xmlns="http://www.w3.org/2000/svg" width="20{unit}" height="12{unit}" '
            f'viewBox="{view_box}"><g data-name="profile">{shape}</g></svg>').encode()


class IdealSvgTest(unittest.TestCase):
    def check(self, expected, path=RECT, body=BODY, query=BOX, *, options="", flags=(), domain=None,
              assets=None):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "part.scad"
            source.write_text("t=1;\n" + body)
            source.with_suffix(".svg").write_text(
                f'<svg xmlns="http://www.w3.org/2000/svg" width="20mm" height="12mm" {options}>'
                f'<path d="{path}" fill="none" stroke="#000" stroke-width=".1"/></svg>')
            for name, content in (assets or {}).items():
                source.with_name(name).write_bytes(content)
            inputs = {"t": {"real": domain}} if domain is not None else {}
            if domain is not None:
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
        if domain is not None:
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

    def test_uniform_view_box_units_and_y_direction(self):
        # The viewport doubles both coordinates. The top-right corner
        # (9,1) becomes (18,10) in mm or (6.35,3.527...) at 72 dpi.
        shape = '<polygon points="6 1 9 1 9 3 6 3 6 1" fill="#abc"/>'
        for unit, x, y in (("mm", 18, 10), ("", 6.35, 10*25.4/72)):
            with self.subTest(unit=unit):
                assets = {"part.svg": svg(shape, unit=unit, view_box="0 0 10 6")}
                inside = dict(BOX, min=[x-.2,y-.2,.4], max=[x-.1,y-.1,.6])
                outside = dict(kind="disjoint_box", min=[x+.1,y-.2,.4], max=[x+.2,y-.1,.6])
                for query in (inside, outside):
                    self.check(YES, body='linear_extrude(2) import("part.svg");', query=query, assets=assets)

    def test_relative_move_after_close_and_even_odd_hole(self):
        # Z resets the current point to (1,1), so the hole starts at
        # (6,3) in SVG coordinates regardless of its winding direction.
        outer = "M1 1 L19 1 19 11 1 11Z"
        hole = dict(kind="disjoint_box", min=[7,7.5,-1], max=[8,8.5,5])
        plate = 'linear_extrude(4) import("part.svg");'
        for inner in ("m5 2 3 0 0 2 -3 0z", "m5 2 0 2 3 0 0 -2z"):
            with self.subTest(inner=inner):
                assets = {"part.svg": svg(f'<path d="{outer}{inner}" opacity=".3"/>')}
                self.check(YES, body=plate, query=hole, assets=assets)
                self.check(YES, body=plate, query=dict(BOX, min=[7,3.5,1], max=[8,4.5,2]), assets=assets)

    def test_moving_polygon_cut_in_a_plate_with_a_through_hole(self):
        assets = {
            "plate.svg": svg('<path d="M1 1 L19 1 19 11 1 11Z m5 2 3 0 0 2 -3 0z"/>'),
            "socket.svg": svg('<polygon points="4 4 6 1 12 1 14 4 12 7 6 7 4 4"/>'),
        }
        plate = 'linear_extrude(4) import("plate.svg");'
        cut = 'translate([0,0,3-t]) linear_extrude(2+t) import("socket.svg");'
        body = "difference() {" + plate + cut + "}"
        probe = dict(BOX, min=[10,7.5,1.75], max=[11,8.5,2.25])
        self.check(YES, body=plate, query=probe, assets=assets)
        self.check(YES, body=body, query=dict(kind="disjoint_box", min=[7,7.5,-1], max=[8,8.5,5]),
                   assets=assets)
        # The floor at 3-t is successively above, inside and below the same box.
        for domain, answers in (([.5,.625], (YES, YES, NO)), ([.98,1.02], (NO, YES, NO)),
                                ([1.375,1.5], (NO, NO, YES))):
            for kind, expected in zip(("contains_box", "intersects_box", "disjoint_box"), answers):
                with self.subTest(domain=domain, kind=kind):
                    result = self.check(expected, body=body, query=dict(probe, kind=kind),
                                        assets=assets, domain=domain)
                    self.assertNotIn("deferredImports", result)
                    self.assertEqual(0, result["metrics"]["geometryPointDecisions"])
                    cover = result["idealCoverage"]
                    self.assertTrue(cover["complete"])
                    self.assertEqual([], cover["unresolved"])
                    leaf, = cover["leaves"]
                    self.assertEqual({"t": domain}, leaf["inputs"])
                    self.assertEqual(expected[1], "ideal_" + leaf["idealCsg"]["relation"])

    def test_ambiguous_compact_numbers_cannot_prove_a_spurious_rectangle(self):
        # 2021.01 drops the first corner in these three paths. Treating
        # them as rectangles would wrongly certify the upper left probe.
        body = 'linear_extrude(2) import("part.svg");'
        probe = dict(kind="contains_box", min=[2, 7, .2], max=[3, 8, .8])
        # Uppercase E followed by a minus can instead add material
        # beyond the expected rectangle, defeating a separation proof.
        outside = dict(kind="disjoint_box", min=[1.1, 9.4, .4], max=[1.8, 9.8, .6])
        for first, query, expected in (
            ("1+1", probe, UNKNOWN), ("1..5", probe, UNKNOWN), ("1e0.5", probe, UNKNOWN),
            ("1.0.5", probe, YES), ("10E-1 1", outside, UNKNOWN), ("10e-1 1", outside, YES),
        ):
            with self.subTest(first=first):
                data = (f'<svg xmlns="http://www.w3.org/2000/svg" width="10mm" height="10mm" '
                        f'viewBox="0 0 10 10"><path d="M{first}L9 1 9 9 1 9Z"/></svg>').encode()
                self.check(expected, body=body, query=query, assets={"part.svg": data})

    def test_an_unsupported_asset_cannot_certify_an_interior(self):
        self.check(UNKNOWN, RECT[:-1], query=MATERIAL)
        self.check(UNKNOWN, options='viewBox="0 0 10 5"', query=MATERIAL)
        self.check(UNKNOWN, options='viewBox="1 0 10 6"', query=MATERIAL)
        self.check(UNKNOWN, RECT + "m1 1 2 0 0 2", query=MATERIAL)
        self.check(UNKNOWN, RECT + "M2 3 L3 3 3 4z" * 180, query=MATERIAL)
        self.check(UNKNOWN, body=BODY.replace("center=true", "center=true,dpi=10"))
        self.check(UNKNOWN, body="scale([0,1,1]) " + BODY, query=MATERIAL)
        self.check(UNKNOWN, body=BODY.replace("import", "offset(delta=-1) import"), query=MATERIAL)

    def test_unsupported_embedded_contours_allow_only_independent_proofs(self):
        assets = {
            "cam.svg": b'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 8 8"><g/></svg>',
            "hex.svg": b'<svg xmlns="http://www.w3.org/2000/svg" width="8mm" height="8mm">'
                       b'<g transform="translate(2 0)"><polygon points="0 0 1 1 2 0"/></g></svg>',
        }
        cam = ('difference(){ linear_extrude(3) import("cam.svg");'
               'translate([0,0,1]) linear_extrude(2) import("hex.svg"); }')
        post = "translate([-5,-1,0]) cube(3);"
        expected = [dict(reason="Ideal volume: unsupported SVG contour",
                         source=dict(asset=sha256(data).hexdigest() + ".svg")) for data in assets.values()]
        for domain in (None, INTERVAL):
            for query in (MATERIAL, BOX):
                with self.subTest(domain=domain, query=query):
                    result = self.check(YES, body="translate([t,0,0]) " + cam + post,
                                        query=query, domain=domain, assets=assets)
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
        self.check(YES, body=expanded, domain=INTERVAL)
        cut = "difference(){" + expanded + "translate([-6,-6,-1]) cube([12,12,4]);}"
        self.check(NO, body=cut, domain=INTERVAL)
        self.check(UNKNOWN, body=cut, query=MATERIAL)
        # An expanded mask can reach beyond the import's original envelope.
        stock = "translate([-6,-6,-1]) cube([12,12,4]);"
        outside = dict(BOX, min=[4.1,.1,.4], max=[4.2,.2,.6])
        self.check(UNKNOWN, body="difference(){" + stock + expanded + "}", query=outside, domain=INTERVAL)
        self.check(YES, body="difference(){" + stock + BODY + "}", query=outside, domain=INTERVAL)

    def test_omitted_mirror_is_opt_in_and_keeps_the_profile_warning(self):
        flags = ("--ideal-default-mirror",)
        warning = ["WARNING: Unable to convert mirror(undef) parameter to a vec3 or vec2 of numbers"]
        mirrored = "mirror() translate([3,0,0]) " + BODY
        self.check(UNKNOWN, body=mirrored)
        for domain in (None, INTERVAL):
            result = self.check(YES, body=mirrored, flags=flags, domain=domain)
            self.assertEqual(warning, result["idealWarnings"])
        bad = self.check(UNKNOWN, RECT[:-1], body=mirrored, flags=flags)
        self.assertEqual(warning, bad["idealWarnings"])
        self.assertNotIn("idealWarnings", self.check(UNKNOWN, body="mirror(undef) " + BODY, flags=flags))
        self.assertNotIn("idealWarnings", self.check(YES, body="if(false) mirror() cube(1); " + BODY, flags=flags))
