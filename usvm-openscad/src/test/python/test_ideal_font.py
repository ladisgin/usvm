"""Test the isolated default-face check without running a CAD program."""
from hashlib import sha256
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

import ideal_font


class IdealFontTest(unittest.TestCase):
    def probe(self, env, accepted=False):
        result = subprocess.run([sys.executable, "-E", "-B", "-S", ideal_font.__file__],
                                env=env, capture_output=True, timeout=15)
        expected = (0, (ideal_font.FACE + "\n").encode(), b"") if accepted else (1, b"", b"")
        self.assertEqual(expected, (result.returncode, result.stdout, result.stderr))

    def test_executable_is_checked_without_launching_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            exe = Path(tmp) / "openscad"
            marker = Path(tmp) / "executed"
            exe.write_text('#!/bin/sh\ntouch "$MARKER"\n')
            exe.chmod(0o755)
            self.probe(dict(os.environ, USVM_OPENSCAD_EXECUTABLE=str(exe), MARKER=str(marker)))
            self.assertFalse(marker.exists())
            exe.unlink()
            self.probe(dict(os.environ, USVM_OPENSCAD_EXECUTABLE=str(exe)))

    def test_modified_asset_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "font"
            path.write_bytes(b"font1")
            digest = sha256(b"font1").hexdigest()
            self.assertEqual(b"font1", ideal_font.checked(path, digest))
            path.write_bytes(b"font2")
            with self.assertRaises(ValueError):
                ideal_font.checked(path, digest)

    @unittest.skipUnless(sys.platform == "darwin", "Darwin Nix OpenSCAD 2021.01")
    def test_default_face_and_incompatible_overrides(self):
        exe = shutil.which("openscad")
        if not exe or sha256(Path(exe).read_bytes()).hexdigest() != ideal_font.LAUNCHER:
            self.skipTest("Requires the measured OpenSCAD launcher")
        with tempfile.TemporaryDirectory() as tmp:
            base = {k: v for k, v in os.environ.items() if not k.startswith(ideal_font.OVERRIDES)}
            base.update(HOME=tmp, USVM_OPENSCAD_EXECUTABLE=exe,
                        USVM_OPENSCAD_STANDARD="2021.01", USVM_OPENSCAD_BACKEND="CGAL")
            self.probe(base, accepted=True)
            for key, value in (("FONTCONFIG_FILE", "alternate.conf"), ("FC_DEBUG", "1"),
                               ("HB_SHAPER_LIST", "fallback"), ("FREETYPE_PROPERTIES", "other"),
                               ("OPENSCAD_FONT_PATH", tmp), ("XDG_DATA_HOME", "relative"),
                               ("USVM_OPENSCAD_STANDARD", "2026-dev"), ("USVM_OPENSCAD_BACKEND", "Manifold")):
                with self.subTest(key=key):
                    self.probe(dict(base, **{key: value}))
            (Path(tmp) / ".fonts").mkdir()
            self.probe(base)
