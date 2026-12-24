"""Lower pinned BelfrySCAD PEG declarations to the finite-domain machine IR.

The lexical index finds complete top-level declarations in the include/use closure.
Includes are expanded before indexing. PEG parses individual declarations,
and source positions are mapped back to the physical files. Unsupported constructs remain explicit instructions on their own paths.
"""

from bisect import bisect_right
from contextlib import redirect_stdout
from dataclasses import dataclass, replace
from pathlib import Path
import argparse
import base64
import hashlib
import json
import math
import os
import re
import subprocess
import sys
import tempfile
import time


from openscad_parser.tokens_2021 import identifier_name, identifier_pattern, is_identifier, number_pattern, modern as modern_standard


def token_pattern():
    return re.compile(
        r'\s+|//[^\n]*|/\*.*?\*/|"(?:\\.|[^"\\])*"|' + number_pattern() + '|' + identifier_pattern() + r'|.', re.S
    )


def enabled(feature):
    return feature in os.environ.get("USVM_OPENSCAD_ENABLE", "").split(",")


BINARY = dict(
    BitwiseAndOp="&",
    BitwiseOrOp="|",
    BitwiseShiftLeftOp="<<",
    BitwiseShiftRightOp=">>",
    AdditionOp="+",
    SubtractionOp="-",
    MultiplicationOp="*",
    DivisionOp="/",
    ModuloOp="%",
    ExponentOp="^",
    LogicalAndOp="&&",
    LogicalOrOp="||",
    EqualityOp="==",
    InequalityOp="!=",
    LessThanOp="<",
    LessThanOrEqualOp="<=",
    GreaterThanOp=">",
    GreaterThanOrEqualOp=">=",
)
BUILTINS = set(
    "abs ceil floor round sqrt exp ln log pow sin cos tan asin acos atan atan2 sign min max len str norm version_num "
    "is_undef is_bool is_num is_string is_list is_function concat lookup search rands ord chr cross parent_module".split()
)


def lit(value):
    return ["lit", value]


_BAD_BYTE = re.compile(r"[\udc80-\udcff]")


def read_source(path, snapshot=None, *, allow_invalid_strings=False):
    # OpenSCAD keeps a literal CR inside a quoted string and drops LF.
    # Universal newline translation would change the program before parsing.
    raw = path.read_bytes()
    if snapshot is not None:
        snapshot.record(path, raw)
    try:
        return raw.decode("utf-8")
    except UnicodeDecodeError:
        # Both native lexers accept a standalone Latin-1 NBSP as whitespace.
        # Do not silently repair malformed strings or transparently recode files.
        text = raw.decode("utf-8", errors="surrogateescape")
        tokens = []
        for match in token_pattern().finditer(text):
            token = match[0]
            if token.startswith('"') and _BAD_BYTE.search(token):
                # Keep every byte for position tracking and the ord-only
                # check after lexical names have been resolved.
                if not allow_invalid_strings or not token.endswith('"') or re.search(r'[\\\n\r\x00]', token):
                    raise
            else:
                token = token.replace("\udca0", "\u00a0")
                if _BAD_BYTE.search(token):
                    raise
            tokens.append(token)
        return "".join(tokens)


def _ord_characters(text):
    """Split an invalid literal as g_utf8_next_char does during SCAD iteration."""
    raw = text.encode("utf-8", "surrogateescape")
    result = []
    offset = 0
    while offset < len(raw):
        lead = raw[offset]
        width = 1 if lead < 0xc0 or lead >= 0xfe else 8 - (lead ^ 255).bit_length()
        end = offset + width
        if end > len(raw):
            raise ValueError("Truncated UTF-8 sequence in string iterator")
        try:
            result.append(raw[offset:end].decode("utf-8"))
        except UnicodeDecodeError:
            # ord() returns undef for both a malformed group and undef.
            result.append(None)
        offset = end
    return result


def _lower_invalid_strings(program):
    # Native ord validates the entire byte string. An invalid literal can
    # stand for undef only if every consumer is that resolved builtin.
    invalid_globals = set()
    other_reads = set()
    replacements = {}
    pending = [(program, [])]
    while pending:
        node, parent = pending.pop()
        if isinstance(node, dict):
            pending.extend((item, []) for item in node.values())
        elif isinstance(node, (list, tuple)) and node:
            if len(node) == 2 and node[0] == "var" and isinstance(node[1], str) and parent[:2] != ["op", "ord"]:
                other_reads.add(node[1])
            if len(node) == 2 and node[0] == "lit" and isinstance(node[1], str) and _BAD_BYTE.search(node[1]):
                if (len(parent) == 4 and parent[0] == "for" and parent[2] is node
                        and parent[3] == ["vec", ["op", "ord", ["var", parent[1]]]]):
                    value = _ord_characters(node[1])
                elif parent[:2] == ["op", "ord"]:
                    value = None
                elif len(parent) == 2 and isinstance(parent[0], str) and parent[0].startswith("$#global:"):
                    invalid_globals.add(parent[0])
                    value = None
                else:
                    raise ValueError("Invalid UTF-8 string outside ord()")
                if replacements.setdefault(id(node), (node, value))[1] != value:
                    raise ValueError("Invalid UTF-8 string with conflicting uses")
            else:
                pending.extend((item, node) for item in node)
        elif isinstance(node, str) and _BAD_BYTE.search(node):
            raise ValueError("Invalid UTF-8 outside an ord() operand")
    if invalid_globals & other_reads:
        raise ValueError("Invalid UTF-8 global used outside ord()")
    for node, value in replacements.values():
        node[1] = value


def string_value(raw):
    """Decode the string tokens recognized by the OpenSCAD 2021.01 lexer."""
    escapes = {"n": "\n", "r": "\r", "t": "\t", '"': '"', "\\": "\\"}

    def replace(match):
        token = match[0]
        if token.endswith("\n"):
            return ""
        escape = token[1:]
        if len(escape) > 1:
            code = int(escape[1:], 16)
            return chr(code) if 0 < code <= 0x10ffff and not 0xd800 <= code <= 0xdfff else " "
        # An unmatched backslash is emitted on the native lexer output stream.
        # Only its following character is part of the string value.
        return escapes.get(escape, escape)

    return re.sub(r"\\(?:x[0-7][0-9a-fA-F]|u[0-9a-fA-F]{4}|U[0-9a-fA-F]{6}|[\s\S])|\n", replace, raw)


def literal_expression(node):
    kind = type(node).__name__
    if kind == "StringLiteral":
        return lit(string_value(node.val))
    if kind in ("NumberLiteral", "BooleanLiteral"):
        return lit(node.val)
    if kind == "UndefinedLiteral":
        return lit(None)
    return None


def pure_value(expr):
    """The unused result of these operations cannot conceal a call or a check."""
    if expr[0] in ("lit", "var"):
        return True
    # Even a discarded seed or a length-only observation advances rands.
    if expr[0] == "op" and expr[1] in ("rands", "rands_dev", "rands_length", "rands_dev_length"):
        return False
    # A conditional is independent of special bindings only when its
    # condition and BOTH branches are safe, including the untaken one.
    return expr[0] in ("op", "vec", "if") and all(
        pure_value(arg) for arg in expr[2 if expr[0] == "op" else 1 :]
    )


def _syntax_tokens(text, start=0, end=None):
    return [token for token in token_pattern().finditer(text, start, len(text) if end is None else end)
            if not token[0].isspace() and token[0] != "\ufeff" and not token[0].startswith(("//", "/*"))]


def _legacy_commas(text):
    # parser.y 2021 permits extra separators and empty argument prefixes.
    # A leading comma before a vector element is invalid. Commas by themselves
    # inside brackets spell an empty vector. Native validation still checks
    # each production, including disallowed trailing commas in calls.
    if "," not in text or not re.search(r"[,(\[]\s*,|/[*/]", text):
        return text
    tokens = _syntax_tokens(text)
    chars = list(text)
    i = 0
    while i < len(tokens):
        if tokens[i][0] != ",":
            i += 1
            continue
        start = i
        while i < len(tokens) and tokens[i][0] == ",":
            i += 1
        previous = tokens[start - 1][0] if start else None
        if previous != "(" and not (previous == "[" and i < len(tokens) and tokens[i][0] == "]"):
            start += 1
        for token in tokens[start:i]:
            chars[token.start()] = " "
    return "".join(chars)


def _parse_nested_vectors(text, origin):
    """Retry deep singleton vector chains without raising Python's recursion limit."""
    from openscad_parser.ast import getASTfromString
    from openscad_parser.ast.nodes import ASTNode, ListComprehension

    tokens = _syntax_tokens(text)
    stack, closing = [], {}
    for i, token in enumerate(tokens):
        if token[0] == "[":
            stack.append(i)
            if len(stack) > 256:
                raise ValueError(f"Vector nesting exceeds 256 levels in {origin} at offset {token.start()}")
        elif token[0] == "]" and stack:
            closing[stack.pop()] = i
    chars = list(text)
    chains = {}
    for start in sorted(closing):
        if closing[start] == closing.get(start - 1, -1) - 1:
            continue
        end = start
        while closing.get(end + 1) == closing[end] - 1:
            end += 1
        if end - start < 3:
            continue
        # Leave the first bracket (possibly indexing), a wrapper and the
        # innermost expression intact, including any range or comprehension.
        chain = []
        for i in range(start + 2, end):
            left, right = tokens[i].start(), tokens[closing[i]].start()
            chars[left] = chars[right] = " "
            chain.append((left, right + 1))
        chains[tokens[start + 1].start()] = chain
    if not chains:
        raise ValueError(f"PEG syntax depth exceeded in {origin}")
    nodes = getASTfromString("".join(chars), origin=origin)
    pending = list(nodes or [])
    while pending:
        node = pending.pop()
        if isinstance(node, list):
            pending.extend(node)
        elif isinstance(node, ASTNode):
            pending.extend(vars(node).values())
            if isinstance(node, ListComprehension) and node.position.start_offset in chains:
                for start, end in reversed(chains.pop(node.position.start_offset)):
                    position = replace(node.position, line=1 + text.count("\n", 0, start),
                                       column=start - text.rfind("\n", 0, start), start_offset=start, end_offset=end)
                    node.elements = [ListComprehension(position=position, elements=node.elements)]
    if chains:
        raise ValueError(f"Could not restore nested vector positions in {origin}")
    return nodes


def _literal_table(text, origin):
    """Recognize an entire data declaration or defer it unchanged to the PEG."""
    from openscad_parser.ast.nodes import Assignment, Identifier, ListComprehension, NumberLiteral, StringLiteral, UnaryMinusOp
    from openscad_parser.ast.source_map import SourceMap
    from openscad_parser.tokens_2021 import number_value

    # The general scanner also skips comments and non-grammar whitespace.
    # Leave those, escaped strings and nontrivial identifier spelling to PEG.
    head = re.match(r"([A-Za-z_][A-Za-z_0-9]*)\s*=\s*(?=\[)", text)
    if not head or not text.endswith(";") or re.search(r"\\|/[*/]|\ufeff|[^\S \r\n\t]", text):
        return None
    if head[1] in {"use", "include", "module", "function", "if", "else", "for", "intersection_for",
                   "let", "assert", "echo", "render", "each", "true", "false", "undef"}:
        return None
    positions = SourceMap()
    positions.add_origin(origin, text)
    location = positions.get_location
    tokens = iter(_syntax_tokens(text, head.end()))
    number = re.compile(number_pattern())

    def vector(opening, depth):
        # The usual nested-vector retry and its depth diagnostics remain in PEG.
        if depth > 8:
            return None
        items = []
        token = next(tokens)
        while token[0] != "]":
            if token[0] == "[":
                item = vector(token, depth + 1)
                if item is None:
                    return None
            elif token[0].startswith('"') and len(token[0]) >= 2:
                item = StringLiteral(position=location(*token.span()), val=token[0][1:-1])
            else:
                sign = token if token[0] == "-" else None
                if sign:
                    token = next(tokens)
                if not number.fullmatch(token[0]):
                    return None
                item = NumberLiteral(position=location(*token.span()), val=number_value(token[0]))
                if sign:
                    item = UnaryMinusOp(position=location(sign.start(), token.end()), expr=item)
            items.append(item)
            token = next(tokens)
            if token[0] == "]":
                break
            if token[0] != ",":
                return None
            token = next(tokens)
        return ListComprehension(position=location(opening.start(), token.end()), elements=items)

    try:
        value = vector(next(tokens), 1)
        if value is None or next(tokens)[0] != ";" or next(tokens, None) is not None:
            return None
    except StopIteration:
        return None
    name = Identifier(position=location(*head.span(1)), name=head[1])
    return Assignment(position=location(0, len(text)), name=name, expr=value)


class IncludeMap:
    """Map a translation unit back to physical source runs between include directives."""

    def __init__(self, pieces):
        self.starts = []
        self.pieces = []
        parts = []
        offset = 0
        for origin, text, start, end in pieces:
            if start == end:
                continue
            self.starts.append(offset)
            self.pieces.append((origin, text, start, end))
            parts.append(text[start:end])
            # Native lexers switch input buffers. Adjacent tokens must not
            # coalesce, and a line comment in one file ends at its EOF.
            offset += end - start + 1
        self.text = "\n".join(parts)

    def locate(self, start):
        index = bisect_right(self.starts, start) - 1
        origin, text, base, end = self.pieces[index]
        return origin, text, base + start - self.starts[index], end

    def span(self, start, end):
        origin, text, offset, limit = self.locate(start)
        if offset + end - start <= limit:
            # Keep standalone declarations shareable across translation units.
            return Slice(origin, text, offset, offset + end - start)
        return Slice(origin, self.text, start, end, mapping=self)


@dataclass
class Slice:
    origin: str
    text: str
    start: int
    end: int
    expansion: int = 0
    mapping: IncludeMap | None = None

    def node_origin(self, node):
        if self.mapping is None:
            return self.origin
        return self.mapping.locate(self.start + node.position.start_offset)[0]

    def call_origin(self, node):
        # The modern parser captures the resource directory at the end
        # of the argument list, before the module's child or semicolon.
        if self.mapping is None:
            return self.origin
        depth = 0
        pos = node.position
        for token in token_pattern().finditer(self.text, self.start + pos.start_offset, self.start + pos.end_offset):
            if token[0] == "(":
                depth += 1
            elif token[0] == ")":
                depth -= 1
                if depth == 0:
                    return self.mapping.locate(token.start())[0]
        raise ValueError("Cannot locate the end of an OpenSCAD asset call")

    def position(self, node):
        pos = node.position
        offset = self.start + pos.start_offset
        origin, text, limit = self.origin, self.text, self.end
        if self.mapping is not None:
            # A source position names one file. For a node crossing a
            # boundary, report its first contiguous physical run.
            origin, text, offset, limit = self.mapping.locate(offset)
        return {
            "origin": origin,
            "line": text.count("\n", 0, offset) + 1,
            "column": offset - text.rfind("\n", 0, offset),
            "startOffset": offset,
            "endOffset": min(limit, offset + pos.end_offset - pos.start_offset),
        }

    def parse(self, parsers=None):
        from openscad_parser import getOpenSCADParser
        from openscad_parser.ast import SourceMap, getASTfromString, parse_ast
        from openscad_parser.grammar import _STRICT_COMMAS

        # The pinned PEG parser prints syntax diagnostics to stdout.
        with redirect_stdout(sys.stderr):
            fragment = self.text[self.start:self.end]
            if not modern_standard():
                fragment = _legacy_commas(fragment)
            if len(fragment) >= 256:
                table = _literal_table(fragment, self.origin)
                if table is not None:
                    return table
            try:
                if parsers is None:
                    nodes = getASTfromString(fragment, origin=self.origin)
                else:
                    # Reuse the grammar only within this project. Arpeggio
                    # clears its memo tables on parse, but retains comments.
                    mode = modern_standard(), _STRICT_COMMAS.get()
                    if mode not in parsers:
                        parsers[mode] = getOpenSCADParser()
                    parser = parsers[mode]
                    positions = SourceMap()
                    positions.add_origin(self.origin, fragment)
                    try:
                        nodes = parse_ast(parser, fragment, source_map=positions)
                    finally:
                        parser.comments.clear()
                        parser.parse_tree = None
            except RecursionError:
                if parsers is not None:
                    parsers.clear()
                nodes = _parse_nested_vectors(fragment, self.origin)
        if not isinstance(nodes, list) or len(nodes) != 1:
            raise ValueError(
                f"PEG could not parse declaration in {self.origin} at offset {self.start}"
            )
        return nodes[0]


