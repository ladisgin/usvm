"""Computed import names refer only to explicitly supplied STL snapshots."""
import base64
from hashlib import sha256
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from peg_machine import SourceMachine, compile_source
from source_pipeline import make_parser
from source_series import InputSeries, SourceSnapshot


VOLUME = dict(kind="nonempty", dimension=3)


def imports(node):
    if isinstance(node, list):
        if node and node[0] == "computed_import":
            yield node
        for item in node:
            yield from imports(item)
    elif isinstance(node, dict):
        for value in node.values():
            yield from imports(value)


class StlAssetSnapshotTest(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch.dict(os.environ, {"OPENSCADPATH": ""}))
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()
        self.model = self.root / "model.scad"
        self.model.write_text('p="part.stl"; import(p);')
        self.part = self.root / "part.stl"
        self.part.write_bytes(b"part")

    def compile(self, *assets, **options):
        return compile_source(self.model, {}, geometry=VOLUME, ideal_csg=True, stl_assets=assets, **options)

    def test_only_named_files_are_available(self):
        other = self.root / "other.stl"
        other.write_bytes(b"other")
        old = self.compile()
        node, = imports(old)
        self.assertEqual(3, len(node))
        self.assertNotIn("dxfAssets", old)
        args = make_parser().parse_args(["analyze", str(self.model), "--stl-asset", str(self.part),
                                         "--stl-asset", str(self.part)])
        program = self.compile(*args.stl_asset)
        node, = imports(program)
        key = sha256(b"part").hexdigest() + ".stl"
        self.assertEqual({"part.stl": key, "./part.stl": key}, node[3])
        self.assertEqual({key: base64.b64encode(b"part").decode()}, program["dxfAssets"])
        self.assertEqual(os.environ["USVM_OPENSCAD_PROFILE_ID"], program["nativeProfileId"])

    def test_include_and_use_resolve_the_same_filename_in_different_units(self):
        lib = self.root / "lib"
        lib.mkdir()
        other = lib / "part.stl"
        other.write_bytes(b"library")
        (lib / "a.scad").write_text('module included() { p="part.stl"; import(p); }')
        (lib / "b.scad").write_text('module used() { p="part.stl"; import(p); }')
        self.model.write_text('include <lib/a.scad>\nuse <lib/b.scad>\nincluded(); used();')
        program = self.compile(self.part, other)
        tables = {Path(node[2]["origin"]).name: node[3] for node in imports(program)}
        main = sha256(b"part").hexdigest() + ".stl"
        library = sha256(b"library").hexdigest() + ".stl"
        self.assertEqual(main, tables["a.scad"]["part.stl"])
        self.assertEqual(library, tables["a.scad"]["lib/part.stl"])
        self.assertEqual(library, tables["b.scad"]["part.stl"])
        self.assertEqual(main, tables["b.scad"]["../part.stl"])

    def test_parent_references_require_the_project_root(self):
        self.model = self.root / "models" / "lines" / "wall.scad"
        self.model.parent.mkdir(parents=True)
        self.model.write_text('n=24; import(str("../../faces/face_", n, ".stl"));')
        asset = self.root / "faces" / "face_24.stl"
        asset.parent.mkdir()
        asset.write_bytes(b"relief")
        with self.assertRaisesRegex(ValueError, "regular file"):
            self.compile(asset)
        program = self.compile(asset, libraries=[self.root])
        node, = imports(program)
        self.assertEqual(sha256(b"relief").hexdigest() + ".stl", node[3]["../../faces/face_24.stl"])

    def test_snapshot_tracks_content_and_the_original_path(self):
        series = InputSeries(True, None)
        opts = dict(libraries=[], geometry=VOLUME, ideal_csg=True, stl_assets=(self.part,))
        series.compile(self.model, {}, **opts)
        self.part.write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "Source changed"):
            series.compile(self.model, {}, **opts)

    @unittest.skipUnless(os.name == "posix", "requires a symlink")
    def test_retargeted_link_invalidates_identical_bytes(self):
        link = self.root / "alias.stl"
        other = self.root / "other.stl"
        other.write_bytes(self.part.read_bytes())
        link.symlink_to(self.part)
        snapshot = SourceSnapshot()
        program = self.compile(link, snapshot=snapshot)
        node, = imports(program)
        self.assertIn("alias.stl", node[3])
        self.assertNotIn("part.stl", node[3])
        link.unlink()
        link.symlink_to(other)
        with self.assertRaisesRegex(ValueError, "resolution changed"):
            snapshot.check()

    def test_legacy_pathlib_loop_is_an_input_error(self):
        # Python versions before 3.13 raise RuntimeError for a symlink loop.
        with patch.object(Path, "resolve", side_effect=RuntimeError("symlink loop")):
            with self.assertRaisesRegex(ValueError, "symlink loop"):
                SourceMachine.register_stl(None, self.part)

    def test_limits_and_dialect(self):
        with self.assertRaisesRegex(ValueError, "requires ideal-csg"):
            compile_source(self.model, {}, geometry=VOLUME, stl_assets=[self.part])
        for key, value in (("USVM_OPENSCAD_STANDARD", "2026-dev"), ("USVM_OPENSCAD_BACKEND", "Manifold")):
            with patch.dict(os.environ, {key: value}), self.assertRaisesRegex(ValueError, "2021.01"):
                self.compile(self.part)
        with self.assertRaisesRegex(ValueError, "256"):
            self.compile(*([self.part] * 257))
        with self.assertRaisesRegex(ValueError, "STL file"):
            self.compile(self.model)
        with patch.object(SourceMachine, "ASSET_LIMIT", 3), self.assertRaisesRegex(ValueError, "16 MiB"):
            self.compile(self.part)


if __name__ == "__main__":
    unittest.main()
