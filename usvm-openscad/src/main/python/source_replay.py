"""Recheck a symbolic witness using the original OpenSCAD files and the native CLI."""

import math
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import time


from scad_profile import native_command, standard
from openscad_parser.tokens_2021 import identifier_name, is_identifier


_ASSERTION = re.compile(r"ERROR: Assertion .* failed(?:: .*)? in file ([^\n]+), line (\d+)", re.S)
_LOAD_FAILURE = re.compile(
    r"can't open|cannot open|could not open|unable to open|can't read|cannot find|can't find|"
    r"not found|ignoring unknown (?:module|function)", re.I,
)


def _identifier(value):
    if not is_identifier(value):
        raise ValueError(f"Invalid OpenSCAD identifier: {value!r}")
    return identifier_name(value)


def _literal(value):
    """Serialize data as a single OpenSCAD expression, including undef inside vectors."""
    if value is None:
        return "undef"
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, str):
        escapes = {'"': r'\"', "\\": r"\\", "\n": r"\n", "\r": r"\r", "\t": r"\t"}
        if any(ord(c) < 32 and c not in escapes for c in value):
            raise ValueError("Unsupported control character in an OpenSCAD string")
        return '"' + "".join(escapes.get(c, c) for c in value) + '"'
    if isinstance(value, (int, float)) and math.isfinite(value):
        return repr(value)
    if isinstance(value, list):
        return "[" + ",".join(_literal(item) for item in value) + "]"
    raise ValueError(f"Unsupported OpenSCAD literal: {value!r}")


def _dependencies(depfile):
    # OpenSCAD 2021.01 writes one absolute dependency per continued makefile line.
    # Do not split on whitespace; spaces in a filename are escaped by the exporter.
    paths = set()
    for line in depfile.read_text(encoding="utf-8").splitlines()[1:]:
        if not line.startswith("\t"):
            raise ValueError("Unexpected OpenSCAD dependency file")
        name = line[1:].removesuffix(" \\").replace("\\ ", " ")
        path = Path(name)
        if not path.is_absolute():
            raise ValueError("Expected absolute OpenSCAD dependency")
        paths.add(path.resolve())
    return paths


def _matching_files(name, dependencies, cwd):
    reported = Path(name)
    if reported.is_absolute():
        matches = dependencies & {reported.resolve()}
    elif ".." in reported.parts:
        # In a module reached through use, OpenSCAD 2021.01 can report an
        # included file relative to the module's source directory. Only
        # loaded files are eligible. Ambiguity across bases fails closed.
        bases = {p.parent for p in dependencies}
        bases.add(cwd)
        matches = set()
        for base in bases:
            try:
                candidate = (base / reported).resolve(strict=True)
            except (FileNotFoundError, NotADirectoryError):
                continue
            except (OSError, RuntimeError):
                # A broken search (including a symlink loop on older Python)
                # cannot establish uniqueness, even after a successful hit.
                return set()
            if candidate in dependencies:
                matches.add(candidate)
    else:
        # For runtime errors 2021.01 often prints only the basename, even in
        # another library. That spelling must identify one loaded file uniquely.
        matches = {p for p in dependencies if p.parts[-len(reported.parts):] == reported.parts}
    return matches


def _matches_file(name, expected, dependencies, cwd):
    return _matching_files(name, dependencies, cwd) == {expected}


def _use_diagnostics(lines, expected, dependencies, cwd, *, quiet):
    """Remove only verified dependency errors and matching lost-function warnings."""
    from peg_machine import SYNTAX_ERROR

    allowed = {(Path(item["origin"]), item["line"]) for item in expected["syntaxErrors"]}
    missing = expected.get("missingUse")
    if missing and Path(missing["origin"]) not in dependencies:
        return None
    saw_missing = False
    seen = set()
    warned = False
    consumed = 0
    # A multiline echo or assertion may contain arbitrary lines. Only trust
    # the uninterrupted diagnostic prefix before any such output.
    for line in lines:
        error = SYNTAX_ERROR.fullmatch(line)
        if missing and not quiet and line == f"WARNING: Can't open library '{missing['path']}'.":
            saw_missing = True
        elif error:
            path = (cwd / error[1]).resolve()
            location = (path, int(error[2]))
            if path not in dependencies or location not in allowed:
                return None
            seen.add(location)
        else:
            warning = re.fullmatch(r"WARNING: Ignoring unknown function '([^']+)' in file (.+), line ([0-9]+)", line)
            if quiet or not warning:
                break
            if not any(call["name"] == warning[1] and call["line"] == int(warning[3])
                       and _matches_file(warning[2], Path(call["origin"]), dependencies, cwd)
                       for call in expected["unavailableCalls"]):
                return None
            warned = True
        consumed += 1
    if seen != allowed or (not quiet and (not warned or (missing and not saw_missing))):
        return None
    return lines[consumed:]