def declarations(text, origin, *, statements=False, start=0, end=None, mapping=None):
    """Yield directives and top-level declarations, ignoring braces inside comments/strings."""
    tokens = _syntax_tokens(text, start, end)
    i = 0
    while i < len(tokens):
        first = tokens[i][0]
        if (
            first in {"include", "use"}
            and i + 1 < len(tokens)
            and tokens[i + 1][0] == "<"
        ):
            close = next((j for j in range(i + 2, len(tokens)) if tokens[j][0] == ">"), None)
            if close is None:
                raise ValueError(f"Unterminated {first} directive in {origin} at offset {tokens[i].start()}")
            directive = mapping.span(tokens[i].start(), tokens[close].end()) if mapping else None
            yield first, text[tokens[i + 1].end() : tokens[close].start()], directive
            i = close + 1
            continue
        depth = 0
        j = i
        while j < len(tokens):
            item = tokens[j][0]
            if item in ("(", "{", "["):
                depth += 1
            elif item in (")", "}", "]"):
                depth -= 1
            j += 1
            if depth == 0 and item in (";", "}"):
                if j < len(tokens) and tokens[j][0] == "else":
                    continue
                break
        if i + 1 < j:
            left, right = tokens[i].start(), tokens[j - 1].end()
            span = mapping.span(left, right) if mapping else Slice(origin, text, left, right)
            if first == "{" and statements and item == "}":
                yield from declarations(text, origin, statements=True,
                                        start=tokens[i].end(), end=tokens[j - 1].start(), mapping=mapping)
            elif first in {"function", "module"}:
                yield first, identifier_name(tokens[i + 1][0]), span
            elif tokens[i + 1][0] == "=":
                yield "global", identifier_name(first), span
            elif statements:
                yield "statement", None, span
        i = j


SYNTAX_ERROR = re.compile(r"ERROR: Parser error: syntax error in file (.+), line ([0-9]+)")


def validate_sources(root, paths, search_dirs, *, diagnose_use_errors=False, units=None, missing=None, deadline=None,
                     fonts=()):
    from scad_profile import native_command

    # A use-only probe asks OpenSCAD to parse the entire dependency closure
    # while leaving top-level geometry unevaluated. A parser error in an
    # imported file can produce exit status 0 and still invalidate the input.
    if any(any(ch in path for ch in ">\r\n") for path in paths):
        raise ValueError("Cannot encode entry path in an OpenSCAD use directive")
    with tempfile.TemporaryDirectory() as tmp:
        probe = Path(tmp) / "syntax.scad"
        # Include files are parsed in their enclosing translation unit.
        # Probe root and use targets once, with a dependency manifest to
        # ensure OpenSCAD actually loaded the full indexed closure.
        compact = units is not None and len(units) < len(paths)
        entries = units if compact else paths
        manifest = Path(tmp) / "loaded.d"
        probe.write_text("".join(f"use <{path}>\n" for path in entries), encoding="utf-8")
        options = ["-d", manifest] if compact else []
        run = subprocess.run(
            [*native_command(), "-o", Path(tmp) / "syntax.ast", *options, probe],
            cwd=root, env=os.environ | {"OPENSCADPATH": os.pathsep.join(map(str, search_dirs)), "LC_ALL": "C"},
            capture_output=True, text=True,
            timeout=60 if deadline is None else min(60, max(0, deadline - time.monotonic())),
        )
        diagnostics = run.stderr + run.stdout
        failures = [line for line in diagnostics.splitlines() if line.startswith(("ERROR:", "WARNING: Can't open", "WARNING: Can't find"))]
        if missing:
            warning = f"WARNING: Can't open library '{missing}'."
            if run.returncode or set(failures) != {warning}:
                raise ValueError("Native parser did not reproduce the nested use failure")
            return set()
        if not run.returncode and not failures:
            if compact:
                from source_replay import _dependencies
                try:
                    loaded = _dependencies(manifest)
                except (OSError, ValueError):
                    loaded = set()
                expected = {Path(path).resolve() for path in paths}
                # Some versions also list binary font dependencies of use.
                if loaded - {probe.resolve()} - set(fonts) != expected:
                    # Preserve full validation for incomplete or unfamiliar
                    # dependency manifests. Never reuse results between runs.
                    return validate_sources(root, paths, search_dirs, diagnose_use_errors=diagnose_use_errors,
                                            deadline=deadline)
            return set()
        if diagnose_use_errors and not run.returncode:
            # The same include can be parsed from multiple probe entries.
            errors = set()
            for line in failures:
                match = SYNTAX_ERROR.fullmatch(line)
                if not match:
                    break
                path = (root / match[1]).resolve()
                if str(path) not in paths:
                    break
                errors.add((path, int(match[2])))
            else:
                return errors
        raise ValueError(f"OpenSCAD source validation failed: {diagnostics.strip()}")


class LibraryIR:
    def __init__(self, snapshot, entry_files):
        self.root = Path(snapshot).resolve()
        self.definitions = {}
        self.ambiguous = set()
        self.visited = set()
        self.includes = {}
        self.uses = {}
        self.scopes = {}
        self.functions = {}
        self.pending = []
        self.entries = [
            (self.root / filename).resolve().relative_to(self.root).as_posix()
            for filename in entry_files
        ]
        validate_sources(self.root, [(self.root / entry).as_posix() for entry in self.entries], [self.root])
        for filename in self.entries:
            self._index(self.root / filename)
        for filename in self.entries:
            self._scope(filename)

    def _index(self, path):
        path = path.resolve()
        origin = path.relative_to(self.root).as_posix()
        if path in self.visited:
            return
        self.visited.add(path)
        self.includes[origin] = []
        self.uses[origin] = []
        for kind, name, span in declarations(read_source(path), origin):
            if kind in ("use", "include"):
                local = path.parent / name
                target = local if local.is_file() else self.root / name
                child = target.resolve().relative_to(self.root).as_posix()
                (self.includes if kind == "include" else self.uses)[origin].append(
                    child
                )
                self._index(target)
            else:
                key = {"module": "module:", "global": "global:", "function": ""}[
                    kind
                ] + name
                # Within one file OpenSCAD uses the last definition. The historical
                # BOSL2 comparisons.scad relies on this for _sort_vectors.
                if key in self.definitions and self.definitions[key].origin != origin:
                    self.ambiguous.add(key)
                self.definitions[key] = span

    def _included(self, origin):
        todo, seen = [origin], set()
        while todo:
            file = todo.pop()
            if file not in seen:
                seen.add(file)
                todo.extend(self.includes[file])
        return seen

    def _scope(self, origin):
        if origin in self.scopes:
            return
        local = self._included(origin)
        used = {target for file in local for target in self.uses[file]} - local
        callable_files = local.union(*(self._included(target) for target in used))
        for file in local:
            self.scopes.setdefault(file, (local, callable_files))
        for target in sorted(used):
            self._scope(target)

    def visible(self, key, origin):
        span = self.definitions.get(key)
        if span is None:
            return False
        local, callable_files = self.scopes[origin]
        return span.origin in (local if key.startswith("global:") else callable_files)

    def reference(self, name):
        if name not in self.functions and name not in self.pending:
            self.pending.append(name)

    def functions_for(self, name):
        if name not in self.definitions:
            raise ValueError(f"Missing library declaration {name}")
        self.reference(name)
        while self.pending:
            key = self.pending.pop()
            if key in self.functions:
                continue
            span = self.definitions[key]
            n = span.parse()
            compiler = Compiler(self, span)
            entry = {"params": [], "source": span.position(n)}
            self.functions[key] = entry
            if key in self.ambiguous:
                entry["body"] = compiler.fail(
                    n, "Multiple visible declarations of " + key
                )
                # Preserve the parameter contract of the declaration for diagnostics.
                entry["params"] = [
                    [p.name.name, None] for p in getattr(n, "parameters", [])
                ]
                continue
            if key.startswith("global:"):
                entry["body"] = compiler.expr(n.expr, {})
                continue
            env = {}
            for p in n.parameters:
                default = (
                    compiler.expr(p.default, {}) if p.default is not None else None
                )
                entry["params"].append([p.name.name, default])
                env[p.name.name] = ["var", p.name.name]
            if key.startswith("module:"):
                entry["params"].extend([["#children", lit([])], ["#depth", lit(1)]])
                env.update(
                    {
                        "$children": ["op", "len", ["var", "#children"]],
                        "$parent_modules": ["var", "#depth"],
                    }
                )
                entry["body"] = compiler.block(n.children, env)
            else:
                entry["body"] = compiler.expr(n.expr, env)
        return self.functions


