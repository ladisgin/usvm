"""Measure the pinned OpenSCAD 2021.01 Latin font profile without rendering."""
import argparse
from contextlib import ExitStack
from ctypes import (CDLL, POINTER, Structure, byref, c_char_p, c_int, c_long, c_ubyte,
                    c_uint, c_ulong, c_ushort, c_void_p)
from hashlib import sha256
from itertools import product
import json
import os
from pathlib import Path


FONT = "e5b0af421ea2bfbc1ac8d251d647268087ae82786234c57f757d1f0b90fa8b49"
FREETYPE = "092aa8de82f63280e7faba7d9f73443ec14e9f779e3ec3ff46edb365186fd5e1"
HARFBUZZ = "0871940092b68a140430f764d260f7cc7b6eb602835eaf5c892c51cf42799d7c"
PRINTABLE = "".join(map(chr, range(32, 127)))
VECTOR = c_long * 2
BOX = c_long * 4


# Public FreeType 2.14.3 layouts through the last field we read.
class Face(Structure):
    _fields_ = [
        ("header", c_long * 5), ("family", c_char_p), ("style", c_char_p),
        ("num_sizes", c_int), ("sizes", c_void_p), ("num_charmaps", c_int),
        ("charmaps", c_void_p), ("generic", c_void_p * 2), ("bbox", BOX),
        ("units_per_em", c_ushort), ("metrics", c_ushort * 7), ("glyph", c_void_p),
    ]


class OutlineGlyph(Structure):
    _fields_ = [
        ("library", c_void_p), ("clazz", c_void_p), ("format", c_uint), ("advance", VECTOR),
        ("n_contours", c_ushort), ("n_points", c_ushort), ("points", POINTER(VECTOR)),
        ("tags", POINTER(c_ubyte)), ("contours", POINTER(c_ushort)),
    ]


def require(ok, message):
    if not ok:
        raise ValueError(message)


def api(lib, name, result, *params):
    fn = getattr(lib, name)
    fn.restype = result
    fn.argtypes = params
    return fn


def rectangle(g, points):
    if g.n_contours != 1 or g.n_points != 4 or g.contours[0] != 3 or g.tags[:4] != [1] * 4:
        return None
    xs, ys = zip(*points)
    # Four distinct corners in perimeter order. A diagonal would permit a bow tie.
    if len(set(points)) != 4 or len(set(xs)) != 2 or len(set(ys)) != 2:
        return None
    if any(x != a and y != b for (x, y), (a, b) in zip(points, points[1:] + points[:1])):
        return None
    return [min(xs), min(ys), max(xs), max(ys)]


def measure(ft, face, glyph, advance):
    # FT_LOAD_DEFAULT and FT_GLYPH_BBOX_GRIDFIT as in FreetypeRenderer.
    require(not ft.FT_Load_Glyph(face, glyph, 0), "glyph load failed")
    ptr = POINTER(OutlineGlyph)()
    require(not ft.FT_Get_Glyph(face.contents.glyph, byref(ptr)), "glyph copy failed")
    try:
        g = ptr.contents
        require(g.format == int.from_bytes(b"outl", "big"), "expected a scalable outline")
        box = BOX()
        ft.FT_Glyph_Get_CBox(ptr, 1, byref(box))
        points = [tuple(g.points[i]) for i in range(g.n_points)]
        require(all(box[0] <= x <= box[2] and box[1] <= y <= box[3] for x, y in points),
                "outline escapes its control box")
        require(bool(points) == (glyph != 3) and all(v % 64 == 0 for v in box), "unexpected glyph bounds")
        entry = dict(glyph=glyph, advance=advance, box=box[:])
        rect = rectangle(g, points)
        if rect is not None:
            entry["rect"] = rect
        return entry
    finally:
        ft.FT_Done_Glyph(ptr)


def shaper(hb, font, stack):
    buf = api(hb, "hb_buffer_create", c_void_p)()
    require(buf, "buffer allocation failed")
    stack.callback(api(hb, "hb_buffer_destroy", None, c_void_p), buf)
    reset = api(hb, "hb_buffer_reset", None, c_void_p)
    add = api(hb, "hb_buffer_add_utf8", None, c_void_p, c_char_p, c_int, c_uint, c_int)
    direction = api(hb, "hb_buffer_set_direction", None, c_void_p, c_int)
    script = api(hb, "hb_buffer_set_script", None, c_void_p, c_uint)
    language = api(hb, "hb_buffer_set_language", None, c_void_p, c_void_p)
    en = api(hb, "hb_language_from_string", c_void_p, c_char_p, c_int)(b"en", 2)
    run = api(hb, "hb_shape", None, c_void_p, c_void_p, c_void_p, c_uint)
    infos = api(hb, "hb_buffer_get_glyph_infos", POINTER(c_uint * 5), c_void_p, POINTER(c_uint))
    positions = api(hb, "hb_buffer_get_glyph_positions", POINTER(c_int * 5), c_void_p, POINTER(c_uint))

    def shape(text):
        reset(buf)
        direction(buf, 4)  # HB_DIRECTION_LTR
        script(buf, int.from_bytes(b"Latn", "big"))
        language(buf, en)
        add(buf, text.encode("ascii"), len(text), 0, len(text))
        run(font, buf, None, 0)
        count = c_uint()
        ids = infos(buf, byref(count))
        require(count.value == len(text), "substitution in " + repr(text))
        pos = positions(buf, byref(count))
        require(count.value == len(text), "bad positions")
        result = []
        for i in range(len(text)):
            info, p = ids[i], pos[i]
            require(info[2] == i and p[1] == p[2] == p[3] == 0, "cluster or displacement changed")
            result.append((info[0], p[0]))
        return result

    return shape