def _unconfirmed(reason, diagnostics=(), *, checked=False):
    result = {"status": "unconfirmed", "reason": reason, "diagnostics": list(diagnostics)}
    if checked:
        # Only a completed replay can exclude this input from a follow-up search.
        result["checked"] = True
    return result


def _unique_assertion(source, line, offset):
    # OpenSCAD reports no column. A second assertion on the same line
    # cannot be responsible if it has exactly one argument, literal true.
    # Keep every other possible site, including repeated identical calls.
    from peg_machine import read_source, _syntax_tokens

    text = read_source(source, allow_invalid_strings=True)
    lines = text.split("\n")
    start = sum(len(value) + 1 for value in lines[:line-1])
    end = start + len(lines[line-1]) if 1 <= line <= len(lines) else start
    tokens = _syntax_tokens(text)
    sites = [i for i, token in enumerate(tokens) if token[0] == "assert" and start <= token.start() < end]
    if len(sites) <= 1:
        return bool(sites)
    possible = [tokens[i].start() for i in sites if
                [t[0] for t in tokens[i+1:i+4]] != ["(", "true", ")"]]
    return possible == [offset]


# A conversion warning can itself contain multi-line user text. Trust
# subsequent lines only after messages with no free-form arguments, from
# actual dependencies. The first other line may match, then scanning stops.
_SIMPLE_WARNING = re.compile(
    r'(?:DEPRECATED: Variable names starting with digits \("[0-9]\w*"\) will be removed in future releases\.'
    r'|WARNING: (?:undefined operation|operation undefined) \(\w+ [-+*/%^<>]=? \w+\)'
    r'|WARNING: Ignoring unknown variable "[\w$]+"'
    r'|WARNING: variable [\w$]+ not specified as parameter'
    r"|WARNING: Ignoring unknown variable '[\w$]+'"
    r'|WARNING: (?:min|max|len)\(\) parameter could not be converted'
    r'(?:: argument \d+: expected (?:number|string), found undefined \(undef\))?)'
    r' in file (.+), line [0-9]+'
)


def _warning_prefix(lines, loaded, cwd):
    if any(len(str(path).splitlines()) != 1 for path in loaded):
        return
    for line in lines:
        yield line
        match = _SIMPLE_WARNING.fullmatch(line)
        if not match or len(_matching_files(match[1], loaded, cwd)) != 1:
            break


def _operand_warning(position, lines, loaded, cwd):
    """Check existence of this family of diagnostics on the predicted line."""
    from peg_machine import OPERAND_CHECKS

    if not isinstance(position, dict):
        return _unconfirmed("Missing operator position")
    op, types = position.get("operator"), position.get("operandTypes")
    origin, line = position.get("origin"), position.get("line")
    if (not isinstance(origin, str) or type(line) is not int or line <= 0 or Path(origin) not in loaded
            or not isinstance(op, str) or op not in OPERAND_CHECKS["all"]
            or not isinstance(types, list) or len(types) != (1 if op == "len" else 2)
            or any(t not in ("undefined", "number", "string", "bool", "vector", "range", "function", "object")
                   for t in types)):
        return _unconfirmed("Invalid operation or source location")
    site = {"origin": origin, "line": line, "operator": op}
    if op == "len":
        if types[0] in ("string", "vector", "object"):
            return _unconfirmed("Expected an invalid len operand")
        message = "len() parameter could not be converted"
        if standard() != "2021.01":
            arg = position.get("argument")
            if not isinstance(arg, str):
                return _unconfirmed("Missing len argument")
            message += f": argument 0: expected string, found {types[0]} ({arg})"
            site.update(argument=arg, operandTypes=types)
    else:
        if "undefined" not in types:
            return _unconfirmed("Expected an undefined operand")
        both = types == ["undefined", "undefined"]
        label = "operation undefined" if both and op in OPERAND_CHECKS["ordering"] else "undefined operation"
        message = f"{label} ({types[0]} {op} {types[1]})"
        site.update(operandTypes=types)
    prefix, suffix = f"WARNING: {message} in file ", f", line {line}"
    for diagnostic in _warning_prefix(lines, loaded, cwd):
        if (diagnostic.startswith(prefix) and diagnostic.endswith(suffix)
                and _matches_file(diagnostic[len(prefix):-len(suffix)], Path(origin), loaded, cwd)):
            # One line can contain several identical operators. The native
            # program gives no column, so never claim an exact subexpression.
            return {"status": "confirmed", "reason": "operand_warning", "source": site,
                    "diagnostics": [diagnostic], "precision": "line"}
    return _unconfirmed("Missing or ambiguous native operand diagnostic", checked=True)


