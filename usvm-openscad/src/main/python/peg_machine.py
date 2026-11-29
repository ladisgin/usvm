"""Lower pinned BelfrySCAD PEG declarations to the finite-domain machine IR.

The lexical index finds complete top-level declarations in the include/use closure.
Only a declaration's original source slice is parsed, and positions are rebased to
the file. Unsupported constructs remain explicit instructions on their own paths.
"""

from contextlib import redirect_stdout
from dataclasses import dataclass
from pathlib import Path
import argparse
import json
import math
import os
import re
import subprocess
import sys
import tempfile


TOKEN = re.compile(
    r'\s+|//[^\n]*|/\*.*?\*/|"(?:\\.|[^"\\])*"|[a-zA-Z_$][a-zA-Z_0-9$]*|.', re.S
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
    "abs ceil floor round sqrt pow sin cos tan asin acos atan atan2 sign min max len str norm "
    "is_undef is_bool is_num is_string is_list is_function concat search ord chr cross parent_module".split()
)


def lit(value):
    return ["lit", value]


def pure_value(expr):
    """The unused result of these operations cannot conceal a call or a check."""
    if expr[0] in ("lit", "var"):
        return True
    return expr[0] in ("op", "vec") and all(
        pure_value(arg) for arg in expr[2 if expr[0] == "op" else 1 :]
    )


@dataclass
class Slice:
    origin: str
    text: str
    start: int
    end: int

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


def declarations(text, origin, *, statements=False, start=0, end=None):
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
        if i + 1 < j:
            span = Slice(origin, text, tokens[i].start(), tokens[j - 1].end())
            if first == "{" and statements and item == "}":
                yield from declarations(text, origin, statements=True,
                                        start=tokens[i].end(), end=tokens[j - 1].start())
            elif first in {"function", "module"}:
                yield first, tokens[i + 1][0], span
            elif tokens[i + 1][0] == "=":
                yield "global", first, span
            elif statements:
                yield "statement", None, span
        i = j


def validate_sources(root, paths, search_dirs):
    # A use-only probe asks OpenSCAD to parse the entire dependency closure
    # while leaving top-level geometry unevaluated. A parser error in an
    # imported file can produce exit status 0 and still invalidate the input.
    if any(any(ch in path for ch in ">\r\n") for path in paths):
        raise ValueError("Cannot encode entry path in an OpenSCAD use directive")
    with tempfile.TemporaryDirectory() as tmp:
        probe = Path(tmp) / "syntax.scad"
        probe.write_text("".join(f"use <{path}>\n" for path in paths), encoding="utf-8")
        run = subprocess.run(
            ["openscad", "-o", Path(tmp) / "syntax.ast", probe],
            cwd=root, env=os.environ | {"OPENSCADPATH": os.pathsep.join(map(str, search_dirs)), "LC_ALL": "C"},
            capture_output=True, text=True, timeout=60,
        )
        diagnostics = run.stderr + run.stdout
        if run.returncode or re.search(r"^(?:ERROR:|WARNING: Can't open)", diagnostics, re.M):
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
        for kind, name, span in declarations(path.read_text(encoding="utf-8"), origin):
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
        return f"#{name}{self.serial}"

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
        if not 1 <= len(n.arguments) <= 2 or any(
            hasattr(a, "name") for a in n.arguments
        ):
            return self.fail(n)
        pos = self.span.position(n)
        condition = self.expr(n.arguments[0].expr, env)
        if len(n.arguments) == 2:
            msg = n.arguments[1].expr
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
        if t == "StringLiteral" and "\\" in n.val:
            return self.fail(n, "Escaped string literal")
        if t in ("NumberLiteral", "BooleanLiteral", "StringLiteral"):
            return lit(n.val)
        if t == "UndefinedLiteral":
            return lit(None)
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
        if t == "PrimaryMember" and n.member.name in ("x", "y", "z"):
            return [
                "op",
                "index",
                self.expr(n.left, env),
                lit("xyz".index(n.member.name)),
            ]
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
            name = n.left.name
            args = self.arguments(n.arguments, env)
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
            if name == "search" and any(k is not None for k, _ in args):
                labels = [
                    "match_value",
                    "string_or_vector",
                    "num_returns_per_match",
                    "index_col_num",
                ]
                slots = [None, None, lit(1), lit(0)]
                used = set()
                positional = 0
                for k, v in args:
                    if k is not None and k not in labels:
                        return self.fail(n, "Unsupported search argument")
                    index = positional if k is None else labels.index(k)
                    if index >= len(labels) or index in used:
                        return self.fail(n, "Ambiguous search argument")
                    slots[index] = v
                    used.add(index)
                    positional += k is None
                if slots[0] is None or slots[1] is None:
                    return self.fail(n, "Missing search argument")
                return ["op", name, *slots]
            if name in BUILTINS and all(k is None for k, _ in args):
                if name == "search":
                    valid = 2 <= len(args) <= 4
                elif name in {"atan2", "cross", "pow"}:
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
        return self.fail(n)

    def loop_key(self, name):
        return self.fresh(name)

    def loop(self, assignments, env, body):
        if not assignments:
            return body(env)
        a, *rest = assignments
        key = self.loop_key(a.name.name)
        inner = self.loop(rest, env | {a.name.name: ["var", key]}, body)
        return ["op", "flatten1", ["for", key, self.expr(a.expr, env), inner]]

    def elements(self, n, env):
        t = type(n).__name__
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
    def __init__(self, source, libraries):
        self.root = Path(source).resolve()
        self.search = library_paths(self.root, libraries)
        self.files = {}
        self.scopes = {}
        self.parsed = {}
        self.scope(self.root)
        validate_sources(self.root.parent, list(map(str, self.files)), self.search)

    def expand(self, path, ancestors=()):
        if path in ancestors:
            chain = " -> ".join(map(str, (*ancestors, path)))
            raise ValueError(f"Cyclic OpenSCAD include: {chain}")
        if path not in self.files:
            self.files[path] = list(declarations(path.read_text(encoding="utf-8"), str(path), statements=True))
        for kind, name, span in self.files[path]:
            if kind in ("include", "use"):
                target = next(((base / name).resolve() for base in (path.parent, *self.search)
                               if (base / name).is_file()), None)
                if target is None:
                    raise ValueError(f"Cannot resolve {kind} <{name}> from {path}")
                if kind == "include":
                    yield from self.expand(target, (*ancestors, path))
                else:
                    yield kind, target, None
            else:
                yield kind, name, span

    def scope(self, path):
        if path in self.scopes:
            return self.scopes[path]
        scope = SourceScope(path)
        self.scopes[path] = scope
        for kind, name, span in self.expand(path):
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