class Compiler:
    def __init__(self, lib, span):
        self.lib = lib
        self.span = span
        self.serial = 0

    def fresh(self, name):
        self.serial += 1
        return f"#{name}:{self.serial}"

    def fail(self, n, message=None):
        return ["unsupported", message or type(n).__name__, self.span.position(n)]

    def arguments(self, ns, env):
        return [
            [a.name.name if hasattr(a, "name") else None, self.expr(a.expr, env)]
            for a in ns
        ]

    def bind(self, assignments, env):
        local = env.copy()
        bindings = []
        introduced = set()
        for a in assignments:
            name = a.name.name
            first = name not in introduced
            introduced.add(name)
            if type(a.expr).__name__ == "FunctionLiteral":
                # Capture lexical SSA references from the definition site.
                if first:
                    local[name] = (a.expr, local.copy())
                continue
            expr = self.expr(a.expr, local)
            bound = self.fresh(name)
            bindings.append([bound, expr])
            # OpenSCAD evaluates the RHS of a duplicate let binding, including
            # any assertion in it, but retains the first binding for the name.
            if first:
                local[name] = ["var", bound]
        return bindings, local

    def assertion(self, n, env, body):
        parameters = ("condition", "message")
        bound = {}
        positional = 0
        for arg in n.arguments:
            if hasattr(arg, "name"):
                name = arg.name.name
            elif positional < len(parameters):
                name = parameters[positional]
                positional += 1
            else:
                return self.fail(n, "Too many arguments to assert")
            if name not in parameters or name in bound:
                return self.fail(n, "Unknown or repeated assert argument: " + name)
            bound[name] = arg.expr
        if "condition" not in bound:
            return self.fail(n, "Missing assert condition")
        pos = self.span.position(n)
        condition = self.expr(bound["condition"], env)
        if "message" in bound:
            msg = bound["message"]
            pos["messageExpression"] = _fragment(self.span, msg)
            if type(msg).__name__ != "StringLiteral":
                message = self.expr(msg, env)
                # OpenSCAD evaluates both arguments even when the condition passes.
                # Only the value of the message is unused by the search contract.
                if not pure_value(message):
                    guard = self.fresh("guard")
                    return [
                        "let",
                        [[guard, condition], [self.fresh("message"), message]],
                        ["assert", ["var", guard], body, pos],
                    ]
        return ["assert", condition, body, pos]

    def expr(self, n, env):
        if n is None:
            return lit(None)
        t = type(n).__name__
        if t == "Identifier":
            name = n.name
            if name.startswith("$") and (
                name not in ("$children", "$parent_modules") or name not in env
            ):
                return self.fail(n, "Dynamic variable outside the module profile: " + name)
            if name in env:
                binding = env[name]
                return (
                    self.fail(n, "Function as value")
                    if isinstance(binding, tuple)
                    else binding
                )
            key = "global:" + name
            if self.lib is not None and self.lib.visible(key, self.span.origin):
                self.lib.reference(key)
                return ["call", key, []]
            if name == "PI":
                return lit(math.pi)
            return self.fail(n, "Unresolved variable " + name)
        literal = literal_expression(n)
        if literal is not None:
            return literal
        if t.startswith("Bitwise") and not modern_standard():
            return self.fail(n, "Bitwise operators require OpenSCAD 2026")
        if t == "BitwiseNotOp":
            return ["op", "~", self.expr(n.expr, env)]
        if t in BINARY:
            return ["op", BINARY[t], self.expr(n.left, env), self.expr(n.right, env)]
        if t in ("UnaryMinusOp", "LogicalNotOp"):
            return ["op", "-" if t == "UnaryMinusOp" else "!", self.expr(n.expr, env)]
        if t == "TernaryOp":
            return [
                "if",
                self.expr(n.condition, env),
                self.expr(n.true_expr, env),
                self.expr(n.false_expr, env),
            ]
        if t == "AssertOp":
            return self.assertion(n, env, self.expr(n.body, env))
        if t == "LetOp":
            bindings, local = self.bind(n.assignments, env)
            return ["let", bindings, self.expr(n.body, local)]
        if t == "PrimaryIndex":
            return ["op", "index", self.expr(n.left, env), self.expr(n.index, env)]
        if t == "PrimaryMember":
            return ["op", "swizzle" if enabled("vector-swizzle") else "member", self.expr(n.left, env), lit(n.member.name)]
        if t == "RangeLiteral":
            # In 2026 an omitted step is +1 even for descending bounds.
            # Preserve the original endpoints, including member access.
            if n.implicit_step and modern_standard():
                return ["op", "range", self.expr(n.start, env), lit(1), self.expr(n.end, env)]
            args = [n.start, n.end] if n.implicit_step else [n.start, n.step, n.end]
            return ["op", "range", *[self.expr(a, env) for a in args]]
        if t == "ListComprehension":
            if all(
                not type(el).__name__.startswith("ListComp")
                or type(el).__name__ == "ListComprehension"
                for el in n.elements
            ):
                return ["vec", *[self.expr(el, env) for el in n.elements]]
            return ["op", "concat", *[self.elements(el, env) for el in n.elements]]
        if t == "PrimaryCall" and hasattr(n.left, "name"):
            return self.named_call(n, env, self.arguments(n.arguments, env))
        return self.fail(n)

    def named_call(self, n, env, args):
        name = n.left.name
        if name in env and isinstance(env[name], tuple):
            fn, captured = env[name]
            if len(args) != len(fn.parameters) or any(
                k is not None for k, _ in args
            ):
                return self.fail(n, "Unsupported arguments to function value")
            names = [self.fresh(p.name.name) for p in fn.parameters]
            local = captured | {
                p.name.name: ["var", key] for p, key in zip(fn.parameters, names)
            }
            return [
                "let",
                [[key, arg[1]] for key, arg in zip(names, args)],
                self.expr(fn.body, local),
            ]
        if self.lib is not None and self.lib.visible(name, self.span.origin):
            self.lib.reference(name)
            return ["call", name, args]
        def discarded(result, start=0):
            # 2026 constructs Arguments before the arity check, except is_undef
            # which receives the AST so that it can handle missing variables.
            if not modern_standard() or name == "is_undef" or len(args) <= start:
                return result
            temps = [[self.fresh("actual"), value] for _, value in args]
            if start:
                result = ["op", name, ["var", temps[0][0]]]
            return ["let", temps, result]

        if name == "version_num" and args:
            return discarded(["op", name, args[0][1]], start=1)
        if name in ("ord", "chr"):
            # Both use argument order even when labels are present. A bad ord arity skips evaluation.
            if name == "ord" and len(args) != 1:
                return discarded(lit(None))
            return ["op", name, *[value for _, value in args]]
        if name == "rands":
            if len(args) not in (3, 4):
                return discarded(lit(None))
            op = "rands_dev" if os.environ.get("USVM_OPENSCAD_STANDARD") == "2026-dev" else "rands"
            return ["op", op, *[value for _, value in args]]
        if name in ("len", "is_undef", "is_list") and len(args) == 1:
            # Only fold a resolved builtin call. Evaluate each original actual
            # once; no random draw can change the type or length of this vector.
            inner = args[0][1]
            # len([for (i = range) i]): count the original range once.
            # Other bodies can filter, flatten, call functions or assert.
            if name == "len" and len(inner) == 3 and inner[:2] == ["op", "concat"]:
                group = inner[2]
                if len(group) == 3 and group[:2] == ["op", "flatten1"]:
                    loop = group[2]
                    if (loop[0] == "for" and loop[2][:2] == ["op", "range"]
                            and loop[3] == ["vec", ["var", loop[1]]]):
                        return ["op", "range_length", loop[2]]
            if inner[0] == "op" and inner[1] in ("rands", "rands_dev"):
                length = ["op", inner[1] + "_length", *inner[2:]]
                if name == "len":
                    return length
                return ["op", "is_num" if name == "is_list" else "is_undef", length]
        # Ordinary math and type builtins read Arguments by position,
        # unlike modules and user-defined functions which bind formal names.
        if name in BUILTINS:
            if name == "search":
                if not modern_standard():
                    args = args[:4]
                valid = 2 <= len(args) <= 4
            elif name == "log":
                valid = len(args) in (1, 2)
            elif name in {"atan2", "cross", "lookup", "pow"}:
                valid = len(args) == 2
            elif name in {"concat", "str"}:
                valid = True
            elif name in {"min", "max"}:
                valid = bool(args)
            else:
                valid = len(args) == 1
            if not valid:
                return discarded(lit(None))
            return ["op", name, *[v for _, v in args]]
        return self.fail(n, "Unknown function or arguments: " + name)

    def loop_key(self, name):
        return self.fresh(name)

    def loop(self, assignments, env, body, wrap=None):
        if not assignments:
            return body(env)
        a, *rest = assignments
        if hasattr(a, "name"):
            name = a.name.name
            key = self.loop_key(name)
            local = env | {name: ["var", key]}
        else:
            key = self.fresh("iterator")
            local = env
        inner = self.loop(rest, local, body, wrap)
        if wrap is not None:
            inner = wrap(a, key, inner)
        return ["op", "flatten1", ["for", key, self.expr(a.expr, env), inner]]

    def elements(self, n, env):
        t = type(n).__name__
        if t == "ListCompCFor":
            local = env.copy()
            slots = {}
            initial = []
            # A lambda created anywhere in a C-style loop can read a name
            # written later, including after the last iteration has finished.
            captured = set(closure_identifiers(n))
            cells = {}
            for assignment in [*n.inits, *n.incrs]:
                name = assignment.name.name
                if name in captured and name not in cells and not name.startswith("$"):
                    key = cells[name] = "$#local:" + self.fresh(name)
                    initial.append([key, self.expr(assignment.name, env)])
                    local[name] = ["var", key]
            for assignment in n.inits:
                name = assignment.name.name
                if name in slots:
                    initial.append([self.fresh("discard"), self.expr(assignment.expr, local)])
                    continue
                slots[name] = cells.get(name) or self.loop_key(name)
                initial.append([slots[name], self.expr(assignment.expr, local)])
                local[name] = ["var", slots[name]]
            introduced = {}
            for assignment in n.incrs:
                name = assignment.name.name
                if name.startswith("$"):
                    if name not in slots:
                        return self.fail(n, "Uninitialized special C-style loop variable")
                    continue
                if name not in slots:
                    if name in cells:
                        slots[name] = cells[name]
                        continue
                    slots[name] = self.fresh(name)
                    seen = introduced[name] = self.fresh("assigned")
                    initial.append([seen, lit(False)])
                    local[name] = ["if", ["var", seen], ["var", slots[name]], self.expr(assignment.name, env)]
            updates = []
            assigned = set()
            for assignment in n.incrs:
                name = assignment.name.name
                if name in assigned:
                    updates.append([self.fresh("discard"), self.expr(assignment.expr, local)])
                    continue
                assigned.add(name)
                # A 2021 update of a special evaluates the RHS but the initial
                # dynamic binding remains visible in the next iteration.
                slot = self.fresh("discard") if name.startswith("$") and not modern_standard() else slots[name]
                updates.append([slot, self.expr(assignment.expr, local)])
                if name in introduced:
                    updates.append([introduced[name], lit(True)])
            loop = ["cfor", self.expr(n.condition, local), self.elements(n.body, local), updates]
            return ["let", initial, ["op", "flatten1", loop]]
        if t == "ListCompFor":
            return self.loop(
                n.assignments, env, lambda local: self.elements(n.body, local)
            )
        if t in ("ListCompIf", "ListCompIfElse"):
            no = self.elements(n.false_expr, env) if t == "ListCompIfElse" else lit([])
            return [
                "if",
                self.expr(n.condition, env),
                self.elements(n.true_expr, env),
                no,
            ]
        if t == "ListCompLet":
            bindings, local = self.bind(n.assignments, env)
            return ["let", bindings, self.elements(n.body, local)]
        if t == "ListCompEach":
            element = self.fresh("each")
            # Each value emitted by the body undergoes OpenSCAD iteration. That
            # expands ranges and strings, drops undef, and retains scalar values.
            if modern_standard():
                expanded = ["op", "each", ["var", element]]
            else:
                item = self.fresh("item")
                expanded = ["for", item, ["var", element], ["var", item]]
            return ["op", "flatten1", ["for", element, self.elements(n.body, env), expanded]]
        return ["vec", self.expr(n, env)]

    def block(self, ns, env):
        ns = ns if isinstance(ns, list) else [ns]
        assigns = [n for n in ns if type(n).__name__ == "Assignment"]
        if len({a.name.name for a in assigns}) != len(assigns):
            return self.fail(assigns[-1], "Repeated block assignment")
        bindings, local = self.bind(assigns, env)
        children = [
            self.module(n, local) for n in ns if type(n).__name__ != "Assignment"
        ]
        return (
            ["let", bindings, ["op", "concat", *children]]
            if bindings
            else ["op", "concat", *children]
        )

    def module(self, n, env):
        t = type(n).__name__
        if t == "ModularAssert":
            return self.assertion(n, env, self.block(n.children, env))
        if t in ("ModularIf", "ModularIfElse"):
            no = self.block(n.false_branch, env) if t == "ModularIfElse" else lit([])
            return [
                "if",
                self.expr(n.condition, env),
                self.block(n.true_branch, env),
                no,
            ]
        if t == "ModularFor":
            return self.loop(
                n.assignments, env, lambda local: self.block(n.body, local)
            )
        if t == "ModularCall":
            name = n.name.name
            args = self.arguments(n.arguments, env)
            children = self.block(n.children, env)
            if name == "children" and not args and not n.children:
                # One group per immediate child statement. A for or if child
                # counts once in $children, even if it emits many or zero points.
                return ["op", "flatten1", ["var", "#children"]]
            if name == "translate" and len(args) == 1 and args[0][0] in (None, "v"):
                offset = self.fresh("translate")
                child = self.fresh("child")
                return [
                    "let",
                    [[offset, args[0][1]]],
                    [
                        "for",
                        child,
                        children,
                        ["op", "translate_point", ["var", offset], ["var", child]],
                    ],
                ]
            key = "module:" + name
            if self.lib.visible(key, self.span.origin):
                if n.children:
                    return self.fail(n, "Passing deferred geometry to a user module")
                self.lib.reference(key)
                args.extend(
                    [
                        ["#children", children],
                        ["#depth", ["op", "+", ["var", "#depth"], lit(1)]],
                    ]
                )
                return ["call", key, args]
        return self.fail(n)


def lower_assertion(source, origin, input_names):
    """Compile the sole top-level modular assert's predicate; geometry follows the target."""
    from openscad_parser.ast import getASTfromString

    nodes = getASTfromString(source, origin=origin)
    if not isinstance(nodes, list):
        raise ValueError(f"Cannot parse {origin}")
    assertions = [n for n in nodes if type(n).__name__ == "ModularAssert"]
    if len(assertions) != 1 or any(
        type(n).__name__ not in ("Assignment", "ModularAssert") for n in nodes
    ):
        raise ValueError("Expected assignments and one top-level assert")
    span = Slice(origin, source, 0, len(source))
    compiler = Compiler(None, span)
    assignments = {n.name.name: n for n in nodes if type(n).__name__ == "Assignment"}
    if not set(input_names) <= assignments.keys():
        raise ValueError("An input has no top-level assignment")
    env = {}
    bindings = []
    for name, node in assignments.items():
        if name in input_names:
            env[name] = ["var", name]
        else:
            key = compiler.fresh(name)
            bindings.append([key, compiler.expr(node.expr, env)])
            env[name] = ["var", key]
    target = compiler.assertion(assertions[0], env, lit(True))
    return ["let", bindings, target] if bindings else target


# Public source frontend. Physical files supply source positions. A scope is the
# translation unit created by expanding includes at their point of appearance.
def library_paths(source, libraries=()):
    inherited = os.environ.get("OPENSCADPATH", "").split(os.pathsep)
    directories = [*libraries, *(path for path in inherited if path), Path(source).resolve().parent]
    return tuple(dict.fromkeys(Path(path).resolve() for path in directories))


class SourceProject:
    def __init__(self, source, libraries, *, diagnose_use_errors=False, snapshot=None, deadline=None, validator=None,
                 allow_invalid_strings=False):
        self.snapshot = snapshot
        self.root = Path(source).resolve()
        self.search = library_paths(self.root, libraries)
        self.files = {}
        self.fonts = {}
        self.scopes = {}
        self.parsed = {}
        self.parsers = {}
        # Match whole tokens so strings, comments and use paths remain opaque.
        self.directives = re.compile(r"(include|use)\s*<([^>]+)>|" + token_pattern().pattern, re.S)
        self.allow_invalid_strings = allow_invalid_strings
        self.invalid_strings = False
        self.diagnose_use_errors = diagnose_use_errors
        self.missing_use = None
        entry = self.scope(self.root)
        if self.missing_use and self.missing_use[0] in entry.included:
            raise ValueError("A missing use in the main translation unit cannot be diagnosed")
        args = self.root.parent, list(map(str, self.files)), self.search
        options = dict(missing=self.missing_use[1] if self.missing_use else None,
                       units=list(map(str, self.scopes)), fonts=tuple(self.fonts),
                       diagnose_use_errors=diagnose_use_errors, deadline=deadline)
        self.validation = None
        # Strict validation either succeeds or raises. Diagnostic mode may
        # change the set of visible declarations, so it must finish first.
        if validator is not None and not diagnose_use_errors and len(self.files) > 1:
            self.validation = validator.submit(validate_sources, *args, **options)
            self.syntax_errors = set()
        else:
            self.syntax_errors = validate_sources(*args, **options)
        if self.syntax_errors:
            invalid = {path for path, _ in self.syntax_errors}
            if entry.included & invalid:
                raise ValueError("OpenSCAD source validation failed in the main translation unit")
            for scope in self.scopes.values():
                for dependency in scope.uses:
                    if dependency.included & invalid:
                        scope.unavailable.update(dependency.symbols)
                scope.uses = [dep for dep in scope.uses if not dep.included & invalid]

    def finish_validation(self):
        if self.validation is not None:
            self.validation.result()
            self.validation = None

    def resolve_file(self, path, kind, name):
        paths = tuple(base / name for base in (path.parent, *self.search))
        target = next((item.resolve() for item in paths if item.is_file()), None)
        if self.snapshot is not None:
            self.snapshot.lookup(paths, target)
        if target is None:
            if (kind == "use" and self.diagnose_use_errors and path != self.root
                    and re.fullmatch(r"[a-zA-Z0-9_./ -]+", name)
                    and self.missing_use in (None, (path, name))):
                self.missing_use = (path, name)
                return None
            raise ValueError(f"Cannot resolve {kind} <{name}> from {path}")
        return target

    def expand(self, path, included, ancestors=()):
        included.add(path)
        if path in ancestors:
            chain = " -> ".join(map(str, (*ancestors, path)))
            raise ValueError(f"Cyclic OpenSCAD include: {chain}")
        if path not in self.files:
            text = read_source(path, self.snapshot, allow_invalid_strings=self.allow_invalid_strings)
            if _BAD_BYTE.search(text):
                self.invalid_strings = True
            self.files[path] = text
        text = self.files[path]
        offset = 0
        if "include" in text:
            for directive in self.directives.finditer(text):
                if directive[1] != "include":
                    continue
                yield str(path), text, offset, directive.start()
                name = directive[2]
                target = self.resolve_file(path, "include", name)
                yield from self.expand(target, included, (*ancestors, path))
                offset = directive.end()
        yield str(path), text, offset, len(text)

    def scope(self, path):
        if path in self.scopes:
            return self.scopes[path]
        scope = SourceScope(path)
        self.scopes[path] = scope
        mapping = IncludeMap(self.expand(path, scope.included))
        indexed = declarations(mapping.text, str(path), statements=True, mapping=mapping)
        for index, (kind, name, span) in enumerate(indexed):
            # Repeated includes create distinct native module instantiations.
            span = replace(span, expansion=index)
            if kind == "include":
                raise ValueError(f"Unexpanded include <{name}> in {span.origin}")
            if kind == "use":
                owner = Path(span.origin)
                font = Path(name).suffix.lower() in (".ttf", ".otf")
                target = self.resolve_file(owner, "font" if font else "use", name)
                if font:
                    self.fonts.setdefault(target, owner)
                elif target is not None:
                    scope.uses.append(self.scope(target))
            elif kind == "global":
                scope.globals[name] = span
            elif kind == "statement":
                scope.statements.append(span)
            else:
                scope.symbols[kind, name] = span
        return scope

    def node(self, span):
        if self.validation is not None and self.validation.done():
            self.finish_validation()
        key = span.mapping, span.origin, span.start
        if key not in self.parsed:
            self.parsed[key] = span.parse(self.parsers)
        return self.parsed[key]


class SourceScope:
    def __init__(self, path):
        self.path = path
        self.globals = {}
        self.symbols = {}
        self.uses = []
        self.included = set()
        self.unavailable = set()
        self.statements = []

    def resolve(self, kind, name):
        key = kind, name
        if key in self.symbols:
            return self
        for dependency in reversed(self.uses):
            if key in dependency.symbols:
                return dependency
        return None

    def global_key(self, name):
        if name.startswith("$"):
            return name
        return f"$#global:{self.path}:{name}"


def _fragment(span, node):
    pos = node.position
    return span.text[span.start + pos.start_offset:span.start + pos.end_offset]


def entry_file(source, kind, name, libraries=(), *, deadline=None):
    project = SourceProject(source, libraries, deadline=deadline)
    scope = project.scope(project.root).resolve(kind, name)
    if scope is None:
        raise ValueError(f"No visible {kind} {name} in {project.root}")
    return scope.path


def discover(source, libraries=(), *, model_entry=False):
    project = SourceProject(source, libraries)
    entry = project.scope(project.root)
    result = {"parameters": [], "functions": [], "modules": [], "files": list(map(str, project.files))}
    if model_entry:
        from model_entry import classify_entry
        result["modelEntry"] = classify_entry(project, entry, SourceCompiler.PRIMITIVES, SourceCompiler.GROUPS)
    if project.fonts:
        result["fonts"] = list(map(str, project.fonts))
    for name, span in entry.globals.items():
        node = project.node(span)
        result["parameters"].append({"name": name, "default": _fragment(span, node.expr),
                                     "source": span.position(node)})
    symbols = dict.fromkeys(key for scope in (entry, *entry.uses) for key in scope.symbols)
    for kind, name in symbols:
        scope = entry.resolve(kind, name)
        span = scope.symbols[kind, name]
        node = project.node(span)
        params = [{"name": p.name.name, "default": None if p.default is None else _fragment(span, p.default)}
                  for p in node.parameters]
        result[kind + "s"].append({"name": name, "parameters": params, "source": span.position(node)})
    return result


