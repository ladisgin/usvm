"""Finite Customizer controls in the main SCAD file and single-row presets."""
from collections import deque
from dataclasses import dataclass
from fractions import Fraction
import json
import math
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import unicodedata

from peg_machine import (SourceProject, declarations, literal_expression, modern_standard,
                         read_source, string_value, token_pattern)
from scad_profile import native_command
from source_replay import _identifier, _literal as scad_literal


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


def _control(initial, comment, *, extend=True):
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
        # Normal Customizer domains retain the initial value. Probe discovery
        # needs the declared bounds even when that value is outside the grid.
        item.update(min=min(low, initial) if extend else low, max=max(high, initial) if extend else high)
        if len(parts) == 3:
            item["step"] = _number(parts[1])
    elif type(initial) is float and re.fullmatch(NUMBER, body):
        high = _number(body)
        item.update(min=min(initial, 0) if extend else 0, max=max(initial, high) if extend else high)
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
        if extend and not any(o["value"] == initial for o in options):
            options.insert(0, {"value": initial})
        item["options"] = options
    return item


def _initial(node):
    # The PEG parser already removes grouping and unary plus. The modern
    # OpenSCAD parser also folds unary minus applied to numeric literals.
    kind = type(node).__name__
    if kind == "CommentedExpr":
        return _initial(node.expr)
    if kind == "UnaryMinusOp":
        value = _initial(node.expr)
        return -value if type(value) is float else None
    if kind == "ListComprehension" and 1 <= len(node.elements) <= 4:
        values = [_initial(child) for child in node.elements]
        return values if all(type(v) is float for v in values) else None
    if kind == "NumberLiteral":
        return _number(node.val)
    literal = literal_expression(node)
    return literal[1] if literal else None


def _parameter_declarations(source, *, strict=False):
    """Yield root assignments with their visibility and trailing comment."""
    text = read_source(source)
    groups = deque()
    stop = len(text)
    for token in token_pattern().finditer(text):
        if token[0] == "{":
            stop = text.rfind("\n", 0, token.start()) + 1
            break
        if token[0].startswith("/*") and ("\n" not in token[0] or strict):
            group = re.search(r"\[([^\]]*)\]", token[0])
            if group and ("\n" not in token[0] or group[1].strip() == "Hidden"):
                groups.append((token.end(), group[1].strip()))
    hidden = False
    for kind, name, span in declarations(text, str(source)):
        if kind != "global" or name.startswith("$"):
            continue
        line = text.rfind("\n", 0, span.start) + 1
        while groups and groups[0][0] <= line:
            hidden = groups.popleft()[1] == "Hidden"
        # Probe discovery also skips ambiguous same-line group transitions.
        if hidden or line >= stop or (strict and groups and groups[0][0] <= span.start):
            yield name, span, False, ""
            continue
        end = text.find("\n", span.end)
        comment = text[span.end:end if end >= 0 else len(text)]
        if strict and re.search(r"//\s*\[", comment) and not re.match(r"\s*//\s*\[", comment):
            # Intervening tokens or comments make the target of a control unclear.
            comment = None
        elif ";" in text[line:span.start] or "\n" in text[span.start:span.end]:
            # An apparent annotation on a shared line is ambiguous.
            comment = None if strict and re.match(r"\s*//\s*\[", comment) else ""
        yield name, span, True, comment


def _parameters(source):
    result = {}
    for name, span, visible, comment in _parameter_declarations(source):
        result.pop(name, None)
        if not visible:
            continue
        if modern_standard():
            initial = _initial(span.parse().expr)
        else:
            raw = span.text[span.start:span.end].partition("=")[2].strip().removesuffix(";").strip()
            initial = _literal(raw)
        if initial is None:
            continue
        result[name] = _control(initial, comment)
    return result


def _domain(name, item, limit, *, extend=True):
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
        if extend and initial not in values:
            if len(values) >= limit:
                raise ValueError(f"{name}: slider including its initial value exceeds --max-nodes {limit}")
            values.append(initial)
            values.sort()
        return values
    return None


def _preset_value(name, item, raw):
    initial = item["initial"]
    if type(initial) is bool and (type(raw) is bool or str(raw) in ("0", "1", "true", "false")):
        return raw is True or str(raw) in ("1", "true")
    if isinstance(initial, list):
        # VectorParameter decodes a string, never a JSON array. In particular
        # an empty field after a trailing comma invalidates the whole value.
        text = raw.replace(" ", "") if isinstance(raw, str) else ""
        parts = text[1:-1].split(",") if text.startswith("[") and text.endswith("]") else []
        if len(parts) != len(initial) or not all(re.fullmatch(NUMBER, p) for p in parts):
            return None
        return [_preset_value(name, {**item, "initial": base}, component)
                for base, component in zip(initial, parts)]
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


@dataclass(frozen=True)
class NativePreset:
    content: bytes
    name: str
    explicit: frozenset

    def arguments(self, work):
        path = work / "preset.json"
        path.write_bytes(self.content)
        return ["-p", str(path), "-P", self.name]


class UnsupportedPreset(ValueError):
    pass


def _legacy_candidates(raw):
    # The same preset text can denote a string, number, vector or Boolean.
    # The native probe below checks the type and exact binary64 value.
    if isinstance(raw, str):
        yield raw
    if type(raw) is bool or str(raw) in ("0", "1", "true", "false"):
        yield raw is True or str(raw) in ("1", "true")
    text = str(raw).strip()
    if re.fullmatch(NUMBER, text):
        yield _number(text)
    elif text.startswith("[") and text.endswith("]"):
        parts = [s.strip() for s in text[1:-1].split(",")]
        if all(re.fullmatch(NUMBER, p) for p in parts):
            yield [_number(p) for p in parts]