def _primitive_warning(position, lines, loaded, cwd):
    from peg_machine import read_source, _syntax_tokens

    if not isinstance(position, dict):
        return _unconfirmed("Missing primitive call position")
    name, argument = position.get("primitive"), position.get("argument")
    origin, line = position.get("origin"), position.get("line")
    if (name not in ("translate", "cube", "square") or not isinstance(argument, str)
            or not isinstance(origin, str) or type(line) is not int or line <= 0 or Path(origin) not in loaded):
        return _unconfirmed("Missing primitive argument or its source file")
    source = Path(origin)
    if name == "translate":
        conversion = f"translate({argument}) parameter to a vec3 or vec2 of numbers"
    else:
        size = 3 if name == "cube" else 2
        conversion = f"{name}(size={argument}, ...) parameter to a number or a vec{size} of numbers"
    prefix = "WARNING: Unable to convert " + conversion + " in file "
    suffix = f", line {line}"
    for diagnostic in _warning_prefix(lines, loaded, cwd):
        if not diagnostic.startswith(prefix) or not diagnostic.endswith(suffix):
            continue
        filename = diagnostic[len(prefix):-len(suffix)]
        if not _matches_file(filename, source, loaded, cwd):
            continue
        # No native column. Two invocations of this primitive on one
        # physical line are ambiguous even if their arguments differ.
        text = read_source(source, allow_invalid_strings=True)
        physical = text.split("\n")
        if line > len(physical):
            break
        start = sum(len(value) + 1 for value in physical[:line-1])
        end = start + len(physical[line-1])
        sites = [token.start() for token in _syntax_tokens(text)
                 if token[0] == name and start <= token.start() < end]
        if sites != [position.get("startOffset")]:
            return _unconfirmed("Native line does not uniquely identify the primitive", [diagnostic], checked=True)
        return {"status": "confirmed", "reason": "primitive_argument", "diagnostics": [diagnostic],
                "source": {"origin": origin, "line": line, "primitive": name, "argument": argument}}
    return _unconfirmed("Native primitive warning differs or is ambiguous", checked=True)