def tables(ft, face, shape):
    chars = {}
    for c in PRINTABLE:
        (glyph, advance), = shape(c)
        require(glyph == ft.FT_Get_Char_Index(face, ord(c)) == ord(c) - 29 and advance > 0,
                "unexpected glyph for " + repr(c))
        chars[c] = measure(ft, face, glyph, advance)
    require({c for c, item in chars.items() if "rect" in item} == set("-.I_l|"), "rectangle set changed")

    # In this exact font the Latin GSUB ccmp lookup covers no printable
    # ASCII glyph. The only Latin GPOS lookup is PairPos with XAdvance
    # on the first glyph. Check adjacent corrections in every triple.
    kern = {}
    for a, b in product(PRINTABLE, repeat=2):
        (left, width), right = shape(a + b)
        require(left == chars[a]["glyph"] and right == (chars[b]["glyph"], chars[b]["advance"]),
                "unexpected pair " + repr(a + b))
        delta = width - chars[a]["advance"]
        if delta:
            kern[a + b] = delta
    for a, b, c in product(PRINTABLE, repeat=3):
        expected = [(chars[a]["glyph"], chars[a]["advance"] + kern.get(a + b, 0)),
                    (chars[b]["glyph"], chars[b]["advance"] + kern.get(b + c, 0)),
                    (chars[c]["glyph"], chars[c]["advance"])]
        require(shape(a + b + c) == expected, "unexpected triple " + repr(a + b + c))
    return chars, kern


def profile(args):
    for path, digest in ((args.font, FONT), (args.freetype, FREETYPE), (args.harfbuzz, HARFBUZZ)):
        require(sha256(path.read_bytes()).hexdigest() == digest, f"unexpected SHA-256 for {path}")
    ft = CDLL(str(args.freetype))
    hb = CDLL(str(args.harfbuzz))
    api(ft, "FT_Load_Glyph", c_int, c_void_p, c_uint, c_int)
    api(ft, "FT_Get_Glyph", c_int, c_void_p, POINTER(POINTER(OutlineGlyph)))
    api(ft, "FT_Glyph_Get_CBox", None, c_void_p, c_uint, POINTER(BOX))
    api(ft, "FT_Done_Glyph", None, c_void_p)
    api(ft, "FT_Get_Char_Index", c_uint, c_void_p, c_ulong)
    with ExitStack() as stack:
        library = c_void_p()
        face = POINTER(Face)()
        init = api(ft, "FT_Init_FreeType", c_int, POINTER(c_void_p))
        new = api(ft, "FT_New_Face", c_int, c_void_p, c_char_p, c_long, POINTER(POINTER(Face)))
        size = api(ft, "FT_Set_Char_Size", c_int, c_void_p, c_long, c_long, c_uint, c_uint)
        require(not init(byref(library)), "FreeType initialization failed")
        stack.callback(api(ft, "FT_Done_FreeType", c_int, c_void_p), library)
        require(not new(library, os.fsencode(args.font), 0, byref(face)), "face load failed")
        stack.callback(api(ft, "FT_Done_Face", c_int, c_void_p), face)
        require((face.contents.family, face.contents.style, face.contents.units_per_em)
                == (b"Liberation Sans", b"Regular", 2048), "unexpected font face")
        require(not size(face, 0, 100000, 100, 100), "character size rejected")
        font = api(hb, "hb_ft_font_create", c_void_p, c_void_p, c_void_p)(face, None)
        require(font, "HarfBuzz font creation failed")
        stack.callback(api(hb, "hb_font_destroy", None, c_void_p), font)
        chars, kern = tables(ft, face, shaper(hb, font, stack))
    return dict(fontSha256=FONT, freetypeSha256=FREETYPE, harfbuzzSha256=HARFBUZZ, chars=chars, kern=kern)


def encode(data):
    # Keep each glyph or pair on a single line for reviewing profile changes.
    def field(value):
        if not isinstance(value, dict):
            return json.dumps(value)
        rows = [f"{json.dumps(k)}: {json.dumps(v)}" for k, v in sorted(value.items())]
        return "{\n    " + ",\n    ".join(rows) + "\n  }"
    fields = [f"{json.dumps(k)}: {field(v)}" for k, v in data.items()]
    return ("{\n  " + ",\n  ".join(fields) + "\n}\n").encode("ascii")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("font", "freetype", "harfbuzz"):
        parser.add_argument("--" + key, required=True, type=lambda value: Path(value).resolve(strict=True))
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--verify", action="store_true", help="compare with the existing output")
    args = parser.parse_args()
    data = profile(args)
    raw = encode(data)
    if args.verify:
        require(args.output.read_bytes() == raw, "profile differs from measured data")
    else:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        with args.output.open("xb") as stream:
            stream.write(raw)
    print(f"{len(data['chars'])} glyphs, {len(data['kern'])} corrections, "
          f"{len(PRINTABLE)**2} pairs, {len(PRINTABLE)**3} triples, SHA-256 {sha256(raw).hexdigest()}")


if __name__ == "__main__":
    main()