class SourceMachine:
    def __init__(self, project, overrides):
        self.project = project
        self.overrides = overrides
        self.functions = {}
        self.pending = {}
        self.initializing = set()
        self.closure_globals = {}
        self.inlining = set()
        self.serial = 0

    def fresh(self, name):
        self.serial += 1
        return f"#src{self.serial}:{name}"

    def stored_closures(self, scope):
        """Recognize inert closure literals, aliases, and literal lookup tables.

        Bodies and default arguments run only on invocation. A table may be
        carried through initialization when every leaf is either literal data
        or a previously initialized closure. Calls and checks are always eager.
        """
        if scope not in self.closure_globals:
            stored = set()
            for name, span in scope.globals.items():
                if name in self.overrides or name.startswith("$"):
                    continue
                pending = [self.project.node(span).expr]
                contains_closure = False
                while pending:
                    node = pending.pop()
                    kind = type(node).__name__
                    if kind == "FunctionLiteral" or (kind == "Identifier" and node.name in stored):
                        contains_closure = True
                    elif kind == "ListComprehension":
                        pending.extend(node.elements)
                    elif kind not in ("NumberLiteral", "StringLiteral", "BooleanLiteral", "UndefinedLiteral"):
                        break
                else:
                    if contains_closure:
                        stored.add(name)
            self.closure_globals[scope] = stored
        return self.closure_globals[scope]

    def initialize(self, scope, body):
        if scope.path in self.initializing:
            return ["unsupported", "Cycle in library global initializers: " + str(scope.path)]
        self.initializing.add(scope.path)
        try:
            names = dict.fromkeys([*scope.globals, *self.overrides])
            bindings = [[scope.global_key(name), lit(None)] for name in names if not name.startswith("$")]
            for name in names:
                if name in self.overrides:
                    expr = ["var", self.overrides[name]]
                elif name in self.stored_closures(scope):
                    # The slot starts as undef. Mark it as opaque only when its
                    # initializer is reached, preserving forward-reference behavior.
                    expr = lit(True)
                else:
                    span = scope.globals[name]
                    node = self.project.node(span)
                    expr = SourceCompiler(self, scope, span).expr(node.expr, {})
                bindings.append([scope.global_key(name), expr])
            return ["let", bindings, body] if bindings else body
        finally:
            self.initializing.remove(scope.path)

    def call(self, caller, target, kind, name, args):
        key = f"{kind}:{target.path}:{name}"
        if key not in self.functions:
            self.pending[key] = target, kind, name
        if target is caller:
            return ["call", key, args]
        # Capture arguments in the caller before entering the library's globals.
        captured = [[self.fresh("arg"), expr] for _, expr in args]
        refs = [[label, ["var", bound]] for (label, _), (bound, _) in zip(args, captured)]
        body = self.initialize(target, ["call", key, refs])
        return ["let", captured, body] if captured else body

    def definitions(self):
        while self.pending:
            key, (scope, kind, name) = self.pending.popitem()
            span = scope.symbols[kind, name]
            node = self.project.node(span)
            compiler = SourceCompiler(self, scope, span)
            entry = self.functions[key] = {"source": span.position(node), "params": []}
            env = {}
            for param in node.parameters:
                pname = param.name.name
                entry["params"].append([pname, compiler.expr(param.default, {}) if param.default else None])
                env[pname] = ["var", pname]
            if kind == "module":
                # Calls carrying children are specialized at their call site.
                env["$children"] = lit(0)
                entry["body"] = compiler.block(node.children, env)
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

    def __init__(self, machine, scope, span):
        super().__init__(None, span)
        self.machine = machine
        self.scope = scope
        self.children = []

    def fresh(self, name):
        return self.machine.fresh(name)

    def expr(self, n, env):
        kind = type(n).__name__
        if kind == "Identifier":
            name = n.name
            if name in env:
                return self.fail(n, "Function as value") if isinstance(env[name], tuple) else env[name]
            if name in self.machine.stored_closures(self.scope):
                slot = ["var", self.scope.global_key(name)]
                return ["if", slot, self.fail(n, "Reading a stored function value: " + name), lit(None)]
            if name in self.CONFIG_DEFAULTS:
                return ["var", name]
            if name in self.scope.globals or name in self.machine.overrides:
                if name.startswith("$"):
                    return self.fail(n, "Dynamic global outside the profile: " + name)
                return ["var", self.scope.global_key(name)]
            if name not in env and not name.startswith("$") and name != "PI":
                # OpenSCAD reports an unknown lexical variable as undef.
                return lit(None)
        if kind == "PrimaryCall" and hasattr(n.left, "name"):
            name = n.left.name
            if name not in env and name in self.machine.stored_closures(self.scope):
                return self.fail(n, "Calling a stored function value: " + name)
            target = self.scope.resolve("function", name)
            if name not in env and target is not None:
                return self.machine.call(self.scope, target, "function", name, self.arguments(n.arguments, env))
            if name == "parent_module":
                return self.fail(n, "Module call-stack introspection")
        if kind == "EchoOp":
            return self.evaluate_args(n.arguments, env, self.expr(n.body, env))
        if kind == "CommentedExpr":
            return self.expr(n.expr, env)
        return super().expr(n, env)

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
            values, new_env = super().bind([assignment], local)
            bindings.extend(values)
            if name not in introduced:
                introduced.add(name)
                local = new_env
                if name in self.CONFIG_DEFAULTS:
                    bindings.append([name, local[name]])
                    local[name] = ["var", name]
        return bindings, local

    def block(self, ns, env):
        ns = ns if isinstance(ns, list) else [ns]
        # Reassignments replace the RHS in the first declaration's slot.
        assignments = {}
        statements = []
        for node in ns:
            kind = type(node).__name__
            if kind == "Assignment":
                assignments[node.name.name] = node
            elif kind in ("FunctionDeclaration", "ModuleDeclaration"):
                return self.fail(node, "Nested declarations in a module block")
            else:
                statements.append(node)
        bindings, local = self.bind(assignments.values(), env)
        body = ["op", "concat", *[self.module(child, local) for child in statements]]
        return ["let", bindings, body] if bindings else body

    def loop_key(self, name):
        # A called function sees the current iteration's special variables.
        return name if name in self.CONFIG_DEFAULTS else super().loop_key(name)

    def selected_children(self, n, env):
        if not n.arguments:
            return ["op", "concat", *self.children]
        if len(n.arguments) != 1 or hasattr(n.arguments[0], "name"):
            return self.fail(n, "Unsupported children selector")
        index = self.fresh("childIndex")
        # for handles both a single index and a range or vector of indices.
        selected = lit([])
        value = ["var", index]
        rounded = self.fresh("truncatedIndex")
        for i, child in reversed(list(enumerate(self.children))):
            selected = ["if", ["op", "==", ["var", rounded], lit(i)], child, selected]
        truncate = ["if", ["op", "<", value, lit(0)], ["op", "ceil", value], ["op", "floor", value]]
        number = ["let", [[rounded, truncate]], selected]
        select = ["if", ["op", "is_num", value], number, lit([])]
        return ["op", "flatten1", ["for", index, self.expr(n.arguments[0].expr, env), select]]

    def with_children(self, n, env, target):
        name = n.name.name
        key = target.path, name
        if key in self.machine.inlining:
            return self.fail(n, "Recursive module calls with deferred children")
        span = target.symbols["module", name]
        module = self.machine.project.node(span)
        compiler = SourceCompiler(self.machine, target, span)
        # Child expressions retain the caller's lexical names. Inlined formal
        # parameters below get fresh machine names, so they cannot capture them.
        if any(type(child).__name__ in ("Assignment", "FunctionDeclaration", "ModuleDeclaration")
               for child in n.children):
            return self.fail(n, "Declarations in deferred child blocks")
        self.machine.inlining.add(key)
        try:
            compiler.children = [self.module(child, env) for child in n.children
                                 if type(child).__name__ != "ModularModifierDisable"]
            args = self.arguments(n.arguments, env)
            params = [p.name.name for p in module.parameters]
            captured, supplied = [], {}
            positional = 0
            for label, expr in args:
                if label is None:
                    if positional >= len(params):
                        return self.fail(n, "Extra argument to " + name)
                    label = params[positional]
                    positional += 1
                if label not in params or label in supplied:
                    return self.fail(n, "Unsupported argument binding for " + name)
                bound = self.fresh(label)
                captured.append([bound, expr])
                supplied[label] = ["var", bound]
            defaults, local = [], {"$children": lit(len(compiler.children))}
            for param in module.parameters:
                pname = param.name.name
                if pname.startswith("$"):
                    return self.fail(n, "Dynamic parameter in a module with children")
                bound = self.fresh(pname)
                defaults.append([bound, compiler.expr(param.default, {})])
                local[pname] = supplied.get(pname, ["var", bound])
            body = ["let", defaults, compiler.block(module.children, local)]
            if target is not self.scope:
                body = self.machine.initialize(target, body)
            return ["let", captured, body]
        finally:
            self.machine.inlining.remove(key)

    def module(self, n, env):
        kind = type(n).__name__
        if kind in ("CommentLine", "CommentSpan", "ModularModifierDisable"):
            return lit([])
        if kind in ("ModularModifierHighlight", "ModularModifierBackground"):
            return self.module(n.child, env)
        if kind == "ModularLet":
            bindings, local = self.bind(n.assignments, env)
            return ["let", bindings, self.block(n.children, local)]
        if kind == "ModularEcho":
            return self.evaluate_args(n.arguments, env, self.block(n.children, env))
        if kind == "ModularIntersectionFor":
            return self.loop(n.assignments, env, lambda local: self.block(n.body, local))
        if kind == "ModularCall":
            name = n.name.name
            target = self.scope.resolve("module", name)
            if target is not None:
                if n.children:
                    return self.with_children(n, env, target)
                return self.machine.call(self.scope, target, "module", name, self.arguments(n.arguments, env))
            if name == "children":
                return self.selected_children(n, env)
            if name in self.PRIMITIVES:
                return self.evaluate_args(n.arguments, env, lit([]))
            if name in self.GROUPS:
                if any(hasattr(arg, "name") and arg.name.name.startswith("$") for arg in n.arguments):
                    return self.fail(n, "Special arguments to built-in geometry modules")
                return self.evaluate_args(n.arguments, env, self.block(n.children, env))
            return self.fail(n, "Unknown module: " + name)
        return super().module(n, env)


