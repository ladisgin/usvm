"""Finite Customizer controls in the main SCAD file and single-row presets."""
from collections import deque
from fractions import Fraction
import json
import math
import re
import unicodedata

from peg_machine import declarations, modern_standard, read_source, string_value, token_pattern
from source_replay import _identifier


NUMBER = r"[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[Ee][+-]?[0-9]+)?"
STRING = r'"(?:\\.|[^"\\])*"'


def _number(raw):
    if type(raw) not in (int, float, str) or not re.fullmatch(NUMBER, str(raw)):
        raise ValueError(f"Expected a Customizer number, got {raw!r}")
    value = float(raw)
    if not math.isfinite(value) or (value == 0 and re.search("[1-9]", str(raw).lower().split("e")[0])):
        raise ValueError(f"Customizer number outside binary64 range: {raw}")
    return value


def _literal(raw):
    if raw in ("true", "false"):
        return raw == "true"
    if re.fullmatch(NUMBER, raw):
        return _number(raw)
    if modern_standard() and re.fullmatch(r"-?0x[0-9a-fA-F]+", raw):
        return _number(int(raw, 16))
    if re.fullmatch(STRING, raw):
        return string_value(raw[1:-1])
    if raw.startswith("[") and raw.endswith("]"):
        parts = [s.strip() for s in raw[1:-1].rstrip(",").split(",")]
        if 1 <= len(parts) <= 4 and all(re.fullmatch(NUMBER, p) for p in parts):
            return [_number(p) for p in parts]
    return None


def _control(initial, comment):
    item = {"initial": initial}
    length = re.fullmatch(r"\s*//\s*([0-9]+)\s*", comment)
    if isinstance(initial, str) and length:
        item["maxLength"] = max(len(initial.encode("utf-8")), int(length[1]))
        return item
    match = re.fullmatch(r"\s*//\s*\[(.*)\]\s*", comment)
    if not match or type(initial) not in (float, str, list):
        return item
    body = match[1].strip()
    parts = [s.strip() for s in body.split(":")]
    if isinstance(initial, list):
        if len(parts) in (2, 3) and all(re.fullmatch(NUMBER, p) for p in parts):
            low, high = _number(parts[0]), _number(parts[-1])
            if low > high:
                raise ValueError("Reversed vector bounds")
            item.update(min=min(low, *initial), max=max(high, *initial))
        elif re.fullmatch(NUMBER, body):
            item["max"] = max(_number(body), *initial)
        return item
    if type(initial) is float and len(parts) in (2, 3) and all(re.fullmatch(NUMBER, p) for p in parts):
        low, high = _number(parts[0]), _number(parts[-1])
        if low > high:
            raise ValueError("Reversed Customizer slider")
        item.update(min=min(low, initial), max=max(high, initial))
        if len(parts) == 3:
            item["step"] = _number(parts[1])
    elif type(initial) is float and re.fullmatch(NUMBER, body):
        item.update(min=min(initial, 0), max=max(initial, _number(body)))
    elif body and not re.fullmatch(NUMBER, body):
        options = []
        # A label is only presentation text. Quoted values may contain delimiters.
        option = re.compile(rf'\s*({STRING}|[^",:]+?)\s*(?::\s*(?:{STRING}|[^",:]+))?\s*(?:,|$)')
        pos = 0
        while pos < len(body):
            m = option.match(body, pos)
            if not m:
                return item
            key = m[1].strip()
            value = _literal(key) if key.startswith('"') or re.fullmatch(NUMBER, key) else " ".join(key.split())
            options.append({"value": value})
            pos = m.end()
        if not any(o["value"] == initial for o in options):
            options.insert(0, {"value": initial})
        item["options"] = options
    return item


def _parameters(source, legacy_preset):
    text = read_source(source)
    groups = deque()
    stop = len(text)
    for token in token_pattern().finditer(text):
        if token[0] == "{":
            stop = text.rfind("\n", 0, token.start()) + 1
            break
        if token[0].startswith("/*") and "\n" not in token[0]:
            group = re.search(r"\[([^\]]*)\]", token[0])
            if group:
                groups.append((token.end(), group[1].strip()))
    result = {}
    hidden = False
    for kind, name, span in declarations(text, str(source)):
        if kind != "global" or name.startswith("$"):
            continue
        result.pop(name, None)
        line = text.rfind("\n", 0, span.start) + 1
        while groups and groups[0][0] <= line:
            hidden = groups.popleft()[1] == "Hidden"
        if not legacy_preset and (hidden or line >= stop):
            continue
        raw = text[span.start:span.end].partition("=")[2].strip().removesuffix(";").strip()
        initial = _literal(raw)
        if initial is None:
            continue
        comment = ""
        if ";" not in text[line:span.start] and "\n" not in text[span.start:span.end]:
            end = text.find("\n", span.end)
            comment = text[span.end:end if end >= 0 else len(text)]
        result[name] = _control(initial, comment)
    return result


