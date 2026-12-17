"""Select one OpenSCAD dialect and native CLI for a source-analysis process."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile


DEFAULT_STANDARD = "2021.01"
STANDARDS = (DEFAULT_STANDARD, "2026.11-RC1", "2026-dev")


BACKENDS = ("CGAL", "Manifold")
EXPERIMENTS = ("vector-swizzle", "roof", "lazy-union", "discretization-by-error")


def enabled_features():
    return tuple(filter(None, os.environ.get("USVM_OPENSCAD_ENABLE", "").split(",")))


def backend():
    return os.environ.get("USVM_OPENSCAD_BACKEND", "CGAL")


def native_command():
    args = [native_executable(), *("--enable=" + feature for feature in enabled_features())]
    if standard() != DEFAULT_STANDARD and "USVM_OPENSCAD_BACKEND" in os.environ:
        args.append("--backend=" + backend())
    return args


def standard():
    return os.environ.get("USVM_OPENSCAD_STANDARD", DEFAULT_STANDARD)


def native_executable():
    return os.environ.get("USVM_OPENSCAD_EXECUTABLE", "openscad")


def _run(path, *args, cwd=None):
    try:
        result = subprocess.run(
            [path, *args], cwd=cwd, env=os.environ | {"LC_ALL": "C", "OPENSCADPATH": ""},
            stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=15,
        )
    except (OSError, subprocess.TimeoutExpired, UnicodeError) as error:
        raise ValueError(f"OpenSCAD profile check failed for {path}: {error}") from error
    output = result.stderr + "\n" + result.stdout
    if result.returncode or re.search(r"^ERROR:", output, re.MULTILINE):
        raise ValueError(f"OpenSCAD profile check failed for {path}: {output.strip()[:512]}")
    return output


def version_vector(version):
    # Only 2021.01 pads the day for a month-only release.
    if version == DEFAULT_STANDARD:
        return [2021, 1, 0]
    return [int(part) for part in version.partition("-")[0].split(".")]


def legacy_extrusion_order(labels):
    """Probe the 2021 unordered argument map without evaluating any model expressions."""
    values = {"file": "undef", "layer": "undef", "height": "1", "origin": "[0,0]", "scale": "1",
              "center": "false", "twist": "0", "slices": "1", "convexity": "1",
              "$fn": "8", "$fa": "12", "$fs": "2"}
    if standard() != DEFAULT_STANDARD or len(set(labels)) != len(labels) or not set(labels) <= values.keys():
        return None
    args = ",".join(f'{label}=echo("{label}") {values[label]}' for label in labels)
    try:
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "probe.scad").write_text(f"linear_extrude({args}) square();\n", encoding="ascii")
            output = _run(native_executable(), "-o", "probe.csg", "probe.scad", cwd=tmp)
    except (OSError, ValueError):
        return None
    expected = {f'ECHO: "{label}"': label for label in labels}
    lines = [line for line in output.splitlines() if line]
    if len(lines) != len(expected) or set(lines) != expected.keys():
        return None
    return tuple(expected[line] for line in lines)


def _probe_2026(path, version):
    # A local build prints its build date even when compiled from the RC1 tag.
    # In RC1 import(filename=...) is deprecated but still resolves the path.
    # At 50ae6994 it is ignored, leaving the CSG import node's filename empty.
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        (root / "legacy.stl").write_text("solid probe\nendsolid probe\n", encoding="ascii")
        (root / "profile.scad").write_text(
            '$fn=7;\n'
            'echo("USVM_PROFILE", (0x0f & 3)==3, object(x=1).x==1, '
            'fragments(r=2)==7, [for(i=[3:1]) i]==[]);\n'
            'echo(version());\n'
            'import(filename="legacy.stl");\n',
            encoding="ascii",
        )
        output = _run(path, "-o", "profile.csg", "profile.scad", cwd=root)
        if f'ECHO: {version_vector(version)}' not in output.splitlines():
            raise ValueError(f'OpenSCAD version() does not match --version {version} for {path}')
        if 'ECHO: "USVM_PROFILE", true, true, true, true' not in output.splitlines():
            raise ValueError(f"OpenSCAD 2026 feature probe failed for {path}")
        try:
            csg = (root / "profile.csg").read_text(encoding="utf-8")
        except (OSError, UnicodeError) as error:
            raise ValueError(f"OpenSCAD 2026 probe did not produce readable CSG: {error}") from error
        names = re.findall(r'\bimport\s*\(\s*file\s*=\s*"([^"]*)"\s*[,)]', csg)
        if names == [""]:
            return "2026-dev"
        if len(names) == 1 and (root / names[0]).resolve() == (root / "legacy.stl").resolve():
            return "2026.11-RC1"
        raise ValueError(f"Unrecognized OpenSCAD 2026 import probe result for {path}")


def _probe_backend(path, selected):
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        (root / "test.scad").write_text(
            "difference(){cube();translate([0.5,0,0])cube();}", encoding="ascii")
        log = _run(path, "--backend=" + selected, "--export-format=binstl",
                   "-o", "test.stl", "test.scad", cwd=root)
        marker = "(Nef polyhedron)" if selected == "CGAL" else "(manifold)"
        if marker not in log or not (root / "test.stl").is_file():
            raise ValueError(f"{path} did not use the requested backend {selected}")


def _digest(path):
    with open(path, "rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def verify_profile(profile):
    if profile and (_digest(profile["executable"]) != profile["sha256"] or
                    native_executable() != profile["executable"] or backend() != profile["backend"] or
                    standard() != profile["standard"] or list(enabled_features()) != profile["enabled"]):
        raise ValueError("OpenSCAD executable or profile changed during analysis")


def select_profile(standard, executable=None, features=None, selected_backend=None):
    """Validate before publishing settings inherited by the JVM and native workers."""
    if standard not in STANDARDS:
        raise ValueError(f"Unknown OpenSCAD standard: {standard}")
    features = tuple(dict.fromkeys(enabled_features() if features is None else features))
    for feature in features:
        if feature not in EXPERIMENTS:
            raise ValueError(f"Unknown OpenSCAD experiment: {feature}")
    if features and standard == DEFAULT_STANDARD:
        raise ValueError("--enable requires an experimental OpenSCAD 2026 build")
    explicit_backend = selected_backend is not None or "USVM_OPENSCAD_BACKEND" in os.environ
    selected_backend = backend() if selected_backend is None else selected_backend
    if selected_backend not in BACKENDS or (standard == DEFAULT_STANDARD and selected_backend != "CGAL"):
        raise ValueError(f"Backend {selected_backend} is unavailable for {standard}")
    requested = native_executable() if executable is None else os.fspath(executable)
    found = shutil.which(requested)
    if not found:
        raise ValueError(f"Cannot find OpenSCAD executable: {requested}")
    # Preserve the selected entry point (including symlinks) when changing cwd.
    path = os.path.abspath(found)
    output = _run(path, "--version")
    versions = re.findall(r"^OpenSCAD version (\S+)[ \t]*$", output, re.MULTILINE)
    if len(versions) != 1:
        raise ValueError(f"Cannot determine OpenSCAD version for {path}")
    version = versions[0]
    modern = standard != DEFAULT_STANDARD
    pattern = r"2026\.(?:0[1-9]|1[0-2])(?:\.(?:0[1-9]|[12]\d|3[01]))?(?:-RC1)?" if modern else r"2021\.01(?:\.0)?"
    if not re.fullmatch(pattern, version):
        raise ValueError(f"OpenSCAD version {version} is incompatible with standard {standard}")
    if modern:
        detected = _probe_2026(path, version)
        if detected != standard or (version.endswith("-RC1") and standard != "2026.11-RC1"):
            raise ValueError(f"OpenSCAD version {version} probed as {detected}, incompatible with standard {standard}")
    if features:
        help_text = _run(path, "--help")
        for feature in features:
            if "--enable" not in help_text or not re.search(r"(?<![\w-])" + re.escape(feature) + r"(?![\w-])", help_text):
                raise ValueError(f"{path} does not support --enable={feature}")
    if explicit_backend:
        if modern:
            _probe_backend(path, selected_backend)
        os.environ["USVM_OPENSCAD_BACKEND"] = selected_backend
    os.environ["USVM_OPENSCAD_ENABLE"] = ",".join(features)
    os.environ["USVM_OPENSCAD_STANDARD"] = standard
    os.environ["USVM_OPENSCAD_EXECUTABLE"] = path
    profile = {
        "backend": selected_backend, "sha256": _digest(path),
        "solidFormat": "binstl" if selected_backend == "Manifold" else "nef3",
        "standard": standard, "executable": path, "version": version, "enabled": list(features),
        "capabilities": {
            "bitwise": modern, "objects": modern, "fragments": modern,
            "descendingRangeEmpty": modern, "legacyImportFilename": standard != "2026-dev",
        },
    }
    profile["id"] = hashlib.sha256(json.dumps(profile, sort_keys=True).encode()).hexdigest()
    os.environ["USVM_OPENSCAD_PROFILE_ID"] = profile["id"]
    return profile


def legacy_binding_orders(signatures):
    """Calibrate the 2021 unordered map with inert expressions, once per source compilation."""
    if standard() != DEFAULT_STANDARD:
        return {}
    orders = {}
    samples = []
    program = []
    for labels in sorted(signatures):
        if not labels or len(labels) > 64 or any(
                not re.fullmatch(r"[a-zA-Z0-9_]{1,128}", name) for name in labels):
            continue
        key = ",".join(labels)
        if len(labels) == 1:
            orders[key] = list(labels)
            continue
        if len(samples) >= 256:
            # Missing signatures keep their run-time order guards.
            continue
        index = len(samples)
        samples.append(labels)
        args = ",".join(f"{name}=echo({index},{i}) 1" for i, name in enumerate(labels))
        program.append(f"module probe{index}({key}) {{}} probe{index}({args});")
    if not samples:
        return orders
    try:
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "probe.scad").write_text("\n".join(program), encoding="ascii")
            output = _run(native_executable(), "-o", "probe.csg", "probe.scad", cwd=tmp)
    except (OSError, ValueError):
        return orders
    seen = [[] for _ in samples]
    for line in output.splitlines():
        if not line:
            continue
        match = re.fullmatch(r"ECHO: ([0-9]+), ([0-9]+)", line)
        if not match or int(match[1]) >= len(samples):
            return orders
        seen[int(match[1])].append(int(match[2]))
    for labels, indices in zip(samples, seen):
        if sorted(indices) == list(range(len(labels))):
            orders[",".join(labels)] = [labels[i] for i in indices]
    return orders