def enter_module(name, body, actuals=()):
    stack = "$#moduleStack"
    pushed = ["op", "concat", ["vec", lit(name)], ["var", stack]]
    # 2026 pushes the name before evaluating actuals, but sets the depth
    # variable later, on entry to the module context.
    return ["let", [[stack, pushed], *actuals, ["$parent_modules", ["op", "len", ["var", stack]]]], body]


def user_actuals(parameters, args, library_globals):
    # Only unnamed actuals advance the positional cursor. OpenSCAD discards
    # excess and overwritten expressions before evaluating the surviving ones.
    positions = iter(p.name.name for p in parameters)
    supplied = {}
    for label, value in args:
        name = next(positions, None) if label is None else label
        if name is not None:
            # Replacing a key does not reinsert it into the native binding map.
            supplied[name] = value
    declared = {p.name.name for p in parameters}
    extras = sorted(n for n in supplied if n not in declared and not n.startswith("$"))
    if extras or len(supplied) < len(args):
        # Supplied specials, formal defaults and imported configuration can
        # change the dynamic frame in which ordinary actuals are evaluated.
        if any(n.startswith("$") for n in declared | supplied.keys() | library_globals):
            return None, extras
    return supplied, extras


def may_observe(node):
    """A call or assertion in a default/initializer may have effects before native argument binding."""
    if isinstance(node, list):
        return any(may_observe(item) for item in node)
    if node is None or not hasattr(node, "position") or type(node).__name__ == "FunctionLiteral":
        return False
    if type(node).__name__ in ("EchoOp", "PrimaryCall", "AssertOp"):
        return True
    return any(may_observe(child) for field, child in vars(node).items() if field != "position")


def closure_identifiers(node, inside=False):
    """Conservative lexical reads, including lambdas nested in vectors and defaults."""
    if isinstance(node, list):
        for item in node:
            yield from closure_identifiers(item, inside)
    elif hasattr(node, "position"):
        kind = type(node).__name__
        if inside and kind == "Identifier":
            yield node.name
        else:
            for field, child in vars(node).items():
                if field != "position":
                    yield from closure_identifiers(child, inside or kind == "FunctionLiteral")


OPERAND_CHECKS = {
    "len": {"len"},
    "arithmetic": {"+", "-", "*", "/", "%", "^"},
    "ordering": {"<", "<=", ">", ">="},
}
OPERAND_CHECKS["all"] = set.union(*OPERAND_CHECKS.values())


class SourceMachine:
    ASSET_LIMIT = 16 * 1024 * 1024

    def __init__(self, project, overrides, geometry=False, observe_echo=False, *, continuous=False, ideal_csg=False,
                 preset_keys=(), track_probes=False, track_signed_slots=False,
                 check_primitive_arguments=False, check_operands=None):
        self.observe_echo = observe_echo
        self.continuous = continuous
        self.unavailable_calls = []
        self.project = project
        # Presets replace existing root assignments. Only -D introduces
        # otherwise absent names or overrides a separate use library.
        self.root_overrides = overrides
        self.overrides = {k: v for k, v in overrides.items() if k not in preset_keys}
        self.geometry = geometry
        self.ideal_csg = ideal_csg
        self.track_probes = track_probes
        self.track_signed_slots = track_signed_slots
        self.check_primitive_arguments = check_primitive_arguments
        self.checked_ops = OPERAND_CHECKS[check_operands] if check_operands else ()
        self.dxf_assets = {}
        self.dxf_bytes = 0
        self.stl_assets = {}
        self.missing_imports = []
        self.background_bindings = []
        for path, origin in project.fonts.items():
            self.snapshot_asset(origin, path, "font")
        self.functions = {}
        self.pending = {}
        self.initializing = set()
        self.global_lambdas = {}
        self.pending_lambdas = {}
        self.tail_keys = {}
        self.order_guards = []
        self.call_signatures = set()
        self.indirect_sites = set()
        self.closure_parameters = set()
        self.has_random = False
        self.extrusion_orders = {}
        self.has_variable_tail_default = False
        self.expressions = []
        self.local_declarations = {}
        self.dynamic_calls = []
        self.serial = 0

    def fresh(self, name):
        self.serial += 1
        return f"#src{self.serial}:{name}"

    @staticmethod
    def binding_effects(params):
        return any(may_observe(p.default) for p in params)

    def user_arguments(self, args, params, caller, target):
        if modern_standard():
            declared = {p.name.name for p in params}
            extras = sorted({k for k, _ in args if k and not k.startswith("$") and k not in declared})
            return list(args), extras
        library_globals = target.globals.keys() if target is not caller else set()
        supplied, extras = user_actuals(params, args, library_globals)
        if supplied is None:
            return None, extras
        retained = list(supplied.items())
        if retained and not all(pure_value(value) for _, value in retained):
            self.call_signatures.add(tuple(supplied))
        if not retained:
            return retained, extras
        # Native OpenSCAD installs special defaults before evaluating actuals.
        # With no override or a self-binding, the value stays constant, even
        # if the native binding map visits another parameter first.
        specials = [p for p in params if p.name.name.startswith("$")]
        if len(specials) == 1:
            name = specials[0].name.name
            default = literal_expression(specials[0].default)
            if default is not None and name not in supplied and not any(k.startswith("$") for k in supplied):
                # The same dynamic frame is visible to every actual. Preserve
                # assertions and nested calls as well as direct parameter reads.
                retained = [(key, value if pure_value(value) else ["let", [[name, default]], value])
                            for key, value in retained]
                effects = self.binding_effects(params)
                return self.binding_arguments(retained, other_bindings=effects), extras
            if default is not None and supplied.get(name) == ["dynamic", name]:
                retained = [(key, default if value == ["dynamic", name] else value)
                            for key, value in retained]
            # For a computed default a 2021 self-binding reads the value
            # already installed by the callee. Keep it without evaluating the
            # expression twice. Other actuals must be independent of the frame.
            elif (specials[0].default is not None and name != "$children"
                  and supplied.get(name) == ["dynamic", name]
                  and all(key == name or (not key.startswith("$") and pure_value(value))
                          for key, value in retained)):
                retained = [(key, value) for key, value in retained if key != name]
        if specials and not all(pure_value(value) for _, value in retained):
            return [[name, ["unsupported", "Computed argument with a special formal"]]
                    for name, _ in retained], extras
        effects = self.binding_effects(params)
        # A use library initializes its globals before the actuals. Without
        # special globals or formals it adds no dynamic defaults, so the
        # same sibling-read guards apply as for a local call. compile_source
        # excludes special names from command-line overrides.
        guarded = (not specials and "$children" not in supplied
                   and not any(name.startswith("$") for name in library_globals))
        return self.binding_arguments(retained, other_bindings=effects, guarded=guarded), extras

    def closure_arguments(self, args):
        if not modern_standard() and args and not all(pure_value(value) for _, value in args):
            self.indirect_sites.add(tuple(label for label, _ in args))
        return self.binding_arguments(args)

    def binding_orders(self):
        from scad_profile import legacy_binding_orders

        # Closure targets can differ between paths. Match against the actual
        # function at run time after skipping excess positional arguments.
        signatures = set(self.call_signatures)
        for formals in sorted(self.closure_parameters):
            for site in sorted(self.indirect_sites, key=repr):
                positional = iter(formals)
                names = (label if label is not None else next(positional, None) for label in site)
                signatures.add(tuple(dict.fromkeys(label for label in names if label is not None)))
                if len(signatures) >= 512:
                    return legacy_binding_orders(signatures)
        return legacy_binding_orders(signatures)

    def binding_arguments(self, args, *, other_bindings=False, guarded=False):
        if modern_standard():
            return args
        # Native user calls evaluate defaults before actuals, then bind supplied
        # parameters through an unordered map. Guard only evaluation of the actuals.
        specials = [(i, name, expr) for i, (name, expr) in enumerate(args) if name and name.startswith("$")]
        if specials and len(args) > 1 and not all(pure_value(v) for _, v in args):
            if len(args) != 2 or len(specials) != 1 or specials[0][2][0] != "lit":
                if guarded:
                    names = [name for _, name, _ in specials]
                    # Guard actuals only while evaluating their expressions,
                    # even if they call other functions or fork a path.
                    result = []
                    for label, value in self.guard_order(args, other_bindings):
                        if not pure_value(value):
                            blocked = [name for name in names if name != label]
                            if blocked:
                                value = ["binding_guard", blocked, value]
                        result.append([label, value])
                    return result
                return [[label, ["unsupported", "Dynamic argument binding order"]]
                        for label, _ in args]
            # In a two-element binding map the second actual is evaluated first.
            # Its special value is visible to the first actual, including called functions.
            index, name, value = specials[0]
            if index == 1:
                label, first = args[0]
                args = [[label, ["let", [[name, value]], first]], args[1]]
        return self.guard_order(args, other_bindings)

    def guard_order(self, args, other_bindings=False):
        if not other_bindings and sum(not pure_value(v) for _, v in args) < 2:
            return args
        guarded = []
        for label, value in args:
            if not pure_value(value):
                value = ["order_guard", value]
                self.order_guards.append(value)
            guarded.append([label, value])
        return guarded

    def share_argument(self, value):
        # The closure and named fallback consume the same syntax in the caller.
        # Keep their evaluation order and diagnostics while serializing that syntax once.
        if value[0] in ("var", "dynamic", "lit", "closure"):
            return value
        index = len(self.expressions)
        self.expressions.append(value)
        return ["expr_ref", index]

    def asset_content(self, origin, filename):
        if _BAD_BYTE.search(os.fspath(filename)):
            raise ValueError("Invalid UTF-8 in asset filename")
        # Each caller supplies the source file that anchors this kind of asset.
        self.project.finish_validation()
        directory = Path(origin).parent
        path = (directory / filename).resolve(strict=True)
        if not any(path.is_relative_to(root) for root in (directory, *self.project.search)) or not path.is_file():
            raise ValueError("Asset must be a regular file in the model or a configured library")
        limit = self.ASSET_LIMIT
        with path.open("rb") as stream:
            content = stream.read(limit + 1)
        if not content or len(content) > limit:
            raise ValueError("Asset must contain between 1 byte and 16 MiB")
        if self.project.snapshot is not None:
            self.project.snapshot.lookup((directory / filename,), path)
            self.project.snapshot.record(path, content)
        return content

    def snapshot_asset(self, origin, filename, module):
        suffix = Path(filename).suffix.lower()
        allowed = {".dat", ".png", ".txt"} if module == "surface" else {
            ".stl", ".off", ".dxf", ".svg", ".3mf", ".nef3", ".obj" if modern_standard() else ".amf"
        }
        if module == "font":
            allowed = {".ttf", ".otf"}
        if suffix not in allowed:
            raise ValueError("Unsupported geometry asset extension")
        content = self.asset_content(origin, filename)
        key = hashlib.sha256(content).hexdigest() + suffix
        if key not in self.dxf_assets:
            if self.dxf_bytes + len(content) > self.ASSET_LIMIT:
                raise ValueError("Combined geometry assets exceed 16 MiB")
            self.dxf_assets[key] = base64.b64encode(content).decode("ascii")
            self.dxf_bytes += len(content)
        return key

    def register_stl(self, filename):
        # CLI arguments are paths from the caller's working directory. Resolve
        # parent links before taking a relative path, but keep the final name.
        path = Path(filename).absolute()
        try:
            target = path.resolve(strict=True)
            local = path.parent.resolve(strict=True) / path.name
        except RuntimeError as error:
            # pathlib used RuntimeError for symlink loops before Python 3.13.
            raise ValueError(str(error)) from error
        if path.suffix.lower() != ".stl" or target.suffix.lower() != ".stl":
            raise ValueError("--stl-asset requires an STL file")
        if self.project.snapshot is not None:
            self.project.snapshot.lookup((path,), target)
        if local not in self.stl_assets:
            self.stl_assets[local] = self.snapshot_asset(self.project.root, local, "import")

    def stl_table(self, origin):
        # Include shares a translation unit in 2021.01, use starts a new
        # one. Construct the exact spellings for this unit only. No lookup
        # depends on an expression evaluated by the model.
        result = {}
        for path, key in self.stl_assets.items():
            name = Path(os.path.relpath(path, Path(origin).parent)).as_posix()
            result[name] = result["./" + name] = key
        return result

    def native_version(self):
        if not hasattr(self, "_version"):
            from scad_profile import native_executable, version_vector

            result = subprocess.run(
                [native_executable(), "--version"], capture_output=True, text=True, check=True, timeout=15,
                env=os.environ | {"LC_ALL": "C"},
            )
            match = re.search(r"^OpenSCAD version (\d+\.\d+(?:\.\d+)?)(?:[^.\d]|$)",
                              result.stderr + "\n" + result.stdout, re.MULTILINE)
            if not match:
                raise ValueError("Cannot determine the installed OpenSCAD version")
            self._version = version_vector(match[1])
        return self._version

    @staticmethod
    def initializer_by_value(expr):
        # These expressions cannot create or call a closure that captures the
        # partially initialized file. Later calls can capture the completed env.
        tag = expr[0]
        if tag in ("lit", "var", "dynamic"):
            return True
        if tag in ("op", "vec", "if"):
            children = expr[2:] if tag == "op" else expr[1:]
            return all(SourceMachine.initializer_by_value(child) for child in children)
        return False

    def initialize(self, scope, body):
        if scope.path in self.initializing:
            return ["unsupported", "Cycle in library global initializers: " + str(scope.path)]
        self.initializing.add(scope.path)
        try:
            overrides = self.root_overrides if scope.path == self.project.root else self.overrides
            names = dict.fromkeys([*scope.globals, *overrides])
            bindings = []
            for name in names:
                if name in overrides:
                    expr = ["var", overrides[name]]
                else:
                    span = scope.globals[name]
                    node = self.project.node(span)
                    expr = SourceCompiler(self, scope, span).expr(node.expr, {})
                bindings.append([scope.global_key(name), expr])
            if not bindings:
                return body
            if all(self.initializer_by_value(expr) for _, expr in bindings):
                initial = [[scope.global_key(name), lit(None)] for name in names if not name.startswith("$")]
                return ["let", initial + bindings, body]
            return ["file", bindings, body]
        finally:
            self.initializing.remove(scope.path)

    def call(self, caller, target, kind, name, args, local_key=None, children=None, child_bindings=None):
        if local_key is None:
            span = target.symbols[kind, name]
            node = self.project.node(span)
            key = f"{kind}:{target.path}:{name}"
        else:
            node, _, _ = self.local_declarations[local_key]
            key = local_key
        args, extras = self.user_arguments(args, node.parameters, caller, target)
        if args is None:
            return ["unsupported", "Extended argument binding with special parameters"]
        if children is not None:
            args.append(["#children", children])
        # Undeclared ordinary labels introduce lexical names in this body.
        # Specialize by names only, keeping values symbolic and defaults in
        # the original definition scope.
        if extras:
            key += "(" + ",".join(extras) + ")"
        if key not in self.functions:
            self.pending[key] = target, kind, name, node, local_key, extras
        body = ["call", key, args]
        if kind == "module":
            if modern_standard() and args:
                slots = [[self.fresh("actual"), expr] for _, expr in args]
                refs = [[label, ["var", slot]] for (label, _), (slot, _) in zip(args, slots)]
                body = enter_module(name, ["call", key, refs], slots)
            else:
                body = enter_module(name, body)
            if child_bindings:
                # The legacy instantiation scope is populated before actuals,
                # below the active library's special-variable frame.
                body = ["let", child_bindings, body]
        if target is caller:
            return body
        # Library initializers run before actuals. Ordinary globals already
        # have file-qualified keys, so lexical reads still refer to the caller.
        # In 2021 the library's special bindings remain active for arguments
        # and body. In 2026 they end after the last initializer.
        saved = {label: self.fresh("special") for label in target.globals
                 if label.startswith("$") and modern_standard()}
        if saved:
            body = ["let", [[label, ["var", slot]] for label, slot in saved.items()], body]
        call = self.initialize(target, body)
        if saved:
            call = ["let", [[slot, ["dynamic", label]] for label, slot in saved.items()], call]
        return call

    def definitions(self):
        while self.pending or self.pending_lambdas:
            if self.pending_lambdas:
                key, (compiler, node) = self.pending_lambdas.popitem()
                compiler.define_closure(key, node, {}, None)
                continue
            key, (scope, kind, name, node, local_key, extras) = self.pending.popitem()
            lexical = {}
            if local_key is None:
                span = scope.symbols[kind, name]
                compiler = SourceCompiler(self, scope, span)
            else:
                _, definition, lexical = self.local_declarations[local_key]
                span = definition.span
                compiler = SourceCompiler(self, scope, span)
                compiler.local_symbols = definition.local_symbols
            entry = self.functions[key] = {"source": span.position(node), "params": []}
            env = {}
            for param in node.parameters:
                pname = param.name.name
                entry["params"].append([pname, compiler.expr(param.default, lexical) if param.default else None])
                if pname in env:
                    entry["allowRepeatedParameters"] = True
                env[pname] = ["var", pname]
            env = lexical | env
            if modern_standard():
                # Extra names and #children are not positional parameters.
                entry["modernArity"] = len(node.parameters)
            for extra in extras:
                entry["params"].append([extra, None])
                env[extra] = ["var", extra]
            if kind == "module":
                entry["params"].append(["#children", lit([0, None] if modern_standard() else [])])
                # Internal lexical bindings also survive ordinary calls made by
                # nested functions that refer to this module's $children.
                slot = "$" + self.fresh("children")
                compiler.child_list = ["var", slot]
                env["$children"] = compiler.child_count()
                body = compiler.group(compiler.block(node.children, env))
                entry["body"] = ["let", [[slot, ["var", "#children"]]], body]
            else:
                entry["sourceFunction"] = True
                entry["body"] = compiler.function_body(node.expr, env, node.parameters, name)
                if not modern_standard():
                    entry["legacyName"] = name
        if self.dynamic_calls:
            # A caller can install a named function in a different module
            # or file from the dynamic call. Check after lowering all reachable
            # blocks, even if a declaration was seen later than its use.
            declared = {name for scope in self.project.scopes.values()
                        for kind, name in scope.symbols if kind == "function" and name.startswith("$")}
            declared.update(node.name.name for node, _, _ in self.local_declarations.values()
                            if type(node).__name__ == "FunctionDeclaration")
            for name, call, source in self.dynamic_calls:
                if name in declared:
                    call[:] = ["unsupported", "Overlapping dynamic lookup and named function: " + name, source]
        return self.functions


