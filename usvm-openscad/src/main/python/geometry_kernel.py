"""Measure regularized OpenSCAD solids with the native final-render backend."""
import argparse
from collections import Counter
from decimal import Decimal
import hashlib
import json
import math
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import tempfile
import time


def _number(value):
    try:
        valid = type(value) in (float, int) and math.isfinite(value)
    except OverflowError:
        valid = False
    if not valid:
        raise ValueError("Expected a finite number representable as a double")
    return value


def _dimension(q):
    if q["kind"] in ("volume", "genus"):
        return 3
    if q["kind"] in ("empty", "nonempty"):
        return q["dimension"]
    if q["kind"] == "all":
        return _dimension(q["checks"][0])
    return len(q["min"])


def validate_query(query, *, allow_planar_probe=False):
    if not isinstance(query, dict):
        raise ValueError("Geometry query must be an object")
    q = dict(query)
    kind = q.get("kind")
    if kind == "all":
        if set(q) != {"kind", "checks"} or not isinstance(q["checks"], list) or not q["checks"]:
            raise ValueError("all requires a nonempty checks array")
        q["checks"] = [validate_query(check) for check in q["checks"]]
        if any(check["kind"] in ("polyhedron_edges", "polyhedron_simple", "polyhedron_planar",
                                 "ascii_stl_nondegenerate", "csg_complexity")
               for check in q["checks"]):
            raise ValueError("Mesh and preview checks must be standalone queries")
        if len({_dimension(check) for check in q["checks"]}) != 1:
            raise ValueError("all checks must use the same model dimension")
    elif kind == "csg_complexity":
        if (set(q) != {"kind", "maxLiterals"} or type(q["maxLiterals"]) is not int
                or not 0 <= q["maxLiterals"] < 2**53):
            raise ValueError("csg_complexity requires integer maxLiterals in [0, 2^53-1]")
    elif kind == "ascii_stl_nondegenerate":
        if set(q) != {"kind"}:
            raise ValueError("ascii_stl_nondegenerate takes no fields besides kind")
    elif kind in ("polyhedron_simple", "polyhedron_planar"):
        if set(q) != {"kind", "identity"} or q["identity"] != "csg6":
            raise ValueError(f"{kind} requires identity csg6")
    elif kind == "polyhedron_edges":
        if set(q) != {"kind", "identity"} or q["identity"] not in ("index", "csg6"):
            raise ValueError("polyhedron_edges requires identity index or csg6")
    elif kind in ("empty", "nonempty"):
        if set(q) != {"kind", "dimension"} or type(q["dimension"]) is not int or q["dimension"] not in (2, 3):
            raise ValueError("empty and nonempty require dimension 2 or 3")
    elif kind == "genus":
        if set(q) != {"kind", "value"} or type(q["value"]) is not int or not 0 <= q["value"] <= 2**31 - 1:
            raise ValueError("genus requires an integer value from 0 to 2147483647")
    elif kind == "volume":
        if set(q) != {"kind", "min", "max"} or not 0 <= _number(q["min"]) <= _number(q["max"]):
            raise ValueError("volume requires an inclusive nonnegative min/max interval")
    elif kind in ("bounds", "disjoint_box", "contains_box", "intersects_box"):
        if kind == "bounds":
            if _number(q.setdefault("tolerance", 0)) < 0:
                raise ValueError("bounds tolerance must be nonnegative")
        fields = {"kind", "min", "max"} | ({"tolerance"} if kind == "bounds" else set())
        if set(q) != fields or not all(isinstance(q[k], list) for k in ("min", "max")):
            raise ValueError("Expected min and max coordinate arrays")
        lo, hi = q["min"], q["max"]
        if len(lo) != len(hi) or len(lo) not in (2, 3):
            raise ValueError("Expected matching 2D or 3D coordinate arrays")
        if kind != "bounds" and len(lo) == 2 and not allow_planar_probe:
            raise ValueError("2D box checks require ideal-csg")
        for v in lo + hi:
            if kind != "bounds" or v is not None:
                _number(v)
        if kind == "bounds":
            if all(v is None for v in lo + hi) or any(a is not None and b is not None and a > b for a, b in zip(lo, hi)):
                raise ValueError("bounds requires at least one coordinate and ordered endpoints")
        elif any(a >= b or not math.isfinite(b - a) for a, b in zip(lo, hi)):
            raise ValueError("box must have finite positive side lengths")
    else:
        raise ValueError(f"Unknown geometry query kind {kind!r}")
    return q


class _WrongDimension(ValueError):
    pass


# These specific 2026 warnings have a deterministic fallback in both 2026
# builds. Unknown diagnostics or a failing process still invalidate the result.
_MODERN_GEOMETRY_WARNING = re.compile(
    r'WARNING: (?:(?:Specified both "(?:height" and "h|angle" and "a)"'
    r'|Ignoring "delta" argument as "r" is defined too\.'
    r'|Ignoring radius argument "r" as diameter "d" is defined too\.'
    r'|sphere\(style="[^"\r\n]*"\) is not "orig" or "octa", using "orig") in file .+, line [0-9]+'
    r'|text: "size" ignored when "em" is set)'
)

