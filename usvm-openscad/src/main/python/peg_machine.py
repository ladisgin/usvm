"""Lower pinned BelfrySCAD PEG declarations to the finite-domain machine IR.

The lexical index finds complete top-level declarations in the include/use closure.
Only a declaration's original source slice is parsed, and positions are rebased to
the file. Unsupported constructs remain explicit instructions on their own paths.
"""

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


from openscad_parser.tokens_2021 import IDENTIFIER, NUMBER, is_identifier


TOKEN = re.compile(
    r'\s+|//[^\n]*|/\*.*?\*/|"(?:\\.|[^"\\])*"|' + NUMBER + '|' + IDENTIFIER + r'|.', re.S
)
BINARY = dict(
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


def read_source(path, snapshot=None):
    # OpenSCAD keeps a literal CR inside a quoted string and drops LF.
    # Universal newline translation would change the program before parsing.
    raw = path.read_bytes()
    if snapshot is not None:
        snapshot.record(path, raw)
    return raw.decode("utf-8")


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
    # A conditional is independent of special bindings only when its
    # condition and BOTH branches are safe, including the untaken one.
    return expr[0] in ("op", "vec", "if") and all(
        pure_value(arg) for arg in expr[2 if expr[0] == "op" else 1 :]
    )


@dataclass
class Slice:
    origin: str
    text: str
    start: int
    end: int
    expansion: int = 0

    def position(self, node):
        pos = node.position
        offset = self.start + pos.start_offset
        return {
            "origin": self.origin,
            "line": self.text.count("\n", 0, self.start) + pos.line,
            "column": pos.column
            if pos.line > 1
            else self.start - self.text.rfind("\n", 0, self.start) - 1 + pos.column,
            "startOffset": offset,
            "endOffset": self.start + pos.end_offset,
        }

    def parse(self):
        from openscad_parser.ast import getASTfromString

        # The pinned PEG parser prints syntax diagnostics to stdout.
        with redirect_stdout(sys.stderr):
            nodes = getASTfromString(self.text[self.start : self.end], origin=self.origin)
        if not isinstance(nodes, list) or len(nodes) != 1:
            raise ValueError(
                f"PEG could not parse declaration in {self.origin} at offset {self.start}"
            )
        return nodes[0]


def declarations(text, origin, *, statements=False, start=0, end=None, fragments=None):
    """Yield directives and top-level declarations, ignoring braces inside comments/strings."""
    tokens = [
        m
        for m in TOKEN.finditer(text, start, len(text) if end is None else end)
        if not m[0].isspace() and not m[0].startswith(("//", "/*"))
    ]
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
            yield first, text[tokens[i + 1].end() : tokens[close].start()].strip(), None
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
        # Native include is textual. A trailing modifier or an incomplete
        # statement can bind to tokens in the including file. Our index
        # treats file boundaries as statement boundaries, so retain the
        # standalone syntax probe whenever that assumption is in doubt.
        if fragments is not None and (depth != 0 or item not in (";", "}") or first in ("else", "}")):
            fragments.add(origin)
        if i + 1 < j:
            span = Slice(origin, text, tokens[i].start(), tokens[j - 1].end())
            if first == "{" and statements and item == "}":
                yield from declarations(text, origin, statements=True,
                                        start=tokens[i].end(), end=tokens[j - 1].start(), fragments=fragments)
            elif first in {"function", "module"}:
                yield first, tokens[i + 1][0], span
            elif tokens[i + 1][0] == "=":
                yield "global", first, span
            elif statements:
                yield "statement", None, span
        i = j


SYNTAX_ERROR = re.compile(r"ERROR: Parser error: syntax error in file (.+), line ([0-9]+)")


def validate_sources(root, paths, search_dirs, *, diagnose_use_errors=False, units=None, missing=None):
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
        compact = units is not None and len(units) < len(paths) and not diagnose_use_errors
        entries = units if compact else paths
        manifest = Path(tmp) / "loaded.d"
        probe.write_text("".join(f"use <{path}>\n" for path in entries), encoding="utf-8")
        options = ["-d", manifest] if compact else []
        run = subprocess.run(
            ["openscad", "-o", Path(tmp) / "syntax.ast", *options, probe],
            cwd=root, env=os.environ | {"OPENSCADPATH": os.pathsep.join(map(str, search_dirs)), "LC_ALL": "C"},
            capture_output=True, text=True, timeout=60,
        )
        diagnostics = run.stderr + run.stdout
        failures = [line for line in diagnostics.splitlines() if line.startswith(("ERROR:", "WARNING: Can't open"))]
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
                if loaded - {probe.resolve()} != expected:
                    # Preserve full validation for incomplete or unfamiliar
                    # dependency manifests. Never reuse results between runs.
                    return validate_sources(root, paths, search_dirs)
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
            loc = self.span.position(msg)
            pos["messageExpression"] = self.span.text[
                loc["startOffset"] : loc["endOffset"]
            ]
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
            return ["op", "member", self.expr(n.left, env), lit(n.member.name)]
        if t == "RangeLiteral":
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
        if name == "version_num" and args:
            # OpenSCAD uses the first actual regardless of its label and never evaluates the rest.
            return ["op", name, args[0][1]]
        if name in ("ord", "chr"):
            # Both use argument order even when labels are present. A bad ord arity skips evaluation.
            if name == "ord" and len(args) != 1:
                return lit(None)
            return ["op", name, *[value for _, value in args]]
        if name == "rands":
            if len(args) not in (3, 4):
                return self.fail(n, "rands expects three or four arguments")
            return ["op", name, *[value for _, value in args]]
        # OpenSCAD's function builtins consume search operands by position, even with labels.
        if name in BUILTINS and (name == "search" or all(k is None for k, _ in args)):
            if name == "search":
                valid = 2 <= len(args) <= 4
            elif name in {"atan2", "cross", "lookup", "pow"}:
                valid = len(args) == 2
            elif name in {"concat", "str"}:
                valid = True
            elif name in {"min", "max"}:
                valid = bool(args)
            else:
                valid = len(args) == 1
            if not valid:
                return self.fail(n, "Unsupported number of arguments to " + name)
            return ["op", name, *[v for _, v in args]]
        return self.fail(n, "Unknown function or arguments: " + name)

    def loop_key(self, name):
        return self.fresh(name)

    def loop(self, assignments, env, body):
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
        inner = self.loop(rest, local, body)
        return ["op", "flatten1", ["for", key, self.expr(a.expr, env), inner]]

    def elements(self, n, env):
        t = type(n).__name__
        if t == "ListCompCFor":
            local = env.copy()
            slots = {}
            initial = []
            for assignment in n.inits:
                name = assignment.name.name
                if name in slots or name.startswith("$"):
                    return self.fail(n, "Repeated or special C-style loop variable")
                slots[name] = self.fresh(name)
                initial.append([slots[name], self.expr(assignment.expr, local)])
                local[name] = ["var", slots[name]]
            introduced = {}
            for assignment in n.incrs:
                name = assignment.name.name
                if name.startswith("$"):
                    return self.fail(n, "Special C-style loop variable")
                if name not in slots:
                    slots[name] = self.fresh(name)
                    seen = introduced[name] = self.fresh("assigned")
                    initial.append([seen, lit(False)])
                    local[name] = ["if", ["var", seen], ["var", slots[name]], self.expr(assignment.name, env)]
            if len({a.name.name for a in n.incrs}) != len(n.incrs):
                return self.fail(n, "Repeated assignment in a C-style increment")
            updates = []
            for assignment in n.incrs:
                name = assignment.name.name
                updates.append([slots[name], self.expr(assignment.expr, local)])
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
            item = self.fresh("item")
            # Each value emitted by the body undergoes OpenSCAD iteration. That
            # expands ranges and strings, drops undef, and retains scalar values.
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
    def __init__(self, source, libraries, *, diagnose_use_errors=False, snapshot=None):
        self.snapshot = snapshot
        self.root = Path(source).resolve()
        self.search = library_paths(self.root, libraries)
        self.files = {}
        self.scopes = {}
        self.parsed = {}
        self.fragments = set()
        self.diagnose_use_errors = diagnose_use_errors
        self.missing_use = None
        entry = self.scope(self.root)
        if self.missing_use and self.missing_use[0] in entry.included:
            raise ValueError("A missing use in the main translation unit cannot be diagnosed")
        self.syntax_errors = validate_sources(self.root.parent, list(map(str, self.files)), self.search,
                                              missing=self.missing_use[1] if self.missing_use else None,
                                              units=None if self.fragments else list(map(str, self.scopes)),
                                              diagnose_use_errors=diagnose_use_errors)
        if self.syntax_errors:
            invalid = {path for path, _ in self.syntax_errors}
            if entry.included & invalid:
                raise ValueError("OpenSCAD source validation failed in the main translation unit")
            for scope in self.scopes.values():
                for dependency in scope.uses:
                    if dependency.included & invalid:
                        scope.unavailable.update(dependency.symbols)
                scope.uses = [dep for dep in scope.uses if not dep.included & invalid]

    def expand(self, path, included, ancestors=()):
        included.add(path)
        if path in ancestors:
            chain = " -> ".join(map(str, (*ancestors, path)))
            raise ValueError(f"Cyclic OpenSCAD include: {chain}")
        if path not in self.files:
            text = read_source(path, self.snapshot)
            self.files[path] = list(declarations(text, str(path), statements=True, fragments=self.fragments))
        for kind, name, span in self.files[path]:
            if kind in ("include", "use"):
                paths = tuple(base / name for base in (path.parent, *self.search))
                target = next((item.resolve() for item in paths if item.is_file()), None)
                if self.snapshot is not None:
                    self.snapshot.lookup(paths, target)
                if target is None:
                    if (kind == "use" and self.diagnose_use_errors and path != self.root
                            and re.fullmatch(r"[a-zA-Z0-9_./ -]+", name)
                            and self.missing_use in (None, (path, name))):
                        self.missing_use = (path, name)
                        continue
                    raise ValueError(f"Cannot resolve {kind} <{name}> from {path}")
                if kind == "include":
                    yield from self.expand(target, included, (*ancestors, path))
                else:
                    yield kind, target, None
            else:
                yield kind, name, span

    def scope(self, path):
        if path in self.scopes:
            return self.scopes[path]
        scope = SourceScope(path)
        self.scopes[path] = scope
        for index, (kind, name, span) in enumerate(self.expand(path, scope.included)):
            # Repeated includes create distinct native module instantiations.
            if span is not None:
                span = replace(span, expansion=index)
            if kind == "use":
                scope.uses.append(self.scope(name))
            elif kind == "global":
                scope.globals[name] = span
            elif kind == "statement":
                scope.statements.append(span)
            else:
                scope.symbols[kind, name] = span
        return scope

    def node(self, span):
        key = span.origin, span.start
        if key not in self.parsed:
            self.parsed[key] = span.parse()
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
    pos = span.position(node)
    return span.text[pos["startOffset"]:pos["endOffset"]]


def entry_file(source, kind, name, libraries=()):
    project = SourceProject(source, libraries)
    scope = project.scope(project.root).resolve(kind, name)
    if scope is None:
        raise ValueError(f"No visible {kind} {name} in {project.root}")
    return scope.path


def discover(source, libraries=()):
    project = SourceProject(source, libraries)
    entry = project.scope(project.root)
    result = {"parameters": [], "functions": [], "modules": [], "files": list(map(str, project.files))}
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


def enter_module(name, body):
    stack = "$#moduleStack"
    pushed = ["op", "concat", ["vec", lit(name)], ["var", stack]]
    return ["let", [[stack, pushed], ["$parent_modules", ["op", "len", ["var", stack]]]], body]


def user_actuals(parameters, args, library_globals):
    # Only unnamed actuals advance the positional cursor. OpenSCAD discards
    # excess and overwritten expressions before evaluating the surviving ones.
    positions = iter(p.name.name for p in parameters)
    supplied = {}
    for label, value in args:
        name = next(positions, None) if label is None else label
        if name is not None:
            supplied.pop(name, None)  # Keep the source order of surviving actuals.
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


class SourceMachine:
    def __init__(self, project, overrides, geometry=False, observe_echo=False):
        self.observe_echo = observe_echo
        self.unavailable_calls = []
        self.project = project
        self.overrides = overrides
        self.geometry = geometry
        self.dxf_assets = {}
        self.dxf_bytes = 0
        self.functions = {}
        self.pending = {}
        self.initializing = set()
        self.global_lambdas = {}
        self.pending_lambdas = {}
        self.expressions = []
        self.local_declarations = {}
        self.serial = 0

    def fresh(self, name):
        self.serial += 1
        return f"#src{self.serial}:{name}"

    def binding_effects(self, params, caller, target):
        if not self.observe_echo:
            return False
        return (any(may_observe(p.default) for p in params)
                or (caller is not target and any(may_observe(self.project.node(span).expr)
                                                  for span in target.globals.values())))

    def user_arguments(self, args, params, caller, target):
        library_globals = target.globals.keys() if target is not caller else set()
        supplied, extras = user_actuals(params, args, library_globals)
        if supplied is None:
            return None, extras
        retained = list(supplied.items())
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
                effects = self.binding_effects(params, caller, target)
                return self.binding_arguments(retained, other_bindings=effects), extras
            if default is not None and supplied.get(name) == ["dynamic", name]:
                retained = [(key, default if value == ["dynamic", name] else value)
                            for key, value in retained]
        if specials and not all(pure_value(value) for _, value in retained):
            return [[name, ["unsupported", "Computed argument with a special formal"]]
                    for name, _ in retained], extras
        return self.binding_arguments(retained, other_bindings=self.binding_effects(params, caller, target)), extras

    def binding_arguments(self, args, *, other_bindings=False):
        # Native user calls evaluate defaults before actuals, then bind supplied
        # parameters through an unordered map. Guard only evaluation of the actuals.
        specials = [(i, name, expr) for i, (name, expr) in enumerate(args) if name and name.startswith("$")]
        if specials and len(args) > 1 and not all(pure_value(v) for _, v in args):
            if len(args) != 2 or len(specials) != 1 or specials[0][2][0] != "lit":
                return [[label, ["unsupported", "Dynamic argument binding order"]]
                        for label, _ in args]
            # In a two-element binding map the second actual is evaluated first.
            # Its special value is visible to the first actual, including called functions.
            index, name, value = specials[0]
            if index == 1:
                label, first = args[0]
                args = [[label, ["let", [[name, value]], first]], args[1]]
        if not self.observe_echo or (not other_bindings and sum(not pure_value(v) for _, v in args) < 2):
            return args
        return [[label, value if pure_value(value) else
                 ["let", [["$#echoBindingOrder", lit(True)]], value]] for label, value in args]

    def share_argument(self, value):
        # The closure and named fallback consume the same syntax in the caller.
        # Keep their evaluation order and diagnostics while serializing that syntax once.
        if value[0] in ("var", "dynamic", "lit", "closure"):
            return value
        index = len(self.expressions)
        self.expressions.append(value)
        return ["expr_ref", index]

    def snapshot_dxf(self, origin, filename):
        if Path(filename).suffix.lower() != ".dxf":
            raise ValueError("Only constant DXF imports are supported in symbolic geometry")
        # Resolve with respect to the declaring SCAD file, including declarations brought in by use/include.
        directory = Path(origin).parent
        path = (directory / filename).resolve(strict=True)
        if not any(path.is_relative_to(root) for root in (directory, *self.project.search)) or not path.is_file():
            raise ValueError("DXF asset must be a regular file in the model or a configured library")
        limit = 16 * 1024 * 1024
        with path.open("rb") as stream:
            content = stream.read(limit + 1)
        if not content or len(content) > limit:
            raise ValueError("DXF asset must contain between 1 byte and 16 MiB")
        if self.project.snapshot is not None:
            self.project.snapshot.lookup((directory / filename,), path)
            self.project.snapshot.record(path, content)
        key = hashlib.sha256(content).hexdigest() + ".dxf"
        if key not in self.dxf_assets:
            if self.dxf_bytes + len(content) > limit:
                raise ValueError("Combined DXF assets exceed 16 MiB")
            self.dxf_assets[key] = base64.b64encode(content).decode("ascii")
            self.dxf_bytes += len(content)
        return key

    def native_version(self):
        if not hasattr(self, "_version"):
            result = subprocess.run(["openscad", "--version"], capture_output=True, text=True, check=True, timeout=15)
            match = re.search(r"OpenSCAD version (\d+)\.(\d+)(?:\.(\d+))?(?:[^.\d]|$)", result.stderr + result.stdout)
            if not match:
                raise ValueError("Cannot determine the installed OpenSCAD version")
            self._version = [int(value or 0) for value in match.groups()]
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
            names = dict.fromkeys([*scope.globals, *self.overrides])
            bindings = []
            for name in names:
                if name in self.overrides:
                    expr = ["var", self.overrides[name]]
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

    def call(self, caller, target, kind, name, args, local_key=None, children=None):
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
            if any(label.startswith("$") for label, _ in args):
                return ["unsupported", "Dynamic argument in a module with children"]
            if any(param.name.name.startswith("$") for param in node.parameters):
                return ["unsupported", "Dynamic parameter in a module with children"]
            args.append(["#children", children])
        # Undeclared ordinary labels introduce lexical names in this body.
        # Specialize by names only, keeping values symbolic and defaults in
        # the original definition scope.
        if extras:
            key += "(" + ",".join(extras) + ")"
        if key not in self.functions:
            self.pending[key] = target, kind, name, node, local_key, extras
        if target is caller:
            call = ["call", key, args]
            return enter_module(name, call) if kind == "module" else call
        # Capture arguments in the caller before entering the library's globals.
        captured = [[self.fresh("arg"), expr] for _, expr in args]
        refs = [[label, ["var", bound]] for (label, _), (bound, _) in zip(args, captured)]
        body = self.initialize(target, ["call", key, refs])
        call = ["let", captured, body] if captured else body
        return enter_module(name, call) if kind == "module" else call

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
            for extra in extras:
                entry["params"].append([extra, None])
                env[extra] = ["var", extra]
            if kind == "module":
                entry["params"].append(["#children", lit([])])
                # Internal lexical bindings also survive ordinary calls made by
                # nested functions that refer to this module's $children.
                slot = "$" + self.fresh("children")
                compiler.child_list = ["var", slot]
                env["$children"] = ["op", "len", compiler.child_list]
                body = compiler.group(compiler.block(node.children, env))
                entry["body"] = ["let", [[slot, ["var", "#children"]]], body]
            else:
                entry["body"] = compiler.expr(node.expr, env)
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
        self.child_list = None
        self.local_symbols = {}

    def fresh(self, name):
        return self.machine.fresh(name)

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
        if kind == "PrimaryCall" and type(n.left).__name__ != "Identifier":
            return ["invoke", self.expr(n.left, env), self.machine.binding_arguments(
                self.arguments(n.arguments, env))]
        if kind == "PrimaryCall":
            name = n.left.name
            args = self.arguments(n.arguments, env)
            if name in env and isinstance(env[name], tuple):
                return self.named_call(n, env, args)
            if name.startswith("$"):
                value = ["dynamic", name]
                invoke = lit(None)  # OpenSCAD forbids calls through special variables.
            elif name in env or name in self.scope.globals or name in self.machine.overrides:
                value = env[name] if name in env else ["var", self.scope.global_key(name)]
                if (name in BUILTINS or ("function", name) in self.local_symbols
                        or self.scope.resolve("function", name) is not None):
                    args = [[label, self.machine.share_argument(expr)] for label, expr in args]
                invoke = ["invoke", value, self.machine.binding_arguments(args)]
            else:
                return self.named_call(n, env, args)
            return ["if", ["op", "is_function", value], invoke, self.named_call(n, env, args)]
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
        if not n.arguments and name in ("version", "version_num"):
            version = self.machine.native_version()
            return lit(version if name == "version" else version[0]*10000 + version[1]*100 + version[2])
        if name == "parent_module":
            if not n.arguments:
                index = lit(1)
            elif len(n.arguments) == 1 and not hasattr(n.arguments[0], "name"):
                index = args[0][1]
            else:
                return self.fail(n, "Unsupported parent_module arguments")
            return ["op", "index", ["var", "$#moduleStack"], index]
        missing = self.machine.project.missing_use
        if name not in BUILTINS and (("function", name) in self.scope.unavailable
                                     or (missing and str(missing[0]) == self.span.origin)):
            # A rejected use exports no declarations. Unknown functions
            # evaluate to undef without evaluating any supplied arguments.
            self.machine.unavailable_calls.append({"name": name, **self.span.position(n)})
            return lit(None)
        return super().named_call(n, env, args)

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
            site = self.scope, self.span.origin, self.span.start, node.position.start_offset
            if site not in self.machine.global_lambdas:
                key = self.fresh("lambda")
                self.machine.global_lambdas[site] = key
                self.machine.pending_lambdas[key] = self, node
            return ["closure", self.machine.global_lambdas[site]]
        key = self.fresh("lambda")
        self.define_closure(key, node, env, recursive)
        return ["closure", key]

    def define_closure(self, key, node, env, recursive):
        local = env.copy()
        if recursive is not None:
            local[recursive] = ["var", key]
        params = []
        for param in node.parameters:
            name = param.name.name
            params.append([name, self.expr(param.default, env) if param.default is not None else None])
            local[name] = ["var", name]
        self.machine.functions[key] = {"params": params, "body": self.expr(node.body, local),
                                       "source": self.span.position(node)}
        if self.machine.binding_effects(node.parameters, self.scope, self.scope):
            self.machine.functions[key]["effectfulDefaults"] = True

    def echo(self, node, env, body):
        if self.machine.observe_echo:
            return ["echo", self.span.position(node), self.arguments(node.arguments, env), body]
        return self.evaluate_args(node.arguments, env, body)

    def evaluate_args(self, arguments, env, body):
        bindings = [[self.fresh("argument"), value] for _, value in self.arguments(arguments, env)]
        return ["let", bindings, body] if bindings else body

    def bind(self, assignments, env):
        # User function calls inherit special ($) variables dynamically.
        local = env.copy()
        bindings = []
        introduced = set()
        for assignment in assignments:
            name = assignment.name.name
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
        bindings, body = self.block_contents(ns, env)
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
        if declarations:
            return self.declaration_block(assignments, declarations, statements, env)
        bindings, local = self.bind(assignments.values(), env)
        body = ["op", "concat", *[self.module(child, local) for child in statements]]
        return bindings, body

    def declaration_block(self, assignments, declarations, statements, env):
        # A nested declaration sees its defining block, even when called through a
        # sibling or under a same-named loop variable. Private $-slots survive a
        # machine call; let restores the outer frame after a recursive activation.
        compiler = SourceCompiler(self.machine, self.scope, self.span)
        compiler.child_list = self.child_list
        compiler.local_symbols = self.local_symbols.copy()
        for (kind, name), node in declarations.items():
            compiler.local_symbols[kind, name] = self.fresh(kind + ":" + name)

        if any(isinstance(value, tuple) for value in env.values()) or any(
            type(node.expr).__name__ == "FunctionLiteral" for node in assignments.values()
        ):
            return [], self.fail(next(iter(declarations.values())), "Nested closures capturing a function value")

        bindings = []
        closure = {}
        for name in dict.fromkeys([*env, *assignments]):
            if name.startswith("$"):
                if name in env and name not in assignments:
                    closure[name] = env[name]
                continue
            # Only expose the old value until this assignment's RHS completes.
            initial = env[name] if name in env else self.expr(assignments[name].name, env)
            slot = "$" + self.fresh(name)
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
        return bindings, body

    def loop_key(self, name):
        # A called function sees the current iteration's special variables.
        return name if name.startswith("$") else super().loop_key(name)

    @staticmethod
    def root_group(site, body):
        return ["op", "geom_root", lit(site), body] if site is not None else body

    def selected_children(self, n, env, root_site=None):
        if not n.arguments:
            if self.child_list is None:
                return lit([])
            child = self.fresh("child")
            items = ["op", "flatten1", ["for", child, self.child_list, ["invoke", ["var", child], []]]]
            return self.root_group(root_site, self.group(items))
        if len(n.arguments) != 1 or hasattr(n.arguments[0], "name"):
            return self.fail(n, "Unsupported children selector")
        index = self.fresh("childIndex")
        value = ["var", index]
        truncate = ["if", ["op", "<", value, lit(0)], ["op", "ceil", value], ["op", "floor", value]]
        number = lit([])
        if self.child_list is not None:
            rounded = self.fresh("truncatedIndex")
            candidate = self.fresh("candidateIndex")
            item = ["var", candidate]
            indices = ["op", "range", lit(0), lit(1), ["op", "-", ["op", "len", self.child_list], lit(1)]]
            child = ["if", ["op", "==", ["var", rounded], item],
                     ["invoke", ["op", "index", self.child_list, item], []], lit([])]
            # Keep the selector as a comparison so an interval can prove or refine it.
            number = ["let", [[rounded, truncate]], ["op", "flatten1", ["for", candidate, indices, child]]]
        select = ["if", ["op", "is_num", value], number, lit([])]
        selector = self.expr(n.arguments[0].expr, env)
        if not self.machine.geometry:
            return ["op", "flatten1", ["for", index, selector, select]]
        if self.child_list is None:
            return lit([])
        # A numeric selector emits its child directly. Vector and range selectors
        # emit a group, even when every index is out of bounds.
        key = self.fresh("selector")
        ref = ["var", key]
        items = ["op", "flatten1", ["for", index, ref, select]]
        compound = self.root_group(root_site, self.group(items))
        for invalid in ("is_undef", "is_string", "is_bool", "is_function"):
            compound = ["if", ["op", invalid, ref], lit([]), compound]
        return ["let", [[key, selector]], ["if", ["op", "is_num", ref], ["let", [[index, ref]], number], compound]]

    def with_children(self, n, env, target, nested_key=None):
        if any(type(child).__name__ in ("FunctionDeclaration", "ModuleDeclaration") for child in n.children):
            return self.fail(n, "Nested callable declarations in deferred child blocks")
        assignments = {child.name.name: child for child in n.children if type(child).__name__ == "Assignment"}
        bindings, child_env = self.bind(assignments.values(), env)
        children = ["vec"]
        for child in n.children:
            if type(child).__name__ in ("Assignment", "ModularModifierDisable", "CommentLine", "CommentSpan"):
                continue
            # Capture the caller's lexical frame now. Invocation uses the special
            # variables and module stack active at the eventual children() call.
            key = self.fresh("child")
            self.machine.functions[key] = {"params": [], "source": self.span.position(child),
                                           "body": self.module(child, child_env)}
            children.append(["closure", key])
        call = self.machine.call(self.scope, target, "module", n.name.name,
                                 self.arguments(n.arguments, child_env), nested_key, children=children)
        if call[0] == "unsupported":
            return self.fail(n, call[1])
        return ["let", bindings, call] if bindings else call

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
        if n.name.name not in ("linear_extrude", "rotate_extrude") or len(n.arguments) > 2:
            return False
        # Legacy file arguments can suppress children. A positional height
        # may be evaluated twice by the native linear_extrude implementation.
        if any(not hasattr(arg, "name") or arg.name.name == "file" for arg in n.arguments):
            return False
        special = [arg.name.name for arg in n.arguments if arg.name.name.startswith("$")]
        return bool(special) and len(set(special)) == len(special) and set(special) <= set(self.FRAGMENT_VARIABLES)

    def builtin_arguments(self, n, env):
        args = self.arguments(n.arguments, env)
        # Primitive arguments may contain assertions even without echo observation.
        # Geometry groups use separate binding rules (notably linear_extrude).
        if not self.machine.observe_echo and (n.name.name not in self.PRIMITIVES or
                                              not any(k and k.startswith("$") for k, _ in args)):
            return args
        bound = []
        positional = 0
        positions = {}
        for name, value in args:
            if name is None:
                positional += 1
                if positional > self.POSITIONAL_COUNTS[n.name.name]:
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
        return self.machine.binding_arguments(bound, other_bindings=mixed)

    def builtin_children(self, n, env, special, bindings):
        block_bindings, children = self.block_contents(n.children, env)
        for key, value in block_bindings:
            # Evaluate local initializers. An explicit special actual
            # retains precedence over a same-named block assignment.
            bindings.append([self.fresh("ignored") if key in special else key, value])
        return children

    def geometry_builtin(self, n, env, name):
        if name == "surface":
            return self.fail(n, "External geometry file in " + name)
        if name in self.PRIMITIVES and any(type(child).__name__ not in ("CommentLine", "CommentSpan")
                                           for child in n.children):
            return self.fail(n, "Primitive " + name + " does not support child modules")
        args = self.builtin_arguments(n, env)
        if name == "linear_extrude" and self.machine.geometry and args:
            # 2021.01 interprets a numeric argument as height only at source
            # position zero, and evaluates it again in the child scope. Moving
            # special arguments to the end would change the native result.
            if args[0][0] is not None and any(label is None for label, _ in args):
                return self.fail(n, "Ambiguous positional height after named linear_extrude argument")
            if args[0][0] is None:
                height = n.arguments[0].expr
                local = {child.name.name for child in n.children
                         if type(child).__name__ in ("Assignment", "FunctionDeclaration")}
                # A single lexical lookup is invariant under unrelated child
                # bindings. Keep rejecting computed and dynamically scoped reads.
                stable = (type(height).__name__ == "Identifier" and not height.name.startswith("$")
                          and height.name not in local and len(n.arguments) == 1)
                if local and type(height).__name__ != "NumberLiteral" and not stable:
                    return self.fail(n, "Positional linear_extrude height may change in child scope")
        if name == "import":
            # Only a statically selected file can be captured in the portable IR.
            files = [i for i, (label, _) in enumerate(args) if label == "file" or (label is None and i == 0)]
            optional = {"layer", "origin", "scale", "convexity", *self.FRAGMENT_VARIABLES}
            if len(files) != 1 or any(i not in files and label not in optional for i, (label, _) in enumerate(args)):
                return self.fail(n, "Expected a constant DXF file and supported named import arguments")
            i, = files
            value = args[i][1]
            if value[0] != "lit" or not isinstance(value[1], str):
                return self.fail(n, "Symbolic geometry requires a constant DXF filename")
            try:
                asset = self.machine.snapshot_dxf(self.span.origin, value[1])
            except (OSError, ValueError, RuntimeError) as error:
                return self.fail(n, f"Cannot import DXF: {error}")
            args[i] = ["file", lit(asset)]
        special = [label for label, _ in args if label and label.startswith("$")]
        if len(set(special)) != len(special):
            return self.fail(n, "Repeated special argument to " + name)
        # Native built-ins bind actuals right-to-left. Earlier arguments see
        # special variables supplied to their right. Ordinary arguments keep
        # the caller's lexical scope.
        bindings, refs = [], []
        for label, expr in reversed(args):
            if label in special:
                bindings.append([label, expr])
            else:
                key = self.fresh("actual")
                bindings.append([key, expr])
                refs.append((label, ["var", key]))
        args = list(reversed(refs))
        children = lit([])
        if name in self.GROUPS:
            children = self.builtin_children(n, env, special, bindings)
        if name in self.TESSELLATED:
            args = [*args, *[(label, ["dynamic", label]) for label in self.FRAGMENT_VARIABLES]]
        result = self.geom_node(name, args, children) if self.machine.geometry else children
        return ["let", bindings, result] if bindings else result

    def module(self, n, env):
        kind = type(n).__name__
        if kind in ("CommentLine", "CommentSpan", "ModularModifierDisable"):
            return lit([])
        modifiers = ("ModularModifierShowOnly", "ModularModifierHighlight", "ModularModifierBackground")
        if kind in modifiers:
            child = n
            show_only = False
            while type(child).__name__ in modifiers:
                show_only |= type(child).__name__ == "ModularModifierShowOnly"
                child = child.child
            if show_only:
                if not self.machine.geometry:
                    return self.module(child, env)
                # Repeated calls at the same source instantiation share a mark.
                site = f"{self.scope.path}:{self.span.expansion}:{n.position.start_offset}"
                if (type(child).__name__ == "ModularCall" and child.name.name == "children"
                        and ("module", "children") not in self.local_symbols and self.scope.resolve("module", "children") is None):
                    return self.selected_children(child, env, root_site=site)
                return self.root_group(site, self.module(child, env))
        if self.machine.geometry:
            if kind == "ModularModifierBackground":
                return self.nonempty_group(self.module(n.child, env), "background")
            if kind in ("ModularIf", "ModularIfElse"):
                no = self.group(self.block(n.false_branch, env)) if kind == "ModularIfElse" else lit([])
                return ["if", self.expr(n.condition, env), self.group(self.block(n.true_branch, env)), no]
            if kind == "ModularFor":
                return self.group(self.loop(n.assignments, env, lambda local: self.block(n.body, local)))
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
            return self.group(self.loop(n.assignments, env, lambda local: self.block(n.body, local)), "intersection")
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
            if name in ("union", "difference", "intersection"):
                # OpenSCAD 2021.01 evaluates only the children of built-in Boolean modules.
                return self.group(self.block(n.children, env), name)
            if self.machine.geometry and (name in self.PRIMITIVES or name in self.GROUPS):
                return self.geometry_builtin(n, env, name)
            if name in self.PRIMITIVES or name in self.GROUPS:
                specials = [arg.name.name for arg in n.arguments
                            if hasattr(arg, "name") and arg.name.name.startswith("$")]
                if self.fragment_extrusion(n):
                    return self.geometry_builtin(n, env, name)
                # The OpenSCAD 2021.01 binding order was checked for one
                # fragment variable and at most one ordinary argument.
                if (name == "offset" and len(n.arguments) <= 2
                        and len(specials) == 1 and specials[0] in self.FRAGMENT_VARIABLES):
                    return self.geometry_builtin(n, env, name)
                args = self.builtin_arguments(n, env)
                slots = [[self.fresh("arg"), expr] for _, expr in args]
                if name in self.PRIMITIVES:
                    return ["let", slots, lit([])] if slots else lit([])
                if specials:
                    if name not in ("rotate_extrude", "linear_extrude") or specials != ["$fn"]:
                        return self.fail(n, "Special arguments to built-in geometry modules")
                    fn = next(slot for (label, _), (slot, _) in zip(args, slots) if label == "$fn")
                    slots.append(["$fn", ["var", fn]])
                    children = self.builtin_children(n, env, specials, slots)
                    return ["let", slots, children]
                children = self.block(n.children, env)
                return ["let", slots, children] if slots else children
            return self.fail(n, "Unknown module: " + name)
        return super().module(n, env)


def compile_source(source, domains, *, libraries=(), function=None, module=None, contract=None, geometry=None,
                   observe_echo=False, inspect_faces=False, inspect_complexity=False, ideal_z=False, diagnose_use_errors=False,
                   snapshot=None):
    """Build a machine query from an OpenSCAD model or named library entry point."""
    if sum(entry is not None for entry in (function, module, contract)) > 1:
        raise ValueError("Select one function, module, or contract")
    if sum((inspect_faces, inspect_complexity, geometry is not None)) > 1:
        raise ValueError("Select one geometry observation or property")
    if ideal_z and geometry is None:
        raise ValueError("Ideal Z coverage requires a bounds contract")
    build_csg = geometry is not None or inspect_faces or inspect_complexity
    if build_csg and (function is not None or contract is not None):
        raise ValueError("Geometry requires a model or module entry point")
    if not isinstance(domains, dict) or any(
        not is_identifier(name) or name.startswith("$")
        or not isinstance(values, list) or not values for name, values in domains.items()
    ):
        raise ValueError("Expected domains mapping OpenSCAD parameter names to nonempty arrays")
    project = SourceProject(source, libraries, diagnose_use_errors=diagnose_use_errors, snapshot=snapshot)
    scope = project.scope(project.root)
    name = next((item for item in (function, module, contract) if item is not None), None)
    # Capture command-line inputs in dynamic machine bindings so a formal with
    # the same name cannot shadow an OpenSCAD -D override in another library.
    overrides = {param: "$#input:" + param for param in domains} if name is None else {}
    machine = SourceMachine(project, overrides, build_csg, observe_echo)
    def postcondition(shapes):
        if inspect_faces or inspect_complexity or ideal_z:
            return shapes
        if geometry is None:
            return lit(True)
        if geometry.get("kind") == "csg_complexity":
            return ["op", "geom_check", lit("csg_complexity:" + str(geometry["maxLiterals"])), shapes]
        if geometry.get("kind") in ("polyhedron_edges", "polyhedron_simple"):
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
        if contract is not None:
            result = ["var", "#result"]
            check = ["if", ["op", "is_bool", result], result,
                     ["unsupported", "Contract must return a Boolean", span.position(node)]]
            goal = ["let", [["#result", call]], check]
        else:
            goal = ["let", [["#result", call]], postcondition(["var", "#result"])]
    preview = inspect_complexity or not build_csg or (geometry or {}).get("kind") == "csg_complexity"
    defaults = SourceCompiler.CONFIG_DEFAULTS | {"$preview": preview}
    config = [["$#moduleStack", lit([])], *[[key, lit(value)] for key, value in defaults.items()]]
    program = {"inputs": domains, "functions": machine.definitions(), "goal": ["let", config, goal]}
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
    if ideal_z:
        program["idealZContract"] = geometry
    if inspect_complexity:
        program["observation"] = "csg_complexity"
    if inspect_faces:
        program["observation"] = "polyhedron_faces"
    if machine.expressions:
        program["expressions"] = machine.expressions
    if machine.dxf_assets:
        program["dxfAssets"] = machine.dxf_assets
    if name is not None:
        program["source"] = span.position(node)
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