class SourceCompiler(Compiler):
    # Values observed for the native CSG export used by witness replay.
    CONFIG_DEFAULTS = {"$preview": True, "$fn": 0, "$fa": 12, "$fs": 2, "$t": 0,
                       "$vpt": [0, 0, 0], "$vpr": [0, 0, 0], "$vpd": 500, "$vpf": 22.5}
    PRIMITIVES = set("circle square polygon text sphere cube cylinder polyhedron import surface".split())
    GROUPS = set(("union difference intersection hull minkowski translate rotate scale resize mirror "
                  "multmatrix color offset linear_extrude rotate_extrude projection render").split())
    FRAGMENT_VARIABLES = ("$fn", "$fa", "$fs")
    TESSELLATED = {"circle", "sphere", "cylinder", "text", "offset", "linear_extrude", "rotate_extrude", "import"}

    def __init__(self, machine, scope, span):
        super().__init__(None, span)
        self.machine = machine
        self.scope = scope
        self.closure_depth = 0
        self.tail_sites = {}
        self.child_list = None
        self.local_symbols = {}
        if enabled("roof"):
            self.GROUPS = self.GROUPS | {"roof"}
            self.TESSELLATED = self.TESSELLATED | {"roof"}
        if enabled("discretization-by-error"):
            self.FRAGMENT_VARIABLES = (*self.FRAGMENT_VARIABLES, "$fe")

    def fresh(self, name):
        return self.machine.fresh(name)

    def function_body(self, node, env, parameters, name=None):
        # In 2021 evaluate_function unwraps only these source constructs.
        # An IR conditional introduced by lowering an operator is not enough
        # to make one of its arguments a tail call.
        sites = []
        if not modern_standard():
            pending = [node]
            while pending:
                current = pending.pop()
                kind = type(current).__name__
                if kind == "TernaryOp":
                    pending.extend([current.true_expr, current.false_expr])
                elif kind in ("LetOp", "AssertOp", "EchoOp"):
                    pending.append(current.body)
                elif kind == "CommentedExpr":
                    pending.append(current.expr)
                elif (kind == "PrimaryCall" and type(current.left).__name__ == "Identifier"
                      and (name is None or name == current.left.name)):
                    sites.append(current)
                    self.tail_sites[id(current)] = parameters
        if not sites:
            return self.expr(node, env)
        # The legacy loop updates one parameter frame. A closure made during
        # an iteration can observe a later write, whereas nested lets are fresh.
        declared = {p.name.name for p in parameters}
        captured = set(closure_identifiers([node, *[p.default for p in parameters]]))
        slots = {p.name.name: ["var", p.name.name] for p in parameters
                 if p.name.name in captured and not p.name.name.startswith("$")}
        # A named actual may introduce a new lexical name even when it was
        # not a formal. Its initial value comes from the enclosing scope.
        for site in sites:
            for arg in site.arguments:
                if hasattr(arg, "name"):
                    label = arg.name.name
                    if not label.startswith("$") and label not in declared and label not in slots:
                        slots[label] = self.expr(arg.name, env)
        if not slots:
            return self.expr(node, env)
        local = env | {key: ["var", key] for key in slots}
        return ["legacy_frame", [[k, v] for k, v in slots.items()], self.expr(node, local)]

    def legacy_tail(self, node, env, args, params):
        # The name of a lambda depends on the call site, so keep both
        # alternatives. Sharing IR does not evaluate the operands.
        name = node.left.name
        args = [[label, self.machine.share_argument(value)] for label, value in args]
        ordinary = self.identifier_call(node, env, args)
        positional = iter(param.name.name for param in params)
        supplied = {}
        for label, value in args:
            label = label if label is not None else next(positional, None)
            if label is not None:
                supplied[label] = value
        defaults = []
        for param in params:
            formal = param.name.name
            if formal not in supplied:
                default = self.expr(param.default, env) if param.default is not None else lit(None)
                defaults.append([formal, default])
        # The 2021 tail loop evaluates all actuals in the old frame before
        # installing any, including specials. Do not reuse normal binding order.
        actuals = [[k, v] for k, v in supplied.items()]
        actuals = self.machine.guard_order(actuals)
        # Several argument specializations may lower the same source call.
        # The native default cache belongs to the AST, not the specialization.
        location = (self.scope, self.span.origin, self.span.expansion, self.span.start, node.position.start_offset)
        site = self.machine.tail_keys.setdefault(location, str(len(self.machine.tail_keys)))
        if any(value[0] != "lit" for _, value in defaults):
            self.machine.has_variable_tail_default = True
        return ["legacy_tail", name, defaults + actuals, ordinary, len(defaults), site]

    def identifier_call(self, n, env, args):
        name = n.left.name
        if name in env and isinstance(env[name], tuple):
            return self.named_call(n, env, args)
        if name.startswith("$"):
            value = ["dynamic", name]
            # 2021 rejects a dynamic closure without evaluating its arguments.
            # In 2026 lookup can skip non-callable bindings to find an outer
            # closure. A same-named declaration can also win in its own frame.
            # Only dispatch directly when the visible value resolves the call.
            if modern_standard():
                call = ["if", ["op", "is_function", value],
                        ["invoke", value, self.machine.closure_arguments(args)],
                        self.fail(n, "Unresolved dynamic function: " + name)]
                self.machine.dynamic_calls.append((name, call, self.span.position(n)))
                return call
            invoke = lit(None)
        elif name in env or name in self.scope.globals or name in self.machine.overrides:
            value = env[name] if name in env else ["var", self.scope.global_key(name)]
            if (name in BUILTINS or ("function", name) in self.local_symbols
                    or self.scope.resolve("function", name) is not None):
                args = [[label, self.machine.share_argument(expr)] for label, expr in args]
            invoke = ["invoke", value, self.machine.closure_arguments(args)]
            if not modern_standard():
                invoke.append(name)
        else:
            return self.named_call(n, env, args)
        return ["if", ["op", "is_function", value], invoke, self.named_call(n, env, args)]

    def expr(self, n, env):
        kind = type(n).__name__
        if kind == "FunctionLiteral":
            return self.closure(n, env)
        if kind == "Identifier":
            name = n.name
            if name.startswith("$") and name != "$children":
                return ["dynamic", name]
            if name in env:
                return self.fail(n, "Function as value") if isinstance(env[name], tuple) else env[name]
            if name in self.scope.globals or name in self.machine.overrides:
                if name.startswith("$"):
                    return self.fail(n, "Dynamic global outside the profile: " + name)
                return ["var", self.scope.global_key(name)]
            if name not in env and not name.startswith("$") and name != "PI":
                # OpenSCAD reports an unknown lexical variable as undef.
                return lit(None)
        if BINARY.get(kind) in self.machine.checked_ops:
            site = dict(self.span.position(n), operator=BINARY[kind])
            return ["checked_op", site, self.expr(n.left, env), self.expr(n.right, env)]
        if kind == "PrimaryCall" and type(n.left).__name__ != "Identifier":
            return ["invoke", self.expr(n.left, env), self.machine.closure_arguments(
                self.arguments(n.arguments, env))]
        if kind == "PrimaryCall":
            args = self.arguments(n.arguments, env)
            params = self.tail_sites.get(id(n))
            if params is not None:
                return self.legacy_tail(n, env, args, params)
            return self.identifier_call(n, env, args)
        if kind == "EchoOp":
            return self.echo(n, env, self.expr(n.body, env))
        if kind == "CommentedExpr":
            return self.expr(n.expr, env)
        return super().expr(n, env)

    def named_call(self, n, env, args):
        name = n.left.name
        local = self.local_symbols.get(("function", name))
        if local is not None:
            return self.machine.call(self.scope, self.scope, "function", name, args, local)
        target = self.scope.resolve("function", name)
        if target is not None:
            return self.machine.call(self.scope, target, "function", name, args)
        if name == "len" and name in self.machine.checked_ops and len(args) == 1:
            # Only an actual built-in call, after resolving local and imported
            # declarations. Do not instrument internal uses such as $children.
            site = dict(self.span.position(n), operator=name)
            length = super().named_call(n, env, args)
            if length[:2] == ["op", "len"]:
                return ["checked_op", site, args[0][1]]
            # Preserve shape-only evaluation of rands and identity comprehensions.
            return ["checked_length", site, length]
        if name == "rands":
            self.machine.has_random = True
        if name in ("dxf_dim", "dxf_cross") or (modern_standard() and name in ("fontmetrics", "textmetrics")):
            args = list(args)
            if name.startswith("dxf_"):
                files = [i for i, (label, _) in enumerate(args) if label == "file"]
                if len(files) != 1:
                    return self.fail(n, "Expected one named DXF file")
                i, = files
                value = args[i][1]
                if (value[0] != "lit" or not isinstance(value[1], str)
                        or Path(value[1]).suffix.lower() != ".dxf"):
                    return self.fail(n, "DXF measurement requires a literal .dxf filename")
                # OpenSCAD 2021 resolves function paths relative to the document root.
                origin = self.span.call_origin(n) if modern_standard() else self.machine.project.root
                try:
                    asset = self.machine.snapshot_asset(origin, value[1], name)
                except (OSError, ValueError, RuntimeError) as error:
                    return self.fail(n, f"Cannot load {name} asset: {error}")
                args[i] = ["file", lit(asset)]
            return ["op", name, lit([key for key, _ in args]), ["vec", *(expr for _, expr in args)]]
        if modern_standard():
            if name == "object":
                return ["op", name, *(item for label, value in args for item in (lit(label), value))]
            if name in ("is_object", "has_key"):
                if len(args) != (1 if name == "is_object" else 2):
                    return self.fail(n, "Invalid arity for " + name)
                return ["op", name, *[value for _, value in args]]
            if name in ("import", "fragments"):
                return self.data_builtin(n, name, args)
        if name == "version" or (not n.arguments and name == "version_num"):
            version = self.machine.native_version()
            day = version[2] if len(version) == 3 else 0
            result = lit(version if name == "version" else version[0]*10000 + version[1]*100 + day)
            return self.evaluate_args(n.arguments, env, result) if modern_standard() else result
        if name == "parent_module":
            if not n.arguments:
                index = lit(1)
            elif len(n.arguments) == 1:
                index = ["op", "parent_selector", args[0][1]]
            else:
                return self.evaluate_args(n.arguments, env, lit(None)) if modern_standard() else lit(None)
            return ["op", "index", ["var", "$#moduleStack"], index]
        missing = self.machine.project.missing_use
        if name not in BUILTINS and (("function", name) in self.scope.unavailable
                                     or (missing and str(missing[0]) == self.span.node_origin(n))):
            # A rejected use exports no declarations. Unknown functions
            # evaluate to undef without evaluating any supplied arguments.
            self.machine.unavailable_calls.append({"name": name, **self.span.position(n)})
            return lit(None)
        # The is_function branch above handles a callable in a let cell.
        # Preallocating the cell must not turn an unknown call into an error
        # before the first assignment (and must not evaluate its arguments).
        binding = env.get(name)
        cell = isinstance(binding, list) and binding[0] == "var" and binding[1].startswith("$#local:")
        if (not self.closure_depth and name not in BUILTINS and (name not in env or cell)
                and name not in self.scope.globals and name not in self.machine.overrides):
            # No callable in the selected dialect or in the complete lexical
            # project. All three CLIs skip the actuals of an unknown function.
            return lit(None)
        return super().named_call(n, env, args)

    def data_builtin(self, n, name, args):
        # Evaluate actuals once in source order, even when a later binding wins.
        formals = ("file", "type") if name == "import" else ("r", "d")
        bound, bindings = {}, []
        for label, expr in args:
            if label is None:
                label = next((key for key in formals if key not in bound), None)
            if label not in formals and not (name == "fragments" and label in self.FRAGMENT_VARIABLES):
                return self.fail(n, "Unsupported argument to " + name)
            if name == "import":
                if expr[0] != "lit" or not isinstance(expr[1], str):
                    return self.fail(n, "JSON import requires a literal filename and type")
                bound[label] = expr[1]
            else:
                slot = self.fresh("fragment")
                bindings.append([slot, expr])
                bound[label] = ["var", slot]
        if name == "import":
            filename = bound.get("file", "")
            if bound.get("type") != "json" and (bound.get("type") or Path(filename).suffix.lower() != ".json"):
                return self.fail(n, "Expected JSON import")
            try:
                from scad_data import json_expression
                return json_expression(self.machine.asset_content(self.span.call_origin(n), filename))
            except (OSError, ValueError, OverflowError, RecursionError) as error:
                return self.fail(n, f"Cannot import JSON: {error}")
        radius = ["op", "/", bound["d"], lit(2)] if "d" in bound else bound.get("r", lit(1))
        values = [bound.get(k, ["dynamic", k]) for k in self.FRAGMENT_VARIABLES]
        op = ["op", "fragments", radius, *values]
        return ["let", bindings, op] if bindings else op

    def arguments(self, ns, env):
        def actual(node):
            if type(node).__name__ == "FunctionLiteral":
                return self.closure(node, env)
            if type(node).__name__ == "Identifier" and isinstance(env.get(node.name), tuple):
                function, lexical = env[node.name]
                return self.closure(function, lexical)
            return self.expr(node, env)
        return [[arg.name.name if hasattr(arg, "name") else None, actual(arg.expr)] for arg in ns]

    def closure(self, node, env, recursive=None):
        if not env and recursive is None and not self.local_symbols:
            # Library initialization can recur while compiling a closure body.
            # Queue each file-scope definition once, independently of its runtime frame.
            site = self.scope, self.span.mapping, self.span.origin, self.span.start, node.position.start_offset
            if site not in self.machine.global_lambdas:
                key = self.fresh("lambda")
                self.machine.global_lambdas[site] = key
                self.machine.pending_lambdas[key] = self, node
            return ["closure", self.machine.global_lambdas[site]]
        key = self.fresh("lambda")
        self.define_closure(key, node, env, recursive)
        return ["closure", key]

    def define_closure(self, key, node, env, recursive):
        self.closure_depth += 1
        try:
            self.define_closure_body(key, node, env, recursive)
        finally:
            self.closure_depth -= 1

    def define_closure_body(self, key, node, env, recursive):
        local = env.copy()
        if recursive is not None:
            local[recursive] = ["var", key]
        params = []
        for param in node.parameters:
            name = param.name.name
            params.append([name, self.expr(param.default, env) if param.default is not None else None])
            local[name] = ["var", name]
        self.machine.functions[key] = {"params": params, "body": self.function_body(node.body, local, node.parameters),
                                       "source": self.span.position(node)}
        from scad_function import function_text
        display = function_text(node, BINARY, string_value, modern_standard())
        if display is not None:
            self.machine.functions[key]["display"] = display
        if modern_standard():
            self.machine.functions[key]["modernArity"] = len(params)
        else:
            self.machine.closure_parameters.add(tuple(name for name, _ in params))
            if self.machine.binding_effects(node.parameters):
                self.machine.functions[key]["effectfulDefaults"] = True

    def echo(self, node, env, body):
        if self.machine.observe_echo:
            return ["echo", self.span.position(node), self.arguments(node.arguments, env), body]
        return self.evaluate_args(node.arguments, env, body, discard_format=self.machine.continuous)

    def evaluate_args(self, arguments, env, body, *, discard_format=False):
        def discarded(value):
            # A resolved built-in str used only to print need not have one
            # spelling across a real interval. A vector evaluates the same
            # operands once, in order, including any calls and assertions.
            if discard_format and value[:2] == ["op", "str"]:
                return ["vec", *(discarded(arg) for arg in value[2:])]
            return value

        bindings = [[self.fresh("argument"), discarded(value)] for _, value in self.arguments(arguments, env)]
        return ["let", bindings, body] if bindings else body

    def bind(self, assignments, env):
        # User function calls inherit special ($) variables dynamically.
        local = env.copy()
        bindings = []
        # Capture a cell only for ordinary names referenced from a lambda
        # before their first write. Earlier calls and RHSs see the outer value.
        assignments = list(assignments)
        reads, seen, slots = set(), set(), {}
        for assignment in assignments:
            name = assignment.name.name
            reads.update(closure_identifiers(assignment.expr))
            if name not in seen and not name.startswith("$") and name in reads:
                slot = "$#local:" + self.fresh(name)
                slots[name] = slot
                bindings.append([slot, self.expr(assignment.name, env)])
                local[name] = ["var", slot]
            seen.add(name)
        introduced = set()
        for assignment in assignments:
            name = assignment.name.name
            if name in slots and name not in introduced:
                introduced.add(name)
                bindings.append([slots[name], self.expr(assignment.expr, local)])
                continue
            if type(assignment.expr).__name__ == "FunctionLiteral":
                key = self.fresh(name)
                values = [[key, self.closure(assignment.expr, local, recursive=name)]]
                new_env = local | {name: ["var", key]}
            else:
                values, new_env = super().bind([assignment], local)
            bindings.extend(values)
            if name not in introduced:
                introduced.add(name)
                local = new_env
                if name.startswith("$") and name != "$children":
                    bindings.append([name, local[name]])
                    local[name] = ["var", name]
        return bindings, local

    def block(self, ns, env):
        bindings, body, _ = self.block_contents(ns, env)
        return ["let", bindings, body] if bindings else body

    def block_contents(self, ns, env):
        ns = ns if isinstance(ns, list) else [ns]
        # Reassignments replace the RHS in the first declaration's slot.
        assignments = {}
        declarations = {}
        statements = []
        for node in ns:
            kind = type(node).__name__
            if kind == "Assignment":
                assignments[node.name.name] = node
            elif kind in ("FunctionDeclaration", "ModuleDeclaration"):
                declarations[kind.removesuffix("Declaration").lower(), node.name.name] = node
            else:
                statements.append(node)
        # A lambda can also appear in a vector, conditional or let initializer.
        def captures_block(node):
            if isinstance(node, list):
                return any(map(captures_block, node))
            if not hasattr(node, "position"):
                return False
            return type(node).__name__ == "FunctionLiteral" or any(
                captures_block(v) for k, v in vars(node).items() if k != "position")

        # A nested function can also return a lambda during initialization.
        # Its body and defaults capture the same cells as a literal in the RHS.
        cells = any(captures_block(a.expr) for a in assignments.values()) or any(
            captures_block(node) for (kind, _), node in declarations.items() if kind == "function")
        if declarations or cells:
            return self.declaration_block(assignments, declarations, statements, env, cells)
        bindings, local = self.bind(assignments.values(), env)
        body = ["op", "concat", *[self.module(child, local) for child in statements]]
        return bindings, body, local

    def declaration_block(self, assignments, declarations, statements, env, cells):
        # A nested declaration sees its defining block, even when called through a
        # sibling or under a same-named loop variable. Private $-slots survive a
        # machine call; let restores the outer frame after a recursive activation.
        compiler = SourceCompiler(self.machine, self.scope, self.span)
        compiler.child_list = self.child_list
        compiler.local_symbols = self.local_symbols.copy()
        for (kind, name), node in declarations.items():
            compiler.local_symbols[kind, name] = self.fresh(kind + ":" + name)

        if any(isinstance(value, tuple) for value in env.values()):
            return [], self.fail(next(iter(declarations.values() or assignments.values())), "Nested closures capturing a function value"), env

        bindings = []
        closure = {}
        for name in dict.fromkeys([*env, *assignments]):
            if name.startswith("$"):
                if name in env and name not in assignments:
                    closure[name] = env[name]
                continue
            # Only expose the old value until this assignment's RHS completes.
            initial = env[name] if name in env else self.expr(assignments[name].name, env)
            # A captured cell initially holds the visible outer value. The
            # assignment below updates the same cell even across closure calls.
            slot = ("$#local:" if cells and name in assignments else "$") + self.fresh(name)
            bindings.append([slot, initial])
            closure[name] = ["var", slot]

        for (kind, name), node in declarations.items():
            key = compiler.local_symbols[kind, name]
            self.machine.local_declarations[key] = node, compiler, closure.copy()

        for name, assignment in assignments.items():
            value = compiler.expr(assignment.expr, closure)
            slot = name if name.startswith("$") else closure[name][1]
            bindings.append([slot, value])
            if name.startswith("$"):
                closure[name] = ["var", name]
        body = ["op", "concat", *[compiler.module(child, closure) for child in statements]]
        # Keep the bindings visible to builtin_children so the caller's special
        # arguments retain their dialect-specific precedence.
        return bindings, body, closure

    def loop_key(self, name):
        # A called function sees the current iteration's special variables.
        return name if name.startswith("$") else super().loop_key(name)

    def probe_scope(self, node, name, body, iteration=None, slot_fields=()):
        # The same physical include can occur twice, even within one declaration.
        # Preserve both the expanded site and its source in the original file.
        root = self.machine.project.root.parent
        position = self.span.position(node)
        frame = lit(["call" if iteration is None else "for",
                     Path(os.path.relpath(self.scope.path, root)).as_posix(),
                     self.span.expansion, node.position.start_offset,
                     Path(os.path.relpath(position["origin"], root)).as_posix(),
                     position["startOffset"], name])
        if iteration is not None:
            # Use the existing loop slot, without evaluating the iterable again.
            frame = ["op", "concat", frame, ["vec", ["var", iteration], *slot_fields]]
        stack = "$#probeStack"
        pushed = ["op", "concat", ["var", stack], ["vec", frame]]
        return ["let", [[stack, pushed]], body]

    def module_loop(self, node, env):
        if self.machine.track_signed_slots and len(node.assignments) == 1:
            assignment, = node.assignments
            vector = assignment.expr
            if (hasattr(assignment, "name") and type(vector).__name__ == "ListComprehension"
                    and len(vector.elements) == 2
                    and not any(type(el).__name__.startswith("ListComp") for el in vector.elements)):
                # Only a direct pair has two fixed source slots. Evaluate it once
                # in the outer environment, before binding the iteration variable.
                name = assignment.name.name
                key = self.loop_key(name)
                values, index = self.fresh("values"), self.fresh("index")
                body = self.block(node.body, env | {name: ["var", key]})
                traced = self.probe_scope(node, name, body, iteration=key,
                                          slot_fields=(["var", index], ["var", values]))
                item = ["op", "index", ["var", values], ["var", index]]
                loop = ["for", index, lit([0, 1]), ["let", [[key, item]], traced]]
                return ["let", [[values, self.expr(vector, env)]], ["op", "flatten1", loop]]

        def wrap(assignment, key, body):
            name = assignment.name.name if hasattr(assignment, "name") else ""
            return self.probe_scope(node, name, body, iteration=key)
        return self.loop(node.assignments, env, lambda local: self.block(node.body, local),
                         wrap if self.machine.track_probes else None)

    @staticmethod
    def root_group(site, body):
        return ["op", "geom_root", lit(site), body] if site is not None else body

    def selected_children(self, n, env, root_site=None, legacy_child=False):
        if modern_standard() and n.arguments:
            actuals = self.arguments(n.arguments, env)
            bindings = [[self.fresh("selector"), expr] for _, expr in actuals]
            selector = None
            for (label, _), (key, _) in zip(actuals, list(bindings)):
                if label == "index" or (label is None and selector is None):
                    selector = ["var", key]
                elif label and label.startswith("$"):
                    bindings.append([label, ["var", key]])
            return ["let", bindings, self.select_children(selector, root_site)]
        # 2021 children reads only the first actual irrespective of its label.
        if self.child_list is None and not legacy_child:
            return lit([])
        selector = self.expr(n.arguments[0].expr, env) if n.arguments else None
        if legacy_child:
            if self.child_list is None:
                return self.evaluate_args(n.arguments[:1], env, lit([]))
            # Deprecated child() falls back to the first child for non-numbers.
            if selector is None:
                selector = lit(0)
            else:
                key = self.fresh("index")
                ref = ["var", key]
                selector = ["let", [[key, selector]], ["if", ["op", "is_num", ref], ref, lit(0)]]
        return self.select_children(selector, root_site)

    def child_count(self):
        if modern_standard():
            return ["op", "index", self.child_list, lit(0)]
        return ["op", "len", self.child_list]

    def select_children(self, selector, root_site):
        modern = modern_standard()
        if self.child_list is None:
            return lit([])
        indices = ["op", "range", lit(0), lit(1), ["op", "-", self.child_count(), lit(1)]]

        def dispatch(selected):
            if not modern:
                return selected
            # One instantiation scope per children() call, even for a vector
            # selecting the same child more than once.
            handler = ["op", "index", self.child_list, lit(1)]
            return ["if", ["op", "is_function", handler], ["invoke", handler, [[None, selected]]], lit([])]

        if selector is None:
            child = self.fresh("child")
            items = (dispatch(indices) if modern else
                     ["op", "flatten1", ["for", child, self.child_list, ["invoke", ["var", child], []]]])
            return self.root_group(root_site, self.group(items))
        selector = ["op", "child_selector", selector]
        index = self.fresh("childIndex")
        value = ["var", index]
        truncate = ["if", ["op", "<", value, lit(0)], ["op", "ceil", value], ["op", "floor", value]]
        rounded = self.fresh("truncatedIndex")
        candidate = self.fresh("candidateIndex")
        item = ["var", candidate]
        match = ["vec", item] if modern else ["invoke", ["op", "index", self.child_list, item], []]
        child = ["if", ["op", "==", ["var", rounded], item], match, lit([])]
        # Keep the selector as a comparison so an interval can prove or refine it.
        number = ["let", [[rounded, truncate]], ["op", "flatten1", ["for", candidate, indices, child]]]
        select = ["if", ["op", "is_num", value], number, lit([])]
        if not modern and not self.machine.geometry:
            return ["op", "flatten1", ["for", index, selector, select]]
        # A numeric selector emits its child directly. Vector and range selectors
        # emit a group, even when every index is out of bounds.
        key = self.fresh("selector")
        ref = ["var", key]
        items = ["op", "flatten1", ["for", index, ref, select]]
        compound = self.root_group(root_site, self.group(dispatch(items)))
        for invalid in ("is_undef", "is_string", "is_bool", "is_function"):
            compound = ["if", ["op", invalid, ref], lit([]), compound]
        if modern:
            compound = ["if", ["op", "is_object", ref], lit([]), compound]
            # An invalid scalar index skips the block; an empty list still opens it.
            selected = self.fresh("selected")
            ids = ["var", selected]
            number = ["let", [[selected, number]], ["if", ["op", "len", ids], dispatch(ids), lit([])]]
        return ["let", [[key, selector]], ["if", ["op", "is_num", ref], ["let", [[index, ref]], number], compound]]

    @staticmethod
    def unwrap_modifiers(child):
        show_only = False
        while type(child).__name__ in ("ModularModifierShowOnly", "ModularModifierHighlight", "ModularModifierBackground"):
            show_only |= type(child).__name__ == "ModularModifierShowOnly"
            child = child.child
        return child, show_only

    def with_children(self, n, env, target, nested_key=None):
        if any(type(child).__name__ in ("FunctionDeclaration", "ModuleDeclaration") for child in n.children):
            return self.fail(n, "Nested callable declarations in deferred child blocks")
        assignments = {child.name.name: child for child in n.children if type(child).__name__ == "Assignment"}
        bindings, child_env = self.bind(assignments.values(), env)
        children = ["vec"]
        for child in n.children:
            # Disable removes the instantiation before $children and indices
            # are assigned, even behind a highlight, background or root mark.
            base, _ = self.unwrap_modifiers(child)
            if type(base).__name__ in ("Assignment", "ModularModifierDisable", "CommentLine", "CommentSpan"):
                continue
            # Capture the caller's lexical frame now. Invocation uses the special
            # variables and module stack active at the eventual children() call.
            key = self.fresh("child")
            self.machine.functions[key] = {"params": [], "source": self.span.position(child),
                                           "body": self.module(child, child_env)}
            children.append(["closure", key])
        if modern_standard():
            # In 2026 only children() opens this scope. Keep its arity
            # available separately so $children never evaluates an initializer.
            key = self.fresh("childScope")
            vector = self.fresh("children")
            index = self.fresh("index")
            invoke = ["invoke", ["op", "index", ["var", vector], ["var", index]], []]
            body = ["op", "flatten1", ["for", index, ["var", "#indices"], invoke]]
            self.machine.functions[key] = {
                "params": [["#indices", None]], "modernArity": 1, "source": self.span.position(n),
                "body": ["let", [*bindings, [vector, children]], body],
            }
            children = ["vec", lit(len(children) - 1), ["closure", key]]
            bindings = []
            actual_env = env
        else:
            actual_env = child_env
            if target is not self.scope:
                bindings = [[self.fresh("shadowed") if name.startswith("$") and name in target.globals else name, value]
                            for name, value in bindings]
        call = self.machine.call(self.scope, target, "module", n.name.name,
                                 self.arguments(n.arguments, actual_env), nested_key, children=children,
                                 child_bindings=bindings)
        if call[0] == "unsupported":
            return self.fail(n, call[1])
        return call

    @staticmethod
    def geom_node(name, args, children):
        return ["op", "geom_node", lit(name), lit([label for label, _ in args]),
                ["vec", *[expr for _, expr in args]], children]

    def group(self, children, name="union"):
        return self.geom_node(name, [], children) if self.machine.geometry else children

    def nonempty_group(self, children, name="union"):
        key = self.fresh("children")
        ref = ["var", key]
        return ["let", [[key, children]], ["if", ["op", "len", ref], self.group(ref, name), lit([])]]

    # OpenSCAD 2021.01 discards excess positional arguments before evaluating them.
    POSITIONAL_COUNTS = {
        "circle": 1, "square": 2, "polygon": 3, "text": 3, "sphere": 1, "cube": 2,
        "cylinder": 4, "polyhedron": 3, "import": 5, "surface": 3, "hull": 0, "minkowski": 1,
        "translate": 1, "rotate": 2, "scale": 1, "resize": 3, "mirror": 1, "multmatrix": 1,
        "color": 2, "offset": 1, "linear_extrude": 8, "rotate_extrude": 4, "projection": 1, "render": 1,
    }

    def fragment_extrusion(self, n):
        # The two-argument binding order is verified on OpenSCAD 2021.01.
        # Larger binding maps can visit arguments in a different order.
        if n.name.name != "rotate_extrude" or len(n.arguments) > 2:
            return False
        # Legacy file arguments can suppress children.
        if any(not hasattr(arg, "name") or arg.name.name == "file" for arg in n.arguments):
            return False
        special = [arg.name.name for arg in n.arguments if arg.name.name.startswith("$")]
        return bool(special) and len(set(special)) == len(special) and set(special) <= set(self.FRAGMENT_VARIABLES)

    CHECKED_ARGUMENTS = {"translate": ("v",), "cube": ("size", "center"), "square": ("size", "center")}

    def builtin_arguments(self, n, env, module=None):
        module = module or n.name.name
        args = self.arguments(n.arguments, env)
        # 2026 eagerly evaluates arguments before Parameters::parse.
        if modern_standard():
            return args
        if module == "linear_extrude":
            # Its positional aliases and evaluation order are resolved together.
            return args
        if self.machine.check_primitive_arguments and module in self.CHECKED_ARGUMENTS:
            # 2021 binds positional slots independently of named ones. An
            # overwritten actual is discarded before evaluation, unlike 2026.
            slots = iter(self.CHECKED_ARGUMENTS[module])
            args = [(label if label is not None else next(slots, None), expr) for label, expr in args]
            args = [(label, expr) for label, expr in args if label is not None]
        # Skipped arguments must not advance the random stream, even when
        # only assertions are observed. Keep the same binding rules for groups.
        bound = []
        positional = 0
        positions = {}
        for name, value in args:
            if name is None:
                positional += 1
                if positional > self.POSITIONAL_COUNTS[module]:
                    continue
            elif name in positions:
                # Replacing a binding does not reinsert the key in the native map.
                bound[positions[name]][1] = value
                continue
            else:
                positions[name] = len(bound)
            bound.append([name, value])
        if self.fragment_extrusion(n):
            # geometry_builtin installs the right-hand binding before lowering
            # the left argument, including reads of another fragment variable.
            return bound
        # Built-ins have no user-defined special defaults. A self-reference
        # reads the caller's value and cannot affect other lexical expressions.
        if all(pure_value(value) or value == ["dynamic", name] for name, value in bound):
            return bound
        # A labelled actual can replace a positional binding of the same formal.
        mixed = positional > 0 and any(not label.startswith("$") for label in positions)
        # A computed primitive dimension may call a helper that reads a
        # sibling fragment parameter. Reject the path only on an actual
        # read. Keep asset staging and mixed positional overrides separate.
        guarded = (not mixed and module in self.PRIMITIVES - {"import", "surface"}
                   and all(key in self.FRAGMENT_VARIABLES for key in positions if key.startswith("$")))
        return self.machine.binding_arguments(bound, other_bindings=mixed, guarded=guarded)

    def builtin_children(self, n, env, special, bindings):
        block_bindings, children, local = self.block_contents(n.children, env)
        if modern_standard():
            # Child assignments shadow actuals locally without changing the
            # parent's tessellation or the caller's dynamic environment.
            return (["let", block_bindings, children] if block_bindings else children), local
        for key, value in block_bindings:
            # Evaluate local initializers. An explicit special actual
            # retains precedence over a same-named block assignment.
            bindings.append([self.fresh("ignored") if key in special else key, value])
        return children, local

    def legacy_linear_arguments(self, args):
        # EvalContext::resolveArguments assigns positional labels independently
        # of named arguments. A replacement retains the key's insertion order.
        slots = iter(("file", "layer", "height", "origin", "scale", "center", "twist", "slices"))
        bound = {}
        for label, value in args:
            if label is None:
                label = next(slots, None)
                if label is None:
                    continue
            if label.startswith("$") and (label in bound or label not in self.FRAGMENT_VARIABLES):
                return None
            bound[label] = value
        # In larger maps even the relative order of height and $fn depends
        # on the other keys and the C++ library used to build OpenSCAD.
        effects = sum(not pure_value(value) and value != ["dynamic", key] for key, value in bound.items())
        if len(bound) > 2 and (effects > 1 or effects and any(key.startswith("$") for key in bound)):
            from scad_profile import legacy_extrusion_order
            labels = tuple(bound)
            orders = self.machine.extrusion_orders
            if labels not in orders:
                orders[labels] = legacy_extrusion_order(labels)
            order = orders[labels]
            if order is None:
                return None
        else:
            order = reversed(bound)
        return [(key, bound[key]) for key in order]

    @staticmethod
    def extrusion_arguments(name, refs):
        # 2026 Parameters::parse skips previously named slots. Normalize the
        # aliases only after this pass. The native CLI resolves conflicts and
        # undef values, which are observable on individual input paths.
        if name == "linear_extrude":
            slots = ("height", "v", "scale", "center", "twist", "slices", "segments", "convexity", "h")
        else:
            slots = ("angle", "start", "convexity", "a")
        bound = {}
        for label, value in refs:
            if label is None:
                label = next((key for key in slots if key not in bound), None)
            if label not in slots or label in bound:
                return refs
            bound[label] = value
        canonical, alias = slots[0], slots[-1]
        if alias in bound and canonical not in bound:
            bound[canonical] = bound.pop(alias)
        return list(bound.items())

    def geometry_asset(self, n, origin, name, value):
        # Keep the conditional in the IR. Only the selected branch may raise
        # an asset error, and no run-time value can name an arbitrary host file.
        if value[0] == "if":
            return ["if", value[1], *(self.geometry_asset(n, origin, name, v) for v in value[2:])]
        if self.machine.ideal_csg and n.name.name == "import" and value[0] != "lit":
            # Evaluate in the caller, including assertions and dynamic bindings.
            node = ["computed_import", value, self.span.position(n)]
            if self.machine.stl_assets:
                node.append(self.machine.stl_table(origin))
            return node
        if value[0] != "lit" or not isinstance(value[1], str):
            return self.fail(n, "Symbolic geometry requires a constant filename on each branch")
        filename = value[1]
        # Path strips a final slash or '/.'. Keep a malformed file argument
        # as a lazy source error, not an invalid IR node in an unchosen arm.
        if self.machine.ideal_csg and name == "import" and filename.rsplit("/", 1)[-1] in ("", "."):
            return self.fail(n, "Expected an import filename")
        if n.name.name.startswith("import_") and Path(filename).suffix.lower() != "." + n.name.name[7:]:
            return self.fail(n, "File extension does not match legacy import format")
        try:
            return lit(self.machine.snapshot_asset(origin, filename, name))
        except (OSError, ValueError, RuntimeError) as error:
            failure = self.fail(n, f"Cannot load {name} asset: {error}")
            if self.machine.ideal_csg and name == "import" and isinstance(error, FileNotFoundError):
                # Legacy format-specific modules retain background-only deferral.
                resource = filename if n.name.name == "import" else None
                self.machine.missing_imports.append((failure, Path(origin).parent / filename, resource))
            return failure

    def geometry_builtin(self, n, env, name):
        # Primitive children are warned about and skipped by all three CLIs.
        args = self.builtin_arguments(n, env, name)
        # In 2021 an include shares its translation unit's directory. A use
        # starts a new unit. Modern geometry uses the declaring file instead.
        origin = self.span.call_origin(n) if modern_standard() and name in ("import", "surface") else self.scope.path
        legacy_linear = not modern_standard() and name == "linear_extrude"
        if legacy_linear and any(k is None for k, _ in args) and any(k == "file" for k, _ in args):
            return self.fail(n, "Conflicting legacy extrusion file arguments")
        embedded_profile = False
        if not modern_standard() and name in ("linear_extrude", "rotate_extrude"):
            for index, (label, value) in enumerate(args):
                if label != "file" and not (index == 0 and label is None):
                    continue
                if value[0] == "lit" and isinstance(value[1], str):
                    if not value[1].lower().endswith(".dxf"):
                        return self.fail(n, "Legacy extrusion requires a DXF file")
                    # A missing file can re-enable children. Require the snapshot
                    # even when only child assertions or echo events are observed.
                    try:
                        key = self.machine.snapshot_asset(origin, value[1], "import")
                    except (OSError, ValueError, RuntimeError) as error:
                        return self.fail(n, f"Cannot load DXF profile: {error}")
                    args[index] = [label, lit(key)]
                    embedded_profile = True
                elif label == "file" or name == "rotate_extrude":
                    return self.fail(n, "Expected a literal DXF filename")
        if name in ("import", "surface"):
            # Capture a finite set of assets at compile time.
            if name == "import" and os.environ.get("USVM_OPENSCAD_STANDARD") != "2026-dev":
                aliases = {"filename": "file", "layername": "layer"}
                args = [(aliases.get(k, k), v) for k, v in args]
            files = [i for i, (label, _) in enumerate(args) if label == "file" or (label is None and i == 0)]
            optional = ({"center", "invert", "convexity"} if name == "surface" else
                        {"layer", "origin", "scale", "convexity", "width", "height", "dpi", *self.FRAGMENT_VARIABLES})
            if len(files) != 1:
                return self.fail(n, "Expected a constant asset and supported named arguments")
            i, = files
            value = args[i][1]
            if name == "import":
                # Pass these names to the native importer. For instance,
                # 2021 centers SVG paths, but ignores center for STL and
                # imports the entire SVG even when id is present.
                optional.update(("id", "center"))
                if os.environ.get("USVM_OPENSCAD_STANDARD") == "2026-dev":
                    optional.add("layername")
            if name == "import" and not modern_standard():
                # builtin_arguments collapses duplicate legacy names. Replaying
                # that call would silently lose the diagnostic on the source.
                labels = [a.name.name for a in n.arguments if hasattr(a, "name")]
                positional = len(n.arguments) - len(labels)
                if ({"center", "id"}.intersection(labels)
                        and (len(set(labels)) != len(labels) or positional != int(args[i][0] is None))):
                    return self.fail(n, "Ambiguous import arguments")
            if any(j != i and label not in optional for j, (label, _) in enumerate(args)):
                return self.fail(n, "Expected a constant asset and supported named arguments")
            args[i] = ["file", self.geometry_asset(n, origin, name, value)]
        special = [label for label, _ in args if label and label.startswith("$")]
        if not modern_standard() and len(set(special)) != len(special):
            return self.fail(n, "Repeated special argument to " + name)
        bindings, refs = [], []
        if modern_standard():
            # Evaluate actuals in the caller before installing any specials.
            temps = [[self.fresh("actual"), expr] for _, expr in args]
            bindings.extend(temps)
            for (label, _), (key, _) in zip(args, temps):
                if name == "import" and label == "layername":
                    # The development build evaluates but ignores this
                    # removed alias. RC1 already normalized it to "layer".
                    continue
                target = bindings if label in special else refs
                target.append([label, ["var", key]])
            if name in ("linear_extrude", "rotate_extrude"):
                refs = self.extrusion_arguments(name, refs)
        else:
            ordered = self.legacy_linear_arguments(args) if legacy_linear else reversed(args)
            if ordered is None:
                return self.fail(n, "Unverified linear_extrude argument order")
            for label, expr in ordered:
                if label in special:
                    bindings.append([label, expr])
                else:
                    key = self.fresh("actual")
                    bindings.append([key, expr])
                    refs.append((label, ["var", key]))
            refs.reverse()
        if self.machine.check_primitive_arguments and name in self.CHECKED_ARGUMENTS:
            # Actuals have already been evaluated. A 2026 named argument
            # overrides the first positional value even when it precedes it.
            parameter = self.CHECKED_ARGUMENTS[name][0]
            positional = next((ref for label, ref in refs if label is None), lit(None))
            value = dict(refs).get(parameter, positional)
            site = dict(self.span.position(n), primitive=name)
            bindings.append([self.fresh("check"), ["primitive_check", site, value]])
        args = refs
        children = lit([])
        if legacy_linear:
            bound = dict(refs)
            if "file" in bound and not embedded_profile:
                # Only a literal DXF may bypass children. Guard dynamic
                # strings before replacing the positional file slot.
                file = bound.pop("file")
                bindings.append([self.fresh("profile"), ["if", ["op", "is_string", file],
                                self.fail(n, "Expected a literal DXF filename"), lit(None)]])
            body, local = self.builtin_children(n, env, special, bindings)
            if not embedded_profile:
                children = body
                if n.arguments and not hasattr(n.arguments[0], "name"):
                    # 2021 looks up the first actual again after applying
                    # child assignments, but only if height is still undef.
                    height = self.expr(n.arguments[0].expr, local)
                    if "height" in bound:
                        height = ["if", ["op", "is_undef", bound["height"]], height, bound["height"]]
                    key = self.fresh("height")
                    bindings.append([key, height])
                    bound["height"] = ["var", key]
            args = list(bound.items())
        elif not embedded_profile and (name in self.GROUPS or name in ("group", "fill")):
            children, _ = self.builtin_children(n, env, special, bindings)
        if name in self.TESSELLATED:
            args = [*args, *[(label, ["dynamic", label]) for label in self.FRAGMENT_VARIABLES]]
        if name in ("group", "fill", "union", "difference", "intersection"):
            return ["let", bindings, self.group(children, "union" if name == "group" else name)]
        result = self.geom_node(name, args, children) if self.machine.geometry else children
        if self.machine.track_probes and name in ("cube", "cylinder"):
            result.append(["var", "$#probeStack"])
        return ["let", bindings, result] if bindings else result

    def module(self, n, env, *, traced=False):
        kind = type(n).__name__
        if self.machine.track_probes and kind == "ModularCall" and not traced:
            return self.probe_scope(n, n.name.name, self.module(n, env, traced=True))
        if kind in ("CommentLine", "CommentSpan", "ModularModifierDisable"):
            return lit([])
        child, show_only = self.unwrap_modifiers(n)
        if show_only:
            if not self.machine.geometry or type(child).__name__ == "ModularModifierDisable":
                return self.module(child, env)
            # Repeated calls at the same source instantiation share a mark.
            site = f"{self.scope.path}:{self.span.expansion}:{n.position.start_offset}"
            if (type(child).__name__ == "ModularCall" and child.name.name == "children"
                    and ("module", "children") not in self.local_symbols and self.scope.resolve("module", "children") is None):
                body = self.selected_children(child, env, root_site=site)
                return self.probe_scope(child, "children", body) if self.machine.track_probes else body
            return self.root_group(site, self.module(child, env))
        if self.machine.geometry:
            if kind == "ModularModifierBackground":
                group = self.nonempty_group(self.module(n.child, env), "background")
                self.machine.background_bindings.append(group[1])
                return group
            if kind in ("ModularIf", "ModularIfElse"):
                no = self.group(self.block(n.false_branch, env)) if kind == "ModularIfElse" else lit([])
                return ["if", self.expr(n.condition, env), self.group(self.block(n.true_branch, env)), no]
            if kind == "ModularFor":
                return self.group(self.module_loop(n, env))
            if kind == "ModularAssert":
                return self.assertion(n, env, self.nonempty_group(self.block(n.children, env)))
        if kind in ("ModularModifierHighlight", "ModularModifierBackground"):
            return self.module(n.child, env)
        if kind == "ModularLet":
            bindings, local = self.bind(n.assignments, env)
            return ["let", bindings, self.group(self.block(n.children, local))]
        if kind == "ModularEcho":
            children = self.block(n.children, env)
            return self.echo(n, env, self.nonempty_group(children) if self.machine.geometry else children)
        if kind == "ModularIntersectionFor":
            return self.group(self.module_loop(n, env), "intersection")
        if kind == "ModularCall":
            name = n.name.name
            local = self.local_symbols.get(("module", name))
            if local is not None:
                if n.children:
                    return self.with_children(n, env, self.scope, local)
                return self.machine.call(self.scope, self.scope, "module", name, self.arguments(n.arguments, env), local)
            target = self.scope.resolve("module", name)
            if target is not None:
                if n.children:
                    return self.with_children(n, env, target)
                return self.machine.call(self.scope, target, "module", name, self.arguments(n.arguments, env))
            if name == "children":
                return self.selected_children(n, env)
            if not modern_standard():
                if name in ("import_stl", "import_dxf", "import_off"):
                    if self.machine.geometry:
                        return self.geometry_builtin(n, env, "import")
                    name = "import"
                if name in ("dxf_linear_extrude", "dxf_rotate_extrude"):
                    return self.geometry_builtin(n, env, name[4:])
                if name == "linear_extrude" or name == "rotate_extrude" and any(
                    (hasattr(arg, "name") and arg.name.name == "file") or
                    (idx == 0 and not hasattr(arg, "name") and type(arg.expr).__name__ == "StringLiteral")
                    for idx, arg in enumerate(n.arguments)
                ):
                    return self.geometry_builtin(n, env, name)
            if not modern_standard() and name == "child":
                return self.selected_children(n, env, legacy_child=True)
            if not modern_standard() and name == "assign":
                # Lexical RHSs use the caller. Earlier specials are visible dynamically.
                local, bindings = env.copy(), []
                for label, value in self.arguments(n.arguments, env):
                    if label is None:
                        continue
                    slot = label if label.startswith("$") else self.fresh(label)
                    bindings.append([slot, value])
                    local[label] = ["var", slot]
                body = self.group(self.block(n.children, local))
                return ["let", bindings, body] if bindings else body
            if self.machine.check_primitive_arguments and name in self.CHECKED_ARGUMENTS:
                return self.geometry_builtin(n, env, name)
            if modern_standard() and (name in self.GROUPS or name in ("group", "fill")):
                return self.geometry_builtin(n, env, name)
            if name in ("union", "difference", "intersection", "group"):
                body = self.group(self.block(n.children, env), "union" if name == "group" else name)
                return body
            if self.machine.geometry and (name in self.PRIMITIVES or name in self.GROUPS):
                return self.geometry_builtin(n, env, name)
            if name in self.PRIMITIVES or name in self.GROUPS:
                specials = [arg.name.name for arg in n.arguments
                            if hasattr(arg, "name") and arg.name.name.startswith("$")]
                if name in ("translate", "mirror", "scale", "rotate", "multmatrix", "color", "resize", "render") and len(specials) == 1:
                    return self.geometry_builtin(n, env, name)
                if self.fragment_extrusion(n):
                    return self.geometry_builtin(n, env, name)
                # The OpenSCAD 2021.01 binding order was checked for one
                # fragment variable and at most one ordinary argument.
                if (name == "offset" and len(n.arguments) <= 2
                        and len(specials) == 1 and specials[0] in self.FRAGMENT_VARIABLES):
                    return self.geometry_builtin(n, env, name)
                args = self.builtin_arguments(n, env, name)
                slots = [[self.fresh("arg"), expr] for _, expr in args]
                if name in self.PRIMITIVES:
                    return ["let", slots, lit([])] if slots else lit([])
                if specials:
                    if name != "rotate_extrude" or specials != ["$fn"]:
                        return self.fail(n, "Special arguments to built-in geometry modules")
                    fn = next(slot for (label, _), (slot, _) in zip(args, slots) if label == "$fn")
                    slots.append(["$fn", ["var", fn]])
                    children, _ = self.builtin_children(n, env, specials, slots)
                    return ["let", slots, children]
                children = self.block(n.children, env)
                return ["let", slots, children] if slots else children
            return self.fail(n, "Unknown module: " + name)
        return super().module(n, env)