def replay(source, inputs, analysis, *, libraries=(), function=None, contract=None, module=None, timeout=30,
           final_render=False, use_diagnostics=None, preset=None, entry_owner=None):
    """Replay one candidate. Source positions in analysis use canonical absolute origins."""
    deadline = time.monotonic() + timeout
    if analysis.get("status") != "candidate":
        return _unconfirmed("Expected a candidate")
    reason = analysis.get("reason")
    if reason not in ("assertion", "postcondition", "primitive_argument", "operand_warning") or (reason == "postcondition" and contract is None):
        return _unconfirmed("No corresponding native assertion or Boolean contract")

    try:
        from peg_machine import entry_file, library_paths

        source = Path(source).resolve(strict=True)
        if sum(entry is not None for entry in (function, contract, module)) > 1:
            return _unconfirmed("Conflicting entry points")
        roots = library_paths(source, libraries)
        env = os.environ | {"LC_ALL": "C", "OPENSCADPATH": os.pathsep.join(map(str, roots))}
        overrides = {_identifier(k): _literal(v) for k, v in inputs.items()
                     if preset is None or k in preset.explicit}
        with tempfile.TemporaryDirectory(prefix="usvm-openscad-") as tmp:
            work = Path(tmp)
            native_input = source
            defs = preset.arguments(work) if preset is not None else []
            marker = "USVM_POSTCONDITION_" + secrets.token_hex(16)
            target = next((v for v in (function, contract, module) if v is not None), None)
            if target is None:
                for name, expr in overrides.items():
                    defs.extend(("-D", f"{name}={expr}"))
            else:
                # A wrapper cannot call a function through transitive use. Load
                # the translation unit that exports it, preserving include scope.
                kind = "module" if module is not None else "function"
                owner = entry_owner or entry_file(source, kind, target, libraries, deadline=deadline)
                if any(ch in str(owner) for ch in ">\r\n"):
                    return _unconfirmed("Source path cannot be represented in a use directive")
                args = ",".join(f"{key}={value}" for key, value in overrides.items())
                call = f"{_identifier(target)}({args})"
                if contract is not None:
                    # OpenSCAD equality is type sensitive. Only the Boolean false
                    # reaches this unique assertion, even if the function returns undef.
                    action = f'assert({call} != false, "{marker}");'
                elif function is not None:
                    action = f"echo({call});"
                else:
                    action = call + ";"
                native_input = work / "witness.scad"
                native_input.write_text(f"use <{owner}>\n{action}\n", encoding="utf-8")

            depfile = work / "loaded.d"
            command = native_command()
            if final_render:
                command.append("--render=true")
            command.extend(["-o", work / "result.csg", "-d", depfile, *defs, native_input])

            def invoke(quiet):
                result = subprocess.run(
                    [command[0], *(["--quiet"] if quiet else []), *command[1:]],
                    cwd=work, env=env, capture_output=True, text=True, errors="replace",
                    timeout=max(0.0, deadline - time.monotonic()),
                )
                # Flex echoes unmatched backslashes in string literals to stdout
                # even in quiet mode. They are separate from assertion diagnostics.
                stdout = result.stdout
                if quiet and not stdout.strip("\\"):
                    stdout = ""
                return result.returncode, (result.stderr + stdout).splitlines()

            # Normal mode exposes load failures, including warnings that return 0.
            # Quiet mode removes all user echo (even multiline text resembling an
            # error) so confirmation is based exclusively on native diagnostics.
            code, normal = invoke(False)
            if use_diagnostics:
                normal = _use_diagnostics(normal, use_diagnostics, _dependencies(depfile), work, quiet=False)
                if normal is None:
                    return _unconfirmed("Native library errors or unavailable function calls differ")
            diagnostics = [line for line in normal if line.startswith(("WARNING:", "DEPRECATED:", "ERROR:"))]
            if code or any((line.startswith("WARNING:") and _LOAD_FAILURE.search(line)) or
                           (line.startswith("ERROR:") and not line.startswith("ERROR: Assertion "))
                           for line in diagnostics):
                return _unconfirmed("Native execution failed or a dependency could not be loaded", diagnostics)

            if reason == "operand_warning":
                return _operand_warning(analysis.get("source"), normal, _dependencies(depfile), work)

            if reason == "primitive_argument":
                return _primitive_warning(analysis.get("source"), normal, _dependencies(depfile), work)

            code, lines = invoke(True)
            if use_diagnostics:
                lines = _use_diagnostics(lines, use_diagnostics, _dependencies(depfile), work, quiet=True)
                if lines is None:
                    return _unconfirmed("Quiet replay did not reproduce the expected library errors")
            diagnostic = "\n".join(lines)
            if (code or any(line.startswith(("ERROR:", "WARNING:", "TRACE:")) for line in lines[1:])
                    or not (match := _ASSERTION.fullmatch(diagnostic))):
                return _unconfirmed("Native execution did not report the predicted assertion", diagnostics,
                                    checked=code == 0 and not lines)
            filename, line = match[1], int(match[2])
            loaded = _dependencies(depfile)
            if reason == "postcondition":
                expected, expected_line = native_input, 2
                if f'failed: "{marker}" in file ' not in diagnostic:
                    return _unconfirmed("The Boolean contract did not return false", diagnostics, checked=True)
            else:
                pos = analysis.get("source")
                if not isinstance(pos, dict) or not isinstance(pos.get("origin"), str) or type(pos.get("line")) is not int:
                    return _unconfirmed("Missing source position for the symbolic assertion")
                expected, expected_line = Path(pos["origin"]), pos["line"]
                if not expected.is_absolute():
                    return _unconfirmed("Expected a canonical absolute assertion origin")

            if expected_line != line or not _matches_file(filename, expected.resolve(), loaded, work):
                return _unconfirmed("Native assertion location differs or is ambiguous", diagnostics, checked=True)
            if reason == "postcondition":
                return {"status": "confirmed", "reason": "postcondition", "observed": False}
            if not _unique_assertion(expected, line, pos.get("startOffset")):
                return _unconfirmed("Native line does not uniquely identify the assertion", diagnostics, checked=True)
            return {"status": "confirmed", "reason": "assertion", "source": {"origin": str(expected), "line": line},
                    "diagnostics": [diagnostic]}
    except subprocess.TimeoutExpired:
        return _unconfirmed("Native replay timed out")
    except (OSError, ValueError, OverflowError) as error:
        return _unconfirmed(str(error))