def compile_source(source, domains, *, libraries=(), function=None, module=None, contract=None):
    """Build a machine query from an OpenSCAD model or named library entry point."""
    if sum(entry is not None for entry in (function, module, contract)) > 1:
        raise ValueError("Select one function, module, or contract")
    if not isinstance(domains, dict) or any(
        not isinstance(name, str) or not re.fullmatch(r"[A-Za-z_][A-Za-z_0-9]*", name)
        or not isinstance(values, list) or not values for name, values in domains.items()
    ):
        raise ValueError("Expected domains mapping OpenSCAD parameter names to nonempty arrays")
    project = SourceProject(source, libraries)
    scope = project.scope(project.root)
    name = next((item for item in (function, module, contract) if item is not None), None)
    # Capture command-line inputs in dynamic machine bindings so a formal with
    # the same name cannot shadow an OpenSCAD -D override in another library.
    overrides = {param: "$#input:" + param for param in domains} if name is None else {}
    machine = SourceMachine(project, overrides)
    if name is None:
        actions = []
        for span in scope.statements:
            compiler = SourceCompiler(machine, scope, span)
            actions.append([machine.fresh("statement"), compiler.module(project.node(span), {})])
        goal = machine.initialize(scope, ["let", actions, lit(True)])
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
            goal = ["let", [["#result", call]], lit(True)]
    config = [[key, lit(value)] for key, value in SourceCompiler.CONFIG_DEFAULTS.items()]
    program = {"inputs": domains, "functions": machine.definitions(), "goal": ["let", config, goal]}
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