def compile_source(source, domains, *, libraries=(), function=None, module=None, contract=None, geometry=None,
                   continuous=False, observe_echo=False, inspect_faces=False, inspect_complexity=False, suggest_probes=False,
                   track_probes=False, track_signed_slots=False, radial_probes=False, ideal_z=False, ideal_csg=False,
                   diagnose_use_errors=False, check_primitive_arguments=False, check_operands=None,
                   snapshot=None, preset_keys=(), stl_assets=()):
    """Build a machine query from an OpenSCAD model or named library entry point."""
    if sum(entry is not None for entry in (function, module, contract)) > 1:
        raise ValueError("Select one function, module, or contract")
    observations = [key for key, enabled in (("polyhedron_faces", inspect_faces),
                                              ("csg_complexity", inspect_complexity),
                                              ("suggest_probes", suggest_probes),
                                              ("track_probes", track_probes)) if enabled]
    if len(observations) + sum((geometry is not None, check_primitive_arguments, check_operands is not None)) > 1:
        raise ValueError("Select one geometry observation or property")
    observation = observations[0] if observations else None
    if track_signed_slots and not track_probes:
        raise ValueError("Signed slots require probe tracking")
    if radial_probes and observation not in ("suggest_probes", "track_probes"):
        raise ValueError("Radial probes require a probe observation")
    if ideal_z and geometry is None:
        raise ValueError("Ideal Z coverage requires a bounds contract")
    if ideal_csg and (geometry is None or ideal_z):
        raise ValueError("Expected one ideal CSG contract")
    stl_assets = tuple(stl_assets)
    if stl_assets:
        import scad_profile
        if not ideal_csg or scad_profile.standard() != "2021.01" or scad_profile.backend() != "CGAL":
            raise ValueError("--stl-asset requires ideal-csg and OpenSCAD 2021.01 with CGAL")
        if len(stl_assets) > 256:
            raise ValueError("At most 256 --stl-asset files are supported")
        if "USVM_OPENSCAD_PROFILE_ID" not in os.environ:
            scad_profile.select_profile("2021.01")
        if snapshot is None:
            from source_series import SourceSnapshot
            snapshot = SourceSnapshot()
    ideal_key = "idealCsgContract" if ideal_csg else "idealZContract" if ideal_z else None
    build_csg = geometry is not None or observation is not None
    if (build_csg or check_primitive_arguments) and (function is not None or contract is not None):
        raise ValueError("Geometry requires a model or module entry point")
    if not isinstance(domains, dict) or any(
        not is_identifier(name) or name.startswith("$")
        or not isinstance(values, list) or not values for name, values in domains.items()
    ):
        raise ValueError("Expected domains mapping OpenSCAD parameter names to nonempty arrays")
    from concurrent.futures import ThreadPoolExecutor

    # Overlap native syntax checking with the Python lowering of the indexed
    # declarations. Preserve native failures even if lowering also failed.
    with ThreadPoolExecutor(max_workers=1) as validator:
        project = SourceProject(source, libraries, diagnose_use_errors=diagnose_use_errors, snapshot=snapshot,
                                validator=validator, allow_invalid_strings=True)
        try:
            program = _lower_project(project, source, domains, function, module, contract, geometry,
                                     observe_echo, observation, ideal_key, build_csg, preset_keys,
                                     check_primitive_arguments, check_operands, track_signed_slots, continuous, stl_assets)
            if stl_assets:
                snapshot.check()
                program["nativeProfileId"] = os.environ["USVM_OPENSCAD_PROFILE_ID"]
            if project.invalid_strings:
                _lower_invalid_strings(program)
            if radial_probes:
                program["radialProbes"] = True
            if track_signed_slots:
                program["trackSignedSlots"] = True
            return program
        finally:
            project.finish_validation()