# In 2021 the DXF extruder uses unit scale for undef. The two modern builds
# use different spellings for ignored arguments. In dev an invalid scalar
# component of a two-element translation yields the identity transform.
_COMPONENT = r'(?:undef|false|true|"[^"\r\n]*"|-?\d+(?:\.\d+)?(?:e[+-]?\d+)?)'
_PROFILE_WARNINGS = {
    "2021.01": re.compile(r'WARNING: (?:variable [a-zA-Z_][a-zA-Z_0-9]* not specified as parameter'
                          r"|Ignoring radius variable 'r' as diameter 'd' is defined too\."
                          r'|linear_extrude\(\.\.\., scale=undef\) could not be converted)'
                          r' in file .+, line [0-9]+'),
    "2026.11-RC1": re.compile(r'WARNING: variable "[a-zA-Z_][a-zA-Z_0-9]*" not specified as parameter'
                              r' in file .+, line [0-9]+'),
    "2026-dev": re.compile(r'WARNING: (?:unexpected argument "[a-zA-Z_][a-zA-Z_0-9]*"'
                           rf'|Unable to convert translate\(\[{_COMPONENT}, {_COMPONENT}\]\)'
                           r' parameter to a vec3 or vec2 of numbers)'
                           r' in file .+, line [0-9]+'),
}


def _render(source, output, *, env, deadline, definitions=(), preset_args=(), fmt=None, nef=False, csg_warnings=None):
    # This kernel is also loaded as a standalone file by the experiment harness.
    args = [env.get("USVM_OPENSCAD_EXECUTABLE", "openscad")]
    if env.get("USVM_OPENSCAD_STANDARD", "2021.01") != "2021.01":
        args.append("--backend=" + env.get("USVM_OPENSCAD_BACKEND", "CGAL"))
        args.extend("--enable=" + f for f in env.get("USVM_OPENSCAD_ENABLE", "").split(",") if f)
    if fmt:
        args.extend(["--export-format", fmt])
    for definition in definitions:
        args.extend(["-D", definition])
    args.extend([*preset_args, "-o", str(output), str(source)])
    run = subprocess.run(args, cwd=source.parent, env=env, capture_output=True, text=True,
                         errors="replace", timeout=max(0, deadline - time.monotonic()))
    log = run.stderr.splitlines()
    # Recent dev builds tag the terminal empty/wrong-dimension diagnostic as ERROR.
    # Preserve every earlier diagnostic, including errors from the model itself.
    if run.returncode == 1 and log and env.get("USVM_OPENSCAD_STANDARD") == "2026-dev":
        if re.fullmatch(r"ERROR: Current top level object is (?:empty|not a [23]D object)\.", log[-1]):
            log[-1] = log[-1].removeprefix("ERROR: ")
    # 2021.01 also returns success after evaluation and CGAL errors. Only
    # permit diagnostics with known evaluation semantics. An unlisted named
    # argument is handled by OpenSCAD itself on both the CSG and source replay.
    standard = env.get("USVM_OPENSCAD_STANDARD", "2021.01")
    profile_warning = _PROFILE_WARNINGS.get(standard)
    for line in log:
        if line.lstrip().startswith("Status:") and line.split(":", 1)[1].strip() != "NoError":
            raise ValueError(line[:1500])
        # OpenSCAD 2021.01 builtin_ord and ValueOperations both return
        # undef for ord(undef). Retain this diagnostic in structural reports.
        if csg_warnings is not None and line.startswith(("WARNING:", "DEPRECATED:")):
            csg_warnings.add(line)
            if re.fullmatch(r"WARNING: ord\(\) argument undef is not of type string in file .+, line \d+", line):
                continue
        if standard in ("2026.11-RC1", "2026-dev") and _MODERN_GEOMETRY_WARNING.fullmatch(line):
            continue
        if re.match(r"(?:ERROR:|WARNING:|EXPORT-(?:WARNING|ERROR):|CGAL (?:error|warning):|Can't open|Can't parse)", line, re.I):
            if line.startswith("WARNING:") and " was overwritten in file " in line:
                continue
            if profile_warning and profile_warning.fullmatch(line):
                continue
            if re.fullmatch(r"WARNING: More than one Root Modifier \(!\) in file .+, line [0-9]+", line):
                continue
            if line == "WARNING: Scaling a 2D object with 0 - removing object":
                continue
            if nef and line.startswith("WARNING: Object may not be a valid 2-manifold"):
                continue
            raise ValueError(line[:1500])
    if run.returncode == 1 and log:
        if log[-1] == "Current top level object is empty.":
            return "empty"
        if re.fullmatch(r"Current top level object is not a [23]D object\.", log[-1]):
            raise _WrongDimension(log[-1])
    if run.returncode != 0:
        raise ValueError("OpenSCAD failed: " + "\n".join(log[-8:])[:1500])
    if nef and "Not a CGALNefPoly. Add some CSG ops?" in log:
        return "polyset"
    if not output.is_file() or not output.stat().st_size:
        raise ValueError("OpenSCAD produced no geometry artifact")
    return "nonmanifold" if nef and any(re.fullmatch(r"\s*Simple:\s+no\s*", line) for line in log) else "ok"


