"""Choose one-dimensional variations to test against an evaluated cutter."""
import re

from scad_customizer import NUMBER, _control, _domain, _number, _parameter_declarations


_SIZE = set("""
w h t r l d x y z width height depth thickness thick length len diameter diam dia radius rad wall
gap clearance spacing space pitch distance dist size offset margin inset outset padding separation
bore hole chamfer bevel fillet tolerance fit slack
""".split())
_RESERVED = set("""
pi tau phi e eps epsilon tiny delta inf infinity nan const constant fn fa fs fe facet facets
fragment fragments segment segments slice slices resolution res quality detail smooth smoothness
step steps count counts number num n qty quantity copies rows columns cols teeth index idx
iterations sides pieces layers version debug preview render show hide enable enabled disable disabled
mode style type flag test true false scale ratio factor percent percentage angle deg degree degrees
radians rotation rotate turn turns seed time speed color colour
""".split())
_WORDS = re.compile(r"[A-Z]+(?=[A-Z][a-z]|[^A-Za-z]|$)|[A-Z]?[a-z]+")


def _variations(name, default, comment, words):
    """Keep authored choices separate from hypothetical size perturbations."""
    if comment is None:
        return "ambiguous-annotation"
    if re.match(r"\s*//\s*\[", comment):
        try:
            item = _control(default, comment, extend=False)
            values = _domain(name, item, 150_000, extend=False)
        except (ValueError, OverflowError):
            return "invalid-domain"
        if not values or any(type(v) is not float for v in values):
            return "invalid-domain"
        if default not in values:
            return "default-outside-domain"
        basis = "choices" if "options" in item else "slider"
        below = max((v for v in values if 0.1 <= v < default), default=None)
        above = min((v for v in values if default < v <= 1000), default=None)
        neighbors = [v for v in (below, above) if v is not None]
    elif words & _SIZE:
        basis = "name"
        neighbors = [v for v in (default * .75, default * 1.25) if 0.1 <= v <= 1000]
    else:
        return "no-size-evidence"
    if not neighbors:
        return "no-neighbor"
    return dict(name=name, default=default, values=neighbors, basis=basis)


def _classify(source, param, assignments):
    name, location = param["name"], param["source"]
    if location["origin"] != str(source):
        return "other-file"
    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*", name):
        return "identifier"
    words = {part.lower() for part in _WORDS.findall(name)}
    if words & _RESERVED:
        return "reserved"
    assignment = assignments.get(name)
    if assignment is None or assignment[0].start != location["startOffset"] or not assignment[1]:
        return "not-visible"
    span, _, comment = assignment
    raw = span.text[span.start:span.end].partition("=")[2].strip().removesuffix(";").strip()
    if not re.fullmatch(NUMBER, raw):
        return "not-scalar-literal"
    try:
        default = _number(raw)
    except ValueError:
        return "out-of-range"
    if not .1 <= default <= 1000:
        return "out-of-range"
    return _variations(name, default, comment, words)


def probe_parameters(source, declarations):
    """Filter resolved globals by physical source and the original Customizer grid.

    An include or repeated assignment can change which declaration is active.
    Compare its origin and offset before using the physical file's metadata.
    """
    assignments = {name: (span, visible, comment)
                   for name, span, visible, comment in _parameter_declarations(source, strict=True)}
    candidates, excluded = [], []
    for param in sorted(declarations["parameters"], key=lambda p: p["source"]["startOffset"]):
        result = _classify(source, param, assignments)
        if isinstance(result, str):
            excluded.append(dict(name=param["name"], reason=result))
        else:
            candidates.append(result)
    candidates.sort(key=lambda c: c["basis"] == "name")
    return dict(candidates=candidates, excluded=excluded)