def _lower_project(project, source, domains, function, module, contract, geometry,
                   observe_echo, observation, ideal_key, build_csg, preset_keys,
                   check_primitive_arguments, check_operands, track_signed_slots, continuous, stl_assets):
    scope = project.scope(project.root)
    name = next((item for item in (function, module, contract) if item is not None), None)
    # Capture command-line inputs in dynamic machine bindings so a formal with
    # the same name cannot shadow an OpenSCAD -D override in another library.
    overrides = {param: "$#input:" + param for param in domains} if name is None else {}
    machine = SourceMachine(project, overrides, build_csg, observe_echo, continuous=continuous,
                            ideal_csg=ideal_key == "idealCsgContract", preset_keys=preset_keys,
                            track_probes=observation == "track_probes", track_signed_slots=track_signed_slots,
                            check_primitive_arguments=check_primitive_arguments, check_operands=check_operands)
    for filename in stl_assets:
        machine.register_stl(filename)

    def postcondition(shapes):
        if observation or ideal_key:
            return shapes
        if geometry is None:
            return lit(True)
        if geometry.get("kind") == "csg_complexity":
            return ["op", "geom_check", lit("csg_complexity:" + str(geometry["maxLiterals"])), shapes]
        if geometry.get("kind") in ("polyhedron_edges", "polyhedron_simple", "polyhedron_planar"):
            return ["op", "geom_check", lit(geometry["kind"] + ":" + geometry["identity"]), shapes]
        return ["op", "geom_check", lit(json.dumps(geometry, allow_nan=False, sort_keys=True)), shapes]

    if name is None:
        actions = []
        for span in scope.statements:
            compiler = SourceCompiler(machine, scope, span)
            actions.append([machine.fresh("statement"), compiler.module(project.node(span), {})])
        goal = machine.initialize(scope, ["let", actions, postcondition(["op", "concat", *[["var", key] for key, _ in actions]])])
        if overrides:
            goal = ["let", [[key, ["var", param]] for param, key in overrides.items()], goal]
    else:
        kind = "module" if module is not None else "function"
        target = scope.resolve(kind, name)
        if target is None:
            raise ValueError(f"No visible {kind} {name} in {project.root}")
        span = target.symbols[kind, name]
        node = project.node(span)
        unknown = domains.keys() - {param.name.name for param in node.parameters}
        if unknown:
            raise ValueError(f"Unknown parameter(s) for {name}: {', '.join(sorted(unknown))}")
        arguments = [[param, ["var", param]] for param in domains]
        call = machine.call(None, target, kind, name, arguments)
        if machine.track_probes:
            call = SourceCompiler(machine, target, span).probe_scope(node, name, call)
        if contract is not None:
            result = ["var", "#result"]
            check = ["if", ["op", "is_bool", result], result,
                     ["unsupported", "Contract must return a Boolean", span.position(node)]]
            goal = ["let", [["#result", call]], check]
        else:
            goal = ["let", [["#result", call]], postcondition(["var", "#result"])]
    preview = observation == "csg_complexity" or not build_csg or (geometry or {}).get("kind") == "csg_complexity"
    defaults = SourceCompiler.CONFIG_DEFAULTS | {"$preview": preview}
    config = [["$#moduleStack", lit([])], *[[key, lit(value)] for key, value in defaults.items()]]
    if machine.track_probes:
        config.append(["$#probeStack", lit([])])
    program = {"inputs": domains, "functions": machine.definitions(), "goal": ["let", config, goal]}
    # A definition can be called both inside and outside %. Bind the
    # context at the call site, after all reachable definitions are known.
    # The selected CSG root must still be checked for an escaping !.
    if machine.missing_imports:
        for failure, path, resource in machine.missing_imports:
            if resource is None and not machine.background_bindings:
                continue
            failure[0] = "missing_import"
            if resource is not None:
                failure.append(resource)
            if project.snapshot is not None:
                project.snapshot.lookup((path,), None)
        for bindings in machine.background_bindings:
            bindings.insert(0, ["$#background", lit(True)])
    # Only after lowering all reachable functions do we know whether argument
    # order can be observed through a default cache or the random stream.
    if not observe_echo and not machine.has_variable_tail_default and not machine.has_random:
        for guard in machine.order_guards:
            guard[:] = guard[1]
    elif not modern_standard() and (machine.has_random or observe_echo):
        orders = machine.binding_orders()
        if orders:
            program["legacyBindingOrders"] = orders
    if project.syntax_errors or project.missing_use:
        program["useDiagnostics"] = {
            "syntaxErrors": [{"origin": str(path), "line": line} for path, line in sorted(project.syntax_errors)],
            "unavailableCalls": machine.unavailable_calls,
        }
        if project.missing_use:
            path, missing_name = project.missing_use
            program["useDiagnostics"]["missingUse"] = {"origin": str(path), "path": missing_name}
    if observe_echo:
        program["observeEcho"] = True
    if ideal_key:
        program[ideal_key] = geometry
    if observation:
        program["observation"] = observation
    if machine.expressions:
        program["expressions"] = machine.expressions
    if machine.dxf_assets:
        program["dxfAssets"] = machine.dxf_assets
    if name is not None:
        program["source"] = span.position(node)
        if project.snapshot is not None and not project.diagnose_use_errors:
            # An included declaration belongs to the translation unit that
            # exports it. It need not be defined in the file we should use.
            project.snapshot.lookup((Path(source),), project.root)
            project.snapshot.entry = project.search, target.path
    return program