def _legacy_values(source, libraries, preset, row):
    """2021.01 applies presets to root assignments, including expressions.

    ParameterSet::applyParameterSet evaluates each default in an empty
    context. The guard is undef there, so the native type check sees the
    original expression. At normal evaluation time the guard is true and
    an unchanged assignment yields undef. No model geometry is executed.
    """
    project = SourceProject(source, libraries)
    assignments = project.scope(project.root).globals
    keys = [k for k in row if k in assignments and k not in preset.explicit]
    if not keys:
        return {}
    guard = "usvm_guard_" + secrets.token_hex(12)
    lines = [f"{guard}=true;"]
    choices, tests = {}, []
    for key in keys:
        if key.startswith("$"):
            raise UnsupportedPreset("Special variables in legacy presets are unsupported")
        span = assignments[key]
        tokens = (m for m in token_pattern().finditer(span.text, span.start, span.end) if m[0] == "=")
        rhs = span.text[next(tokens).end():span.end].removesuffix(";")
        lines.append(f"{key}={guard}?undef:({rhs}\n);")
        choices[key] = list(_legacy_candidates(row[key]))
        checks = "".join(f"{key}=={scad_literal(v)}?{i}:" for i, v in enumerate(choices[key], 1))
        tests.append(f"is_undef({key})?0:{checks}-1")
    lines.append(f"echo([{','.join(tests)}]);")
    with tempfile.TemporaryDirectory(prefix="usvm-preset-") as tmp:
        work = Path(tmp)
        model, output = work / "values.scad", work / "values.echo"
        model.write_text("\n".join(lines), encoding="utf-8")
        proc = subprocess.run([*native_command(), *preset.arguments(work), "-o", output, model],
                              cwd=work, capture_output=True, timeout=15)
        log = output.read_text(encoding="utf-8") if output.exists() else ""
        events = re.findall(r"^ECHO: (\[[-0-9, ]+\])$", log, re.M)
        if proc.returncode or "ERROR:" in log or len(events) != 1:
            raise UnsupportedPreset("Cannot determine legacy preset assignments")
        indices = json.loads(events[0])
    specs = {}
    for key, i in zip(keys, indices, strict=True):
        if i == 0:
            continue
        if not 1 <= i <= len(choices[key]):
            raise UnsupportedPreset(f"{key}: cannot represent the native preset value")
        specs[key] = [choices[key][i - 1]]
    return specs


def customizer_domains(source, args, explicit, libraries=()):
    if (args.preset_file is None) != (args.preset is None):
        raise ValueError("A preset requires both -p FILE and -P NAME")
    legacy = args.preset is not None and not modern_standard()
    items = _parameters(source) if not legacy or args.param_file is not None else {}
    detail = {}
    preset = None
    if args.param_file is not None:
        metadata = _read(args.param_file, "parameters", list)
        if any(not isinstance(m, dict) or not isinstance(m.get("name"), str) or "initial" not in m for m in metadata):
            raise ValueError("Invalid .param parameter")
        imported = _unique((_identifier(m["name"]), m) for m in metadata if m.get("group") != "Hidden")
        for key, meta in imported.items():
            if key not in items or meta["initial"] != items[key]["initial"] or (
                    isinstance(meta["initial"], bool) != isinstance(items[key]["initial"], bool)):
                raise ValueError(f"{key}: .param initial value does not match a SCAD parameter")
        if args.preset is None:
            items = imported
        detail["parameters"] = str(args.param_file.resolve())
    specs = {}
    if args.preset is not None:
        content = args.preset_file.read_bytes()
        data = json.loads(content.decode("utf-8"), object_pairs_hook=_unique,
                          parse_int=lambda token: -0.0 if token == "-0" else int(token))
        if not isinstance(data, dict) or not isinstance(data.get("parameterSets"), dict):
            raise ValueError(f"{args.preset_file}: invalid parameterSets")
        sets = data["parameterSets"]
        name = args.preset
        if modern_standard():
            sets = _unique((unicodedata.normalize("NFC", k), v) for k, v in sets.items())
            name = unicodedata.normalize("NFC", name)
        if not isinstance(sets.get(name), dict):
            raise ValueError(f"Missing or invalid Customizer preset: {name}")
        row = _unique((_identifier(k), v) for k, v in sets[name].items())
        # OpenSCAD applies -p *after* -D. Remove only explicit keys, including
        # those made eligible as literals by the command-line assignment.
        overrides = row.keys() & explicit.keys()
        if overrides:
            for key in list(sets[name]):
                if _identifier(key) in overrides:
                    del sets[name][key]
            content = json.dumps(data, ensure_ascii=False, allow_nan=False).encode("utf-8")
        preset = NativePreset(content, args.preset, frozenset(explicit))
        if legacy:
            specs = _legacy_values(source, libraries, preset, row)
        else:
            for key in row:
                if key in items and key not in explicit:
                    value = _preset_value(key, items[key], row[key])
                    if value is not None:
                        specs[key] = [value]
        detail.update(preset=name, file=str(args.preset_file.resolve()), ignored=sorted(row.keys() - specs.keys() - overrides))
    else:
        overrides = explicit.keys() & items.keys()
        limit = getattr(args, "max_nodes", None) or 150_000
        for key, item in items.items():
            if key in explicit:
                continue
            domain = _domain(key, item, limit)
            if domain is not None:
                specs[key] = domain
        detail["implicitStep"] = [k for k in specs if "min" in items[k] and "step" not in items[k]]
    detail["overrides"] = sorted(overrides)
    return specs | explicit, detail, preset