def _domain(name, item, limit):
    value = item.get("initial")
    if type(value) is bool:
        return [False, True]
    if "options" in item:
        options = item["options"]
        if not isinstance(options, list) or not options or any(
                not isinstance(o, dict) or type(o.get("value")) not in (float, int, str) for o in options):
            raise ValueError(f"{name}: malformed .param options")
        return list(dict.fromkeys(v if isinstance(v, str) else _number(v) for v in (o["value"] for o in options)))
    if type(value) in (int, float) and "min" in item and "max" in item:
        # Rational arithmetic avoids both cumulative drift and floor(0.3/0.1) == 2.
        low, high, step = [Fraction(str(_number(x))) for x in (item["min"], item["max"], item.get("step", 1))]
        if low > high or step <= 0:
            raise ValueError(f"{name}: expected ordered slider bounds and positive step")
        count = (high - low) // step + 1
        if count > limit:
            raise ValueError(f"{name}: {count} slider values exceed --max-nodes {limit}")
        values = [_number(item["min"])] + [float(low + i * step) for i in range(1, count)]
        if len(set(values)) != count:
            raise ValueError(f"{name}: slider values collapse in binary64")
        initial = _number(value)
        if initial not in values:
            if len(values) >= limit:
                raise ValueError(f"{name}: slider including its initial value exceeds --max-nodes {limit}")
            values.append(initial)
            values.sort()
        return values
    return None


def _preset_value(name, item, raw):
    initial = item["initial"]
    if type(initial) is bool and (type(raw) is bool or raw in ("true", "false")):
        return raw is True or raw == "true"
    if isinstance(initial, list):
        vector = _literal(raw.strip()) if isinstance(raw, str) else raw
        if isinstance(vector, list) and len(vector) == len(initial):
            return [_preset_value(name, {**item, "initial": base}, component)
                    for base, component in zip(initial, vector)]
    if type(initial) in (float, int):
        value = _number(raw)
    elif isinstance(initial, str) and isinstance(raw, str):
        value = raw
    else:
        raise ValueError(f"{name}: preset type does not match the SCAD literal")
    if modern_standard():
        if isinstance(value, str) and "maxLength" in item:
            limit = item["maxLength"]
            if type(limit) is not int or limit < 0:
                raise ValueError(f"{name}: invalid string length")
            # OpenSCAD truncates bytes. Reject a resulting partial codepoint.
            value = value.encode("utf-8")[:limit].decode("utf-8")
        if "options" in item and value not in _domain(name, item, 0):
            raise ValueError(f"{name}: preset value is outside the option list")
        if type(value) is float:
            if "min" in item:
                value = max(value, _number(item["min"]))
            if "max" in item:
                value = min(value, _number(item["max"]))
    return value


def _unique(pairs):
    result = {}
    for name, value in pairs:
        if name in result:
            raise ValueError(f"Duplicate Customizer key: {name}")
        result[name] = value
    return result


def _read(path, key, kind):
    data = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=_unique)
    if not isinstance(data, dict) or not isinstance(data.get(key), kind):
        raise ValueError(f"{path}: invalid {key}")
    return data[key]


def customizer_domains(source, args, explicit):
    if (args.preset_file is None) != (args.preset is None):
        raise ValueError("A preset requires both -p FILE and -P NAME")
    items = _parameters(source, args.preset is not None and not modern_standard())
    detail = {}
    if args.param_file is not None:
        metadata = _read(args.param_file, "parameters", list)
        if any(not isinstance(m, dict) or not isinstance(m.get("name"), str) or "initial" not in m for m in metadata):
            raise ValueError("Invalid .param parameter")
        imported = _unique((_identifier(m["name"]), m) for m in metadata if m.get("group") != "Hidden")
        for key, meta in imported.items():
            if key not in items or meta["initial"] != items[key]["initial"] or (
                    isinstance(meta["initial"], bool) != isinstance(items[key]["initial"], bool)):
                raise ValueError(f"{key}: .param initial value does not match a SCAD parameter")
        items = imported
        detail["parameters"] = str(args.param_file.resolve())
    specs = {}
    if args.preset is not None:
        sets = _read(args.preset_file, "parameterSets", dict)
        name = args.preset
        if modern_standard():
            sets = _unique((unicodedata.normalize("NFC", k), v) for k, v in sets.items())
            name = unicodedata.normalize("NFC", name)
        if not isinstance(sets.get(name), dict):
            raise ValueError(f"Missing or invalid Customizer preset: {name}")
        row = _unique((_identifier(k), v) for k, v in sets[name].items())
        detail.update(preset=name, file=str(args.preset_file.resolve()), ignored=sorted(row.keys() - items.keys()))
        for key in row:
            if key in items and key not in explicit:
                specs[key] = [_preset_value(key, items[key], row[key])]
    else:
        limit = getattr(args, "max_nodes", None) or 150_000
        for key, item in items.items():
            if key in explicit:
                continue
            domain = _domain(key, item, limit)
            if domain is not None:
                specs[key] = domain
        detail["implicitStep"] = [k for k in specs if "min" in items[k] and "step" not in items[k]]
    detail["overrides"] = sorted(explicit.keys() & (row.keys() & items.keys() if args.preset is not None else items.keys()))
    return specs | explicit, detail