def main():
    parser = argparse.ArgumentParser(
        description="Compile an OpenSCAD Boolean contract to machine IR."
    )
    parser.add_argument(
        "snapshot",
        type=Path,
        help="Root directory containing source files and libraries",
    )
    parser.add_argument("source", help="OpenSCAD entry file relative to the root")
    parser.add_argument("function", help="Top-level Boolean contract function")
    parser.add_argument(
        "--inputs",
        type=json.loads,
        required=True,
        help="JSON object mapping parameter names to finite lists of values",
    )
    parser.add_argument(
        "--output",
        required=True,
        type=Path,
        help="Output file for the symbolic machine",
    )
    args = parser.parse_args()
    if not isinstance(args.inputs, dict) or any(
        not isinstance(v, list) or not v for v in args.inputs.values()
    ):
        parser.error("--inputs expects a JSON object of nonempty arrays")
    library = LibraryIR(args.snapshot, [args.source])
    if (
        not library.visible(args.function, library.entries[0])
        or args.function in library.ambiguous
    ):
        parser.error("Contract function is missing or ambiguous in the entry file")
    functions = library.functions_for(args.function)
    formals = {param for param, _ in functions[args.function]["params"]}
    if not set(args.inputs) <= formals:
        parser.error("Every symbolic input must name a contract parameter")
    arguments = [[name, ["var", name]] for name in args.inputs]
    program = {
        "inputs": args.inputs,
        "functions": functions,
        "goal": ["call", args.function, arguments],
    }
    args.output.write_text(
        json.dumps(program, indent=2, allow_nan=False) + "\n", encoding="utf-8"
    )


if __name__ == "__main__":
    main()
