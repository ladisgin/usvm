"""Confirm the default face for the measured Darwin OpenSCAD 2021.01 build.

Run once in a short-lived process. Fontconfig owns the native allocations.
The parent supplies the deadline and excludes projects with registered fonts.
"""
import ctypes as C
from hashlib import sha256
import os
from pathlib import Path
import re
import sys


LAUNCHER = "3ff23674eb9e7862996f48e1904853dfc58a56c146ffb53b788fd4cb7cc789bb"
FACE = "e5b0af421ea2bfbc1ac8d251d647268087ae82786234c57f757d1f0b90fa8b49"
OVERRIDES = ("DYLD_", "FC_", "FONTCONFIG_", "FREETYPE_", "HB_", "OPENSCAD_FONT_PATH")


def require(condition):
    if not condition:
        raise ValueError("Unconfirmed font profile")


def checked(path, expected):
    require(path.is_file() and path.stat().st_size <= 16 * 1024 * 1024)
    data = path.read_bytes()
    require(sha256(data).hexdigest() == expected)
    return data


def installation(executable):
    # Nix wrappers execute absolute paths. Verify both the wrapper chain and
    # its actual destination before using the application resources.
    exe = executable.resolve(strict=True)
    root = exe.parent.parent
    app = root / "Applications/OpenSCAD.app/Contents"
    launcher = checked(exe, LAUNCHER)
    wrapper = root / "bin/.openscad-wrapped"
    require(exe == root / "bin/openscad" and bytes(wrapper) in launcher)
    checked(wrapper, "25ac0d8277016a211d1b1f1ddd41dc0011962ee93e66bcfa58743b383a926f91")
    checked(app / "MacOS/OpenSCAD", "9a0a89f9939f97aa4f625ca844e267aad17fb16b937cd604465e4eb3ba9a9dd4")
    binary = checked(app / "MacOS/.OpenSCAD-wrapped",
                     "b80e3e5b1329ce853522b14794c70b5ce31cb74f18f57238ef76111e804631de")

    def library(name, expected):
        # Absolute install names in load commands of the verified Mach-O.
        path, = re.findall(rb"/nix/store/[^/\0]+/lib/lib" + name + rb"\.\d+\.dylib\0", binary)
        target = Path(os.fsdecode(path[:-1]))
        checked(target, expected)
        return target

    library(b"freetype", "092aa8de82f63280e7faba7d9f73443ec14e9f779e3ec3ff46edb365186fd5e1")
    library(b"harfbuzz", "0871940092b68a140430f764d260f7cc7b6eb602835eaf5c892c51cf42799d7c")
    fc = library(b"fontconfig", "17fd15546bafde80e0c8ed5184f2d6c98411daf6dd25f8e4a599b2779eb4397c")

    # The launchers prepend data directories before Fontconfig scans fonts.
    # In this build none contributes a font directory.
    prefixes = re.findall(rb"--prefix 'XDG_DATA_DIRS' ':' '([^']+)'", launcher)
    require(len(prefixes) == 2)
    for directory in b":".join(prefixes).split(b":"):
        require(not (Path(os.fsdecode(directory)) / "fonts").exists())
    os.environ.setdefault("XDG_DATA_DIRS", "/usr/local/share/:/usr/share/")
    return fc, app / "Resources/fonts"


def confirm_face(library, fonts):
    # Reproduce FontCache::FontCache and find_face_fontconfig. A system
    # fc-match may have a different library or omit the app font directory.
    fc = C.CDLL(str(library))
    ptr, integer, string = C.c_void_p, C.c_int, C.c_char_p

    def call(name, result, types, *values):
        f = getattr(fc, name)
        f.restype = result
        f.argtypes = types
        return f(*values)

    config = call("FcInitLoadConfig", ptr, [])
    require(config)
    require(call("FcConfigParseAndLoad", integer, [ptr, string, integer], config, bytes(fonts), 0))
    require(call("FcConfigAppFontAddDir", integer, [ptr, string], config, bytes(fonts)))
    require(call("FcConfigBuildFonts", integer, [ptr], config))

    # Extra rules can e.g. change the family based on the process name.
    files = call("FcConfigGetConfigFiles", ptr, [ptr], config)
    require(files)
    for path in (fonts, fonts / "05-osx-fonts.conf", fonts / "10-liberation.conf"):
        require(call("FcStrListNext", string, [ptr], files) == bytes(path))
    require(not call("FcStrListNext", string, [ptr], files))

    pattern = call("FcNameParse", ptr, [string], b"Liberation Sans:style=Regular")
    require(pattern)
    for key in (b"outline", b"scalable"):
        require(call("FcPatternAddBool", integer, [ptr, string, integer], pattern, key, 1))
    require(call("FcConfigSubstitute", integer, [ptr, ptr, integer], config, pattern, 0))
    call("FcDefaultSubstitute", None, [ptr], pattern)
    status = integer()
    match = call("FcFontMatch", ptr, [ptr, ptr, C.POINTER(integer)], config, pattern, C.byref(status))
    require(match and status.value == 0)
    file = fonts / "Liberation-2.00.1/ttf/LiberationSans-Regular.ttf"
    for key, expected in ((b"family", b"Liberation Sans"), (b"style", b"Regular"), (b"file", bytes(file))):
        value = string()
        require(call("FcPatternGetString", integer, [ptr, string, integer, C.POINTER(string)],
                     match, key, 0, C.byref(value)) == 0 and value.value == expected)
    index = integer()
    require(call("FcPatternGetInteger", integer, [ptr, string, integer, C.POINTER(integer)],
                 match, b"index", 0, C.byref(index)) == 0 and index.value == 0)
    checked(file, FACE)


def main():
    require(sys.platform == "darwin")
    require(os.environ.get("USVM_OPENSCAD_STANDARD", "2021.01") == "2021.01")
    require(os.environ.get("USVM_OPENSCAD_BACKEND", "CGAL") == "CGAL")
    require(not any(name.startswith(OVERRIDES) for name in os.environ))
    home = Path(os.environ["HOME"])
    require(home.is_absolute() and not (home / ".fonts").exists())
    for name in ("XDG_DATA_DIRS", "XDG_DATA_HOME"):
        if name in os.environ:
            require(all(Path(path).is_absolute() for path in os.environ[name].split(os.pathsep)))
    library, fonts = installation(Path(os.environ["USVM_OPENSCAD_EXECUTABLE"]))
    checked(fonts / "05-osx-fonts.conf", "b2645f5f6cba81f7858de9162d2520bfc7f407d8963f52b6dd9e4d9afeeb6152")
    checked(fonts / "10-liberation.conf", "2c9ba1788c427e28c0edffae279e7916a90f139b1187b0d4a63e2b339c07475d")
    require(not (fonts / "fonts.conf").exists())
    # Fontconfig can report a missing system fonts.conf on stderr even
    # when the application has loaded both of its own configuration files.
    with open(os.devnull, "wb") as sink:
        os.dup2(sink.fileno(), 2)
        confirm_face(library, fonts)
    print(FACE)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, AttributeError, C.ArgumentError):
        sys.exit(1)