def _ascii_triangles(path):
    """Test collinearity of OpenSCAD's printed decimal vertices without binary rounding."""
    number = re.compile(r"[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]{1,3})?")

    def triple(fields):
        if len(fields) != 3 or any(len(x) > 32 or not number.fullmatch(x) for x in fields):
            raise ValueError("Invalid ASCII STL coordinates")
        return [Decimal(x).as_integer_ratio() for x in fields]

    count = degenerate = 0
    example = None
    with path.open(encoding="ascii") as stream:
        def expect(tokens):
            fields = stream.readline().split()
            if fields[:len(tokens)] != tokens:
                raise ValueError("Invalid ASCII STL record")
            return fields[len(tokens):]

        name = expect(["solid"])
        while True:
            fields = stream.readline().split()
            if fields == ["endsolid", *name]:
                break
            if fields[:2] != ["facet", "normal"]:
                raise ValueError("Expected ASCII STL facet normal")
            triple(fields[2:])
            if expect(["outer", "loop"]):
                raise ValueError("Invalid ASCII STL loop")
            rows = [expect(["vertex"]) for _ in range(3)]
            if expect(["endloop"]) or expect(["endfacet"]):
                raise ValueError("Invalid ASCII STL facet")
            ratios = [triple(row) for row in rows]
            scale = math.lcm(*(d for row in ratios for _, d in row))
            a, b, c = [[n * (scale // d) for n, d in row] for row in ratios]
            u = [x - y for x, y in zip(b, a)]
            v = [x - y for x, y in zip(c, a)]
            count += 1
            if all(u[i] * v[i - 1] == v[i] * u[i - 1] for i in range(3)):
                degenerate += 1
                if example is None:
                    example = rows
        if not count or any(line.strip() for line in stream):
            raise ValueError("Expected one nonempty ASCII STL solid")
    return {"kind": "ascii_stl_nondegenerate", "passed": not degenerate, "triangles": count,
            "degenerateTriangles": degenerate, "firstDegenerate": example}


def _mesh(path):
    """Decode native binary STL and validate its closed oriented boundary."""
    triangles = []
    edges = Counter()
    with path.open("rb") as stream:
        header = stream.read(84)
        if len(header) != 84:
            raise ValueError("Truncated binary STL header")
        count, = struct.unpack_from("<I", header, 80)
        if path.stat().st_size != 84 + count * 50 or not count:
            raise ValueError("Invalid binary STL triangle count")
        for index in range(count):
            xyz = struct.unpack("<12x9f2x", stream.read(50))
            if not all(map(math.isfinite, xyz)):
                raise ValueError("Nonfinite STL vertex")
            a, b, c = xyz[:3], xyz[3:6], xyz[6:]
            if len({a, b, c}) != 3:
                raise ValueError(f"Collapsed STL triangle at index {index} (zero-based)")
            triangles.append((a, b, c))
            edges.update(((a, b), (b, c), (c, a)))
    if any(n != 1 or edges[(b, a)] != 1 for (a, b), n in edges.items()):
        raise ValueError("STL is not a closed oriented manifold")
    return triangles


def _volume(triangles):
    origin = triangles[0][0]
    def tetrahedron(triangle):
        (ax, ay, az), (bx, by, bz), (cx, cy, cz) = (
            tuple(x - o for x, o in zip(vertex, origin)) for vertex in triangle)
        return ax * (by * cz - bz * cy) + ay * (bz * cx - bx * cz) + az * (bx * cy - by * cx)
    v = abs(math.fsum(map(tetrahedron, triangles))) / 6
    if not math.isfinite(v) or v == 0:
        raise ValueError("Degenerate or nonfinite STL volume")
    return v


def _manifold_box(work, index, check, settings):
    # Work on exactly the same closed binary STL boundary used for bounds and volume.
    # Explicit corners avoid shifting one endpoint by min + (max - min).
    vertices = [[check["max" if i & (1 << d) else "min"][d] for d in range(3)] for i in range(8)]
    faces = [[0, 1, 3, 2], [4, 6, 7, 5], [0, 4, 5, 1], [2, 3, 7, 6], [0, 2, 6, 4], [1, 5, 7, 3]]
    box = f"polyhedron({json.dumps(vertices)}, {json.dumps(faces)});"
    op = "difference" if check["kind"] == "contains_box" else "intersection"
    wrapper = work / f"probe-{index}.scad"
    wrapper.write_text(f'{op}(){{{box}import("shape.stl");}}\n', encoding="ascii")
    output = wrapper.with_suffix(".stl")
    if _render(wrapper, output, fmt="binstl", **settings) == "empty":
        return False
    return _volume(_mesh(output)) > 0


def _dxf_vertices(path):
    lines = path.read_text().splitlines()
    if len(lines) % 2:
        raise ValueError("Malformed DXF group pairs")
    pairs = [(int(k), v.strip()) for k, v in zip(lines[::2], lines[1::2])]
    vertices = []
    in_entities = False
    for i, (group, value) in enumerate(pairs):
        if (group, value) == (2, "ENTITIES"):
            in_entities = True
        elif in_entities and group == 0:
            if value == "ENDSEC":
                break
            j = i + 1
            while j < len(pairs) and pairs[j][0] != 0:
                j += 1
            record = pairs[i + 1:j]
            fields = dict(record)
            if value == "LWPOLYLINE":
                # OpenSCAD 2026 emits one closed, straight-edged polyline per contour.
                coords = [(k, v) for k, v in record if k in (10, 20)]
                if (fields.get(70) != "1" or int(fields.get(90, 0)) * 2 != len(coords)
                        or len(coords) < 6 or any(k not in (8, 10, 20, 70, 90, 100) for k, _ in record)
                        or any(k != (10 if i % 2 == 0 else 20) for i, (k, _) in enumerate(coords))):
                    raise ValueError("Malformed or curved DXF polyline")
                for index in range(0, len(coords), 2):
                    vertices.append((_number(float(coords[index][1])), _number(float(coords[index + 1][1]))))
                continue
            if value != "LINE":
                raise ValueError(f"Unsupported DXF entity {value}")
            for x, y in ((10, 20), (11, 21)):
                if x not in fields or y not in fields:
                    raise ValueError("Incomplete DXF line")
                vertices.append((_number(float(fields[x])), _number(float(fields[y]))))
    if not in_entities:
        raise ValueError("Missing DXF entities section")
    return vertices


def _nef(path):
    """Read native homogeneous vertices and the marks of CGAL volume cells."""
    with path.open() as f:
        if f.readline().strip() != "Selective Nef Complex" or f.readline().strip() != "standard":
            raise ValueError("Unsupported CGAL Nef representation")
        counts = {}
        for field in ("vertices", "halfedges", "facets", "volumes", "shalfedges", "shalfloops", "sfaces"):
            name, count = f.readline().split()
            if name != field:
                raise ValueError("Malformed CGAL Nef header")
            counts[name] = int(count)
        vertices = []
        for _ in range(counts["vertices"]):
            coords = f.readline().partition("|")[2].partition("}")[0].split()
            if len(coords) != 4:
                raise ValueError("Malformed homogeneous vertex")
            x, y, z, w = map(int, coords)
            if not w:
                raise ValueError("Unbounded Nef vertex")
            vertices.append(tuple(_number(v / w) for v in (x, y, z)))
        for _ in range(counts["halfedges"] + counts["facets"]):
            if not f.readline():
                raise ValueError("Truncated Nef boundary")
        marks = []
        for _ in range(counts["volumes"]):
            mark = f.readline().rpartition("}")[2].strip()
            if mark not in ("0", "1"):
                raise ValueError("Malformed Nef volume mark")
            marks.append(mark)
        if not marks or marks[0] != "0":
            raise ValueError("Missing unbounded exterior in native Nef")
        return "1" in marks, vertices


def _preview_dnf(lines, deadline=math.inf):
    """Count one polarity at a time in the native line-oriented CSG export.

    OpenSCAD already selected the ! root. Enter subtraction operands after
    the first nonempty child with inverted polarity, applying De Morgan's
    laws on descent. Absent groups do not consume the first operand.
    """
    groups = {"group", "union", "multmatrix", "color", "difference", "intersection"}
    opaque = {"hull", "minkowski", "resize", "linear_extrude", "rotate_extrude",
              "offset", "projection", "render", "roof"}
    primitives = {"cube", "sphere", "cylinder", "polyhedron", "circle", "square",
                  "polygon", "text", "import"}
    operators = groups | opaque | primitives
    # Arguments do not contribute to counts. Reject multiple calls per line
    # or string data that cannot be isolated unambiguously.
    call = re.compile(r'([%#]*)\s*([a-z_]+)\([^(){};"]*\)\s*([;{])')
    quoted = re.compile(r'"(?:[^"\\]|\\.)*"')
    cap = 1 << 1024
    stack = [("union", False, None)]
    for raw in lines:
        if time.monotonic() > deadline:
            raise subprocess.TimeoutExpired("preview CSG measurement", 0)
        line = raw.strip()
        if not line:
            continue
        if line == "}":
            if len(stack) == 1:
                raise ValueError("Extra closing brace in native CSG")
            op, _, count = stack.pop()
        else:
            match = call.fullmatch(quoted.sub("", line))
            if not match:
                raise ValueError("Malformed native CSG call")
            modifiers, op, ending = match.groups()
            if op not in operators or (ending == "{" and op in primitives):
                raise ValueError(f"Unsupported native CSG node {op}")
            if "%" in modifiers:
                op = "background"
            if ending == "{":
                parent, negative, acc = stack[-1]
                invert = parent == "difference" and acc is not None
                stack.append((op, negative ^ invert, None))
                continue
            count = None
        if op == "background":
            continue
        if op not in groups:
            count = (1, 1)
        if count is None:
            continue
        parent, negative, acc = stack[-1]
        if acc is not None:
            m, a = acc
            n, b = count
            if (parent in ("intersection", "difference")) != negative:
                count = min(m*n, cap), min(a*n + b*m, cap)
            else:
                count = min(m+n, cap), min(a+b, cap)
        stack[-1] = parent, negative, count
    if len(stack) != 1:
        raise ValueError("Unclosed native CSG group")
    products, literals = stack[0][2] or (0, 0)
    if literals >= cap:
        raise ValueError("Formal DNF size exceeds 1024 bits")
    return products, literals


def _read_polyhedron(path):
    # Native replay uses the actual CSG serialization, before tessellation or Boolean operations.
    text = path.read_text(encoding="utf-8")
    if '"' in text:
        raise ValueError("Cannot isolate a polyhedron in CSG containing strings")
    calls = re.findall(r"\bpolyhedron\s*\(", text)
    match = re.search(r"polyhedron\(points = (\[[^;]*?\]), faces = (\[[^;]*?\]), convexity = [0-9]+\);", text)
    if len(calls) != 1 or not match:
        raise ValueError("Expected exactly one supported polyhedron in the native CSG")
    points, faces = map(json.loads, match.groups())
    if not all(isinstance(p, list) and len(p) == 3 and all(math.isfinite(_number(x)) for x in p)
               for p in points):
        raise ValueError("Invalid native polyhedron coordinates")
    for face in faces:
        if not isinstance(face, list) or any(type(i) != int or not 0 <= i < len(points) for i in face):
            raise ValueError("Invalid native polyhedron face")
    return points, faces


def _polyhedron_edges(path, query):
    points, faces = _read_polyhedron(path)
    vertices = list(range(len(points))) if query["identity"] == "index" else list(map(tuple, points))
    directed = Counter()
    collapsed = 0
    for face in faces:
        row = [vertices[i] for i in face]
        collapsed += len(row) < 3 or len(set(row)) != len(row)
        directed.update(zip(row, row[1:] + row[:1]))
    incidences = Counter()
    for (a, b), n in directed.items():
        incidences[min(a, b), max(a, b)] += n
    same = sum(n == 2 and (a == b or directed[a, b] != 1) for (a, b), n in incidences.items())
    passed = bool(incidences) and not collapsed and not same and all(n == 2 for n in incidences.values())
    return {**query, "passed": passed, "vertices": len(set(vertices)), "faces": len(faces),
            "collapsedFaces": collapsed, "sameDirectionPairs": same,
            "edgeIncidences": dict(Counter(incidences.values()))}


def _sub(a, b):
    return a[0] - b[0], a[1] - b[1], a[2] - b[2]


def _cross(a, b):
    return (a[1]*b[2] - a[2]*b[1], a[2]*b[0] - a[0]*b[2], a[0]*b[1] - a[1]*b[0])


def _dot(a, b):
    return a[0]*b[0] + a[1]*b[1] + a[2]*b[2]


def _segment_hits(a, b, triangle, normal):
    """Closed segment vs closed nondegenerate triangle, in exact integer coordinates."""
    p, q, r = triangle
    h = _dot(normal, _sub(a, p))
    k = _dot(normal, _sub(b, p))
    if (h > 0 and k > 0) or (h < 0 and k < 0):
        return False
    direction = _sub(b, a)
    edges = ((p, q), (q, r), (r, p))
    if h or k:
        # The segment meets the plane. Signed volumes test which side of
        # each triangle edge contains that crossing, without computing it.
        sides = [_dot(direction, _cross(_sub(x, a), _sub(y, a))) for x, y in edges]
        return min(sides) >= 0 or max(sides) <= 0
    # Coplanar: look for a separating line along any of the four edges.
    for x, y in edges:
        inward = _cross(normal, _sub(y, x))
        if _dot(inward, _sub(a, x)) < 0 and _dot(inward, _sub(b, x)) < 0:
            return False
    axis = _cross(normal, direction)
    heights = [_dot(axis, _sub(x, a)) for x in triangle]
    return min(heights) <= 0 <= max(heights)


def _triangle_defect(a, b, normal_a, normal_b):
    shared = set(a).intersection(b)
    if len(shared) == 3:
        return "duplicate"
    if len(shared) == 2:
        # A common edge permits noncoplanar faces or coplanar faces on
        # opposite sides of the edge. Align both normals to that edge.
        p, q = shared
        u, = set(a) - shared
        v, = set(b) - shared
        if _dot(normal_a, _sub(v, p)):
            return None
        edge = _sub(q, p)
        if _dot(_cross(edge, _sub(u, p)), _cross(edge, _sub(v, p))) > 0:
            return "intersection"
        return None
    # For one shared vertex an intersection beyond it reaches at least
    # one opposite edge: extend a ray from the vertex until a face ends.
    for source, target, normal in ((a, b, normal_b), (b, a, normal_a)):
        for i in range(3):
            x, y = source[i-1], source[i]
            if x not in shared and y not in shared and _segment_hits(x, y, target, normal):
                return "intersection"
    return None


def _mesh_timer(deadline):
    budget = max(deadline - time.monotonic(), 0)

    def check_time():
        if time.monotonic() > deadline:
            raise subprocess.TimeoutExpired("polyhedron measurement", budget)

    check_time()
    return check_time


def _polyhedron_simple(path, query, deadline):
    check_time = _mesh_timer(deadline)
    points, faces = _read_polyhedron(path)
    check_time()
    if not faces or any(len(face) != 3 for face in faces):
        raise ValueError("polyhedron_simple requires a nonempty triangle mesh")
    return _triangle_report(_integer_vertices(points, check_time), faces, query, check_time)


def _integer_vertices(points, check_time):
    # Printed coordinates are interpreted as binary64, even for integer
    # literals. All denominators are powers of two, so their max is an LCM.
    ratios = []
    scale = 1
    for i, point in enumerate(points):
        if i % 1024 == 0:
            check_time()
        row = [float(x).as_integer_ratio() for x in point]
        scale = max(scale, *(d for _, d in row))
        ratios.append(row)
    for i, row in enumerate(ratios):
        if i % 1024 == 0:
            check_time()
        ratios[i] = tuple(n * (scale // d) for n, d in row)
    return ratios


def _planar_face(vertices, face, check_time):
    # All points before the first nonzero normal lie on the same line.
    # A line or a single point is contained in a plane, even if degenerate.
    origin = vertices[face[0]]
    direction = normal = None
    for j in range(1, len(face)):
        if j % 1024 == 0:
            check_time()
        delta = _sub(vertices[face[j]], origin)
        if direction is None:
            if any(delta):
                direction = delta
        elif normal is None:
            candidate = _cross(direction, delta)
            if any(candidate):
                normal = candidate
        elif _dot(normal, delta):
            return False
    return True


def _polyhedron_planar(path, query, deadline):
    check_time = _mesh_timer(deadline)
    points, faces = _read_polyhedron(path)
    check_time()
    if not faces:
        raise ValueError("polyhedron_planar requires a nonempty mesh")
    if len(points) > 1_000_000:
        raise ValueError("Planarity vertex limit exceeded")
    total = 0
    for face in faces:
        check_time()
        total += len(face)
        if len(face) > 65_536 or total > 1_000_000:
            raise ValueError("Planarity face index limit exceeded")
        if len(face) < 3 or len(set(face)) != len(face):
            raise ValueError("Expected at least three indices without repetitions per face")
    vertices = _integer_vertices(points, check_time)
    failed = []
    for i, face in enumerate(faces):
        check_time()
        if not _planar_face(vertices, face, check_time):
            failed.append(i)
    check_time()
    return {**query, "passed": not failed, "vertices": len(points), "faces": len(faces), "faceIndices": failed}


def _triangle_report(vertices, faces, query, check_time):
    report = {**query, "vertices": len(set(vertices)), "faces": len(faces)}
    triangles, normals, bounds = [], [], []
    for i, face in enumerate(faces):
        if i % 256 == 0:
            check_time()
        a, b, c = triangle = tuple(vertices[k] for k in face)
        normal = _cross(_sub(b, a), _sub(c, a))
        if not any(normal):
            return {**report, "passed": False, "defect": "degenerate", "faceIndices": [i]}
        triangles.append(triangle)
        normals.append(normal)
        bounds.append(tuple((min(v), max(v)) for v in zip(*triangle)))

    # Sweep the widest axis. Keep the first conflicting pair in source
    # order, independent of the sweep direction and input vertex order.
    axis = max(range(3), key=lambda k: max(b[k][1] for b in bounds) - min(b[k][0] for b in bounds))
    y, z = (axis + 1) % 3, (axis + 2) % 3
    order = sorted(range(len(faces)), key=lambda i: bounds[i][axis][0])
    first = defect = None
    for pos, i in enumerate(order):
        check_time()
        upper = bounds[i][axis][1]
        lo_y, hi_y = bounds[i][y]
        lo_z, hi_z = bounds[i][z]
        for index in range(pos + 1, len(order)):
            if index % 1024 == 0:
                check_time()
            j = order[index]
            box = bounds[j]
            if box[axis][0] > upper:
                break
            if box[y][0] > hi_y or box[y][1] < lo_y or box[z][0] > hi_z or box[z][1] < lo_z:
                continue
            pair = (i, j) if i < j else (j, i)
            if first is None or pair < first:
                reason = _triangle_defect(triangles[i], triangles[j], normals[i], normals[j])
                if reason:
                    first, defect = pair, reason
    return {**report, "passed": first is None, "defect": defect, "faceIndices": list(first or ())}


def _inside_shell(point, triangles, check_time):
    """Ray parity in exact coordinates. Retry ambiguous edge and coplanar hits."""
    for k in range(1, 17):
        direction = (1, k, k * k)
        crossings = 0
        for i, (a, b, c) in enumerate(triangles):
            if i % 256 == 0:
                check_time()
            normal = _cross(_sub(b, a), _sub(c, a))
            height = _dot(normal, _sub(a, point))
            den = _dot(normal, direction)
            if not den and not height:
                break
            if height * den <= 0:
                continue
            sides = [_dot(direction, _cross(_sub(x, point), _sub(y, point)))
                     for x, y in ((a, b), (b, c), (c, a))]
            if min(sides) < 0 < max(sides):
                continue
            if 0 in sides:
                break
            crossings += 1
        else:
            return crossings % 2 == 1
    raise ValueError("genus: ambiguous shell nesting")


def _exterior_genus(mesh, deadline):
    """One solid, possibly with sealed cavities. _mesh already paired oriented edges."""
    budget = max(deadline - time.monotonic(), 0)

    def check_time():
        if time.monotonic() > deadline:
            raise subprocess.TimeoutExpired("genus measurement", budget)

    check_time()
    if not mesh:
        raise ValueError("genus requires a nonempty solid")
    indices = {}
    faces = [tuple(indices.setdefault(p, len(indices)) for p in triangle) for triangle in mesh]
    vertices = _integer_vertices(indices, check_time)
    report = _triangle_report(vertices, faces, {}, check_time)
    if not report["passed"]:
        raise ValueError(f"genus: {report['defect']} at faces {report['faceIndices']}")

    # Oppositely paired edges alone permit two shells touching at a vertex.
    # The link of every vertex must consist of exactly one oriented cycle.
    links = [{} for _ in vertices]
    for a, b, c in faces:
        links[a][b], links[b][c], links[c][a] = c, a, b
    for link in links:
        start = current = next(iter(link))
        for n in range(1, len(link) + 1):
            current = link[current]
            if current == start:
                break
        if n != len(link) or current != start:
            raise ValueError("genus: nonmanifold vertex")

    labels = [None] * len(vertices)
    shells = []
    for index in range(len(vertices)):
        if labels[index] is not None:
            continue
        check_time()
        labels[index] = len(shells)
        stack = [index]
        while stack:
            for neighbor in links[stack.pop()]:
                if labels[neighbor] is None:
                    labels[neighbor] = len(shells)
                    stack.append(neighbor)
        shells.append([])
    for a, b, c in faces:
        shells[labels[a]].append((vertices[a], vertices[b], vertices[c]))

    exterior = []
    cavities = []
    for shell in shells:
        signed = sum(_dot(a, _cross(b, c)) for a, b, c in shell)
        if not signed:
            raise ValueError("genus: shell with zero signed volume")
        (exterior if signed > 0 else cavities).append(shell)
    if len(exterior) != 1:
        raise ValueError("genus requires one solid with an outward oriented exterior")
    outer, = exterior
    # After the global intersection check, one point suffices per connected
    # shell. Reject reversed free-standing components and nested cavities.
    for cavity in cavities:
        point = cavity[0][0]
        if not _inside_shell(point, outer, check_time) or any(
                _inside_shell(point, other, check_time) for other in cavities if other is not cavity):
            raise ValueError("genus: inconsistent orientation or nesting")

    v = len({p for tri in outer for p in tri})
    f = len(outer)
    e = 3 * f // 2
    chi = v - e + f
    if f % 2 or chi % 2 or chi > 2:
        raise ValueError("genus: invalid Euler characteristic")
    return dict(genus=(2 - chi) // 2, euler=chi, cavities=len(cavities),
                vertices=v, edges=e, faces=f)


def _probe_box(source, target, check, settings):
    """Save a validated CGAL probe across observations of different bodies."""
    env = settings["env"]
    folder = env.get("USVM_OPENSCAD_PROBE_CACHE")
    profile = env.get("USVM_OPENSCAD_PROFILE_ID")
    cached = None
    if folder and profile:
        key = hashlib.sha256(profile.encode() + b"\0" + source.read_bytes()).hexdigest()
        cached = Path(folder) / (key + ".nef3")
    hit = cached is not None and cached.is_file()
    if hit:
        target.write_bytes(cached.read_bytes())
    elif _render(source, target, nef=True, **settings) != "ok":
        raise ValueError("CGAL could not represent the probe box")
    has_interior, corners = _nef(target)
    if (not has_interior or not corners or
            any(min(col) != a or max(col) != b for col, a, b in
                zip(zip(*corners), check["min"], check["max"]))):
        raise ValueError("CGAL could not preserve the probe box extents")
    if cached is not None and not hit:
        # Only publish complete files. A cancelled worker must not leave
        # a partial box for the next request in a series.
        with tempfile.NamedTemporaryFile(dir=folder, delete=False) as tmp:
            tmp.write(target.read_bytes())
        Path(tmp.name).replace(cached)


def _separated(bounds, check):
    """Prove strict separation despite binary64 rounding of homogeneous Nef vertices."""
    # _probe_box has checked the rounded extrema against the query. Expand
    # both intervals outwards. Contact and near contact still go through CGAL.
    return any(math.nextafter(hi, math.inf) < math.nextafter(a, -math.inf)
               or math.nextafter(b, math.inf) < math.nextafter(lo, -math.inf)
               for (lo, hi), a, b in zip(bounds, check["min"], check["max"]))


def observe(source, query, *, libraries=(), definitions=(), timeout=60, preset=None):
    q = validate_query(query)
    backend = os.environ.get("USVM_OPENSCAD_BACKEND", "CGAL")
    if backend not in ("CGAL", "Manifold") or (
            backend == "Manifold" and os.environ.get("USVM_OPENSCAD_STANDARD") not in ("2026.11-RC1", "2026-dev")):
        raise ValueError("Unsupported OpenSCAD geometry backend for this profile")
    if _number(timeout) <= 0:
        raise ValueError("Geometry timeout must be positive")
    source = Path(source).resolve(strict=True)
    paths = [str(Path(root).resolve(strict=True)) for root in libraries]
    if os.environ.get("OPENSCADPATH"):
        paths.append(os.environ["OPENSCADPATH"])
    settings = {"env": os.environ | {"OPENSCADPATH": os.pathsep.join(paths), "LC_ALL": "C"},
                "deadline": time.monotonic() + timeout}
    definitions = tuple(definitions)
    with tempfile.TemporaryDirectory(prefix="usvm-geometry-") as tmp:
        work = Path(tmp)
        if preset is not None:
            settings["preset_args"] = preset.arguments(work)
        if q["kind"] == "csg_complexity":
            csg = work / "preview.csg"
            warnings = set()
            # CSG defaults to preview. Preserve explicit source assignments.
            if _render(source, csg, definitions=definitions,
                       csg_warnings=warnings, **settings) != "ok":
                raise ValueError("Expected a native CSG export")
            with csg.open(encoding="utf-8") as stream:
                products, literals = _preview_dnf(stream, settings["deadline"])
            if time.monotonic() > settings["deadline"]:
                raise subprocess.TimeoutExpired("preview CSG measurement", timeout)
            return {**q, "products": products, "literals": literals, "passed": literals <= q["maxLiterals"],
                    "warnings": sorted(warnings)}
        if q["kind"] in ("polyhedron_edges", "polyhedron_simple", "polyhedron_planar"):
            csg = work / "shape.csg"
            _render(source, csg, definitions=(*definitions, "$preview=false"), **settings)
            if q["kind"] == "polyhedron_planar":
                result = _polyhedron_planar(csg, q, settings["deadline"])
            elif q["kind"] == "polyhedron_simple":
                result = _polyhedron_simple(csg, q, settings["deadline"])
            else:
                result = _polyhedron_edges(csg, q)
            if time.monotonic() > settings["deadline"]:
                raise subprocess.TimeoutExpired("polyhedron measurement", timeout)
            return result
        if q["kind"] == "ascii_stl_nondegenerate":
            mesh_path = work / "shape.stl"
            if _render(source, mesh_path, fmt="asciistl", definitions=definitions, **settings) != "ok":
                raise ValueError("Expected a nonempty 3D ASCII STL export")
            result = _ascii_triangles(mesh_path)
            if time.monotonic() > settings["deadline"]:
                raise subprocess.TimeoutExpired("ASCII STL measurement", timeout)
            return result
        native = work / "shape.nef3"
        mesh_path = work / "shape.stl"
        mesh = None
        if _dimension(q) == 2:
            drawing = work / "shape.dxf"
            try:
                result = _render(source, drawing, definitions=definitions, **settings)
            except _WrongDimension:
                # The DXF exporter labels all empty shapes "not a 2D object".
                # A second exporter distinguishes a 3D solid from an empty set.
                if _render(source, mesh_path, fmt="binstl", definitions=definitions, **settings) != "empty":
                    raise
                result = "empty"
            points = _dxf_vertices(drawing) if result != "empty" else []
        elif backend == "Manifold":
            result = _render(source, mesh_path, fmt="binstl", definitions=definitions, **settings)
            points = []
            if result != "empty":
                mesh = _mesh(mesh_path)
                _volume(mesh)
                points = [point for triangle in mesh for point in triangle]
        else:
            result = _render(source, native, definitions=definitions, nef=True, **settings)
            points = []
            if result == "polyset":
                # A single primitive is a PolySet in 2021.01. Its Nef exporter
                # emits an empty file, so preserve the native triangulation.
                _render(source, mesh_path, fmt="binstl", definitions=definitions, **settings)
                _mesh(mesh_path)
                # Verify the mesh forms a CGAL solid as well. Edge incidence
                # alone cannot detect an intersecting or inverted polyhedron.
                wrapper = work / "normalize.scad"
                wrapper.write_text('union(){import("shape.stl");import("shape.stl");}\n')
                result = _render(wrapper, native, nef=True, env=settings["env"], deadline=settings["deadline"])
                if result == "polyset":
                    raise ValueError("Could not convert the primitive mesh into a CGAL solid")
            if result != "empty":
                interior, points = _nef(native)
                if not interior:
                    points = []
                elif not points:
                    raise ValueError("Marked Nef volume without bounded vertices")
        box_index = 0
        topology = None
        nef_bounds = None
        def measure(check):
            nonlocal mesh, box_index, topology, nef_bounds
            kind = check["kind"]
            if kind == "all":
                children = [measure(item) for item in check["checks"]]
                return {"kind": kind, "passed": all(c["passed"] for c in children), "checks": children}
            if kind in ("empty", "nonempty"):
                return {"kind": kind, "passed": bool(points) == (kind == "nonempty"), "empty": not points}
            # A marked bounded volume proves nonempty interior even when
            # two solids meet along an edge. No other measurement here is
            # certified on a non-simple boundary with material.
            if result == "nonmanifold" and points:
                raise ValueError("Nonmanifold Nef")
            if kind == "bounds":
                low = [min(col) for col in zip(*points)] if points else None
                high = [max(col) for col in zip(*points)] if points else None
                passed = bool(points) and all(
                    target is None or abs(actual - target) <= check["tolerance"]
                    for expected, measured in ((check["min"], low), (check["max"], high))
                    for target, actual in zip(expected, measured))
                return {"kind": kind, "passed": passed, "min": low, "max": high}
            if kind in ("volume", "genus"):
                if points and mesh is None:
                    wrapper = work / "measure-volume.scad"
                    wrapper.write_text('import("shape.nef3");\n')
                    _render(wrapper, mesh_path, fmt="binstl", **settings)
                    mesh = _mesh(mesh_path)
                if kind == "genus":
                    if topology is None:
                        topology = _exterior_genus(mesh if points else None, settings["deadline"])
                    return {**check, **topology, "passed": topology["genus"] == check["value"]}
                value = _volume(mesh) if points else 0
                return {"kind": kind, "passed": check["min"] <= value <= check["max"], "volume": value}
            interior = False
            if points and backend == "Manifold":
                box_index += 1
                interior = _manifold_box(work, box_index, check, settings)
            elif points:
                box_index += 1
                wrapper = work / f"probe-{box_index}.scad"
                output = wrapper.with_suffix(".nef3")
                sizes = [b - a for a, b in zip(check["min"], check["max"])]
                # Apply the transform to a CGAL unit solid. Converting cube(sizes)
                # to Nef afterwards can snap a narrow positive side to zero.
                box_source = work / f"box-{box_index}.scad"
                box_nef = box_source.with_suffix(".nef3")
                # Anchor each face at its input coordinate. Using min + size
                # for the far face does not round-trip for decimal endpoints.
                reach = [2.0 * size for size in sizes]
                if not all(map(math.isfinite, reach)):
                    raise ValueError("Probe box exceeds representable dimensions")
                forward = f'translate({json.dumps(check["min"])}) scale({json.dumps(reach)}) unit();'
                backward = (f'translate({json.dumps(check["max"])}) scale({json.dumps(reach)}) '
                            'translate([-1,-1,-1]) unit();')
                box_source.write_text('module unit(){union(){cube();cube();}}\n'
                                      f'intersection(){{{forward}{backward}}}\n')
                _probe_box(box_source, box_nef, check, settings)
                if nef_bounds is None:
                    nef_bounds = tuple((min(col), max(col)) for col in zip(*points))
                if _separated(nef_bounds, check):
                    # The intersection is empty. Subtracting the body leaves
                    # the entire validated, positive-volume box unchanged.
                    interior = kind == "contains_box"
                else:
                    box = f'import("{box_nef.name}");'
                    solid = f'import("{native.name}");'
                    expr = f"difference(){{{box}{solid}}}" if kind == "contains_box" else f"intersection(){{{solid}{box}}}"
                    wrapper.write_text(expr + "\n")
                    status = _render(wrapper, output, nef=True, **settings)
                    if status == "polyset":
                        raise ValueError("Box Boolean produced no Nef complex")
                    interior = status != "empty" and _nef(output)[0]
            elif kind == "contains_box":
                interior = True
            if kind == "intersects_box":
                return {"kind": kind, "passed": interior, "intersection_has_interior": interior}
            return {"kind": kind, "passed": not interior, "residual_has_interior": interior}
        observation = measure(q)
        if time.monotonic() > settings["deadline"]:
            raise subprocess.TimeoutExpired("geometry measurement", timeout)
        return observation


def _unique_fields(pairs):
    result = {}
    for name, value in pairs:
        if name in result:
            raise ValueError(f"Duplicate query field {name}")
        result[name] = value
    return result


if __name__ == "__main__":
    cli = argparse.ArgumentParser()
    cli.add_argument("source", type=Path)
    cli.add_argument("query", help="Geometry query as inline JSON")
    cli.add_argument("--timeout", type=float, default=60)
    args = cli.parse_args()
    try:
        result = observe(args.source, json.loads(args.query, object_pairs_hook=_unique_fields), timeout=args.timeout)
        print(json.dumps(result, allow_nan=False))
    except subprocess.TimeoutExpired as exc:
        print(str(exc), file=sys.stderr)
        sys.exit(3)
    except (ValueError, OSError, OverflowError) as exc:
        sys.exit(str(exc))
