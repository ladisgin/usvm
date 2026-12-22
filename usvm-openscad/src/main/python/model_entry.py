"""Syntactic evidence for checking a source file at its own defaults."""
import math
import sys

from openscad_parser.ast import nodes as ast
from openscad_parser.tokens_2021 import modern
from scad_profile import enabled_features


def _file_extrusion(node):
    # In 2021 the first positional string or a file argument supplies the
    # cross-section itself. A positional number can instead specify height.
    if modern() or node.name.name not in ("linear_extrude", "rotate_extrude",
                                           "dxf_linear_extrude", "dxf_rotate_extrude"):
        return False
    if any(hasattr(arg, "name") and arg.name.name == "file" for arg in node.arguments):
        return True
    first = next((a for a in node.arguments if not hasattr(a, "name")), None)
    return first is not None and isinstance(first.expr, ast.StringLiteral)


def _modifiers(node, disabled, rooted):
    # A root mark drops background on the same instantiation and its
    # ancestors. It cannot revive an excluded branch or a '*' instantiation.
    background = disabled == "background"
    selected = False
    while isinstance(node, (ast.ModularModifierHighlight, ast.ModularModifierShowOnly,
                            ast.ModularModifierDisable, ast.ModularModifierBackground)):
        if isinstance(node, ast.ModularModifierDisable):
            disabled = "disable"
        background |= isinstance(node, ast.ModularModifierBackground)
        selected |= isinstance(node, ast.ModularModifierShowOnly)
        node = node.child
    if disabled in (None, "background"):
        disabled = "background" if background and (rooted or not selected) else None
    return node, disabled, rooted or selected


def _number(expr, span):
    negative = isinstance(expr, ast.UnaryMinusOp)
    literal = expr.expr if negative else expr
    if isinstance(literal, ast.NumberLiteral) and math.isfinite(literal.val):
        if not modern() and abs(literal.val) < sys.float_info.min:
            # The 2021 lexer may drop an underflowing numeric token. Even
            # zero in the AST may come from a nonzero mantissa (e.g. 1e-324).
            if literal.val != 0 or span is None:
                return None
            pos = literal.position
            token = span.text[span.start + pos.start_offset:span.start + pos.end_offset]
            if any(c in "123456789" for c in token.lower().partition("e")[0]):
                return None
        return -literal.val if negative else literal.val
    return None


def _literal(expr, span):
    if isinstance(expr, ast.ListComprehension):
        return all(_literal(e, span) for e in expr.elements)
    return isinstance(expr, (ast.StringLiteral, ast.BooleanLiteral, ast.UndefinedLiteral)) or _number(expr, span) is not None


def _nonempty_iterable(expr, span=None):
    """Recognize simple iterables without running comprehensions or materializing a range."""
    if isinstance(expr, ast.ListComprehension):
        return bool(expr.elements) and _literal(expr, span)
    if not isinstance(expr, ast.RangeLiteral):
        return False
    start, step, end = (_number(e, span) for e in (expr.start, expr.step, expr.end))
    if start is None or end is None or not step:
        return False
    if expr.implicit_step and not modern() and start > end:
        start, end = end, start  # 2021 swaps descending bounds, 2026 keeps the implicit +1.
    if (step > 0 and start > end) or (step < 0 and start < end):
        return False
    # The adjusted quotient is one less than the inclusive count (before
    # flooring). OpenSCAD 2021.01 skips module loops at 10,000 elements.
    # Keep larger ranges unresolved even on profiles with higher limits.
    return math.nextafter((end - start) / step, math.inf) < 9_999


def classify_entry(project, scope, primitives, groups):
    """Find one representative call without expanding user modules or executing expressions."""
    if modern():
        groups = groups | {"fill"}
        if "roof" in enabled_features():
            groups = groups | {"roof"}
    else:
        primitives = primitives | {"import_stl", "import_dxf", "import_off"}
        groups = groups | {"dxf_linear_extrude", "dxf_rotate_extrude"}

    def binding(expr, shadowed):
        if isinstance(expr, ast.Identifier) and expr.name not in shadowed and expr.name in scope.globals:
            return project.node(scope.globals[expr.name]).expr
        return expr

    def plain_string(expr, shadowed):
        if isinstance(expr, ast.Identifier) and expr.name.startswith("$"):
            return None
        expr = binding(expr, shadowed)
        # The PEG stores raw tokens. Do not compare escape spellings or multiline strings.
        if isinstance(expr, ast.StringLiteral) and not any(ch in expr.val for ch in "\\\r\n\x00"):
            return expr.val
        return None

    def boolean(expr, shadowed):
        if isinstance(expr, ast.LogicalNotOp):
            value = boolean(expr.expr, shadowed)
            return None if value is None else not value
        if isinstance(expr, (ast.EqualityOp, ast.InequalityOp)):
            left, right = plain_string(expr.left, shadowed), plain_string(expr.right, shadowed)
            if left is None or right is None:
                return None
            return left == right if isinstance(expr, ast.EqualityOp) else left != right
        expr = binding(expr, shadowed)
        return expr.val if isinstance(expr, ast.BooleanLiteral) else None

    def walk(nodes, shadowed, modules, disabled=None, uncertain=None, rooted=False):
        # Declarations apply throughout the block, including before their textual position.
        if not isinstance(nodes, list):
            nodes = [nodes]
        shadowed = shadowed | {n.name.name for n in nodes if isinstance(n, ast.Assignment)}
        modules = modules | {n.name.name for n in nodes if isinstance(n, ast.ModuleDeclaration)}

        for node in nodes:
            if isinstance(node, (ast.Assignment, ast.FunctionDeclaration, ast.ModuleDeclaration,
                                 ast.CommentLine, ast.CommentSpan)):
                continue
            node, hidden, has_root = _modifiers(node, disabled, rooted)

            def children(body, *, skip=None, maybe=None, bindings=()):
                bound = {a.name.name for a in bindings if hasattr(a, "name")}
                return walk(body, shadowed | bound, modules, skip or hidden, uncertain or maybe, has_root)

            if isinstance(node, (ast.ModularIf, ast.ModularIfElse)):
                selected = boolean(node.condition, shadowed)
                maybe = "condition" if selected is None else None
                yield from children(node.true_branch, skip="branch" if selected is False else None, maybe=maybe)
                if isinstance(node, ast.ModularIfElse):
                    yield from children(node.false_branch, skip="branch" if selected is True else None, maybe=maybe)
            elif isinstance(node, (ast.ModularFor, ast.ModularIntersectionFor)):
                nonempty = node.assignments and all(isinstance(a, ast.Assignment) and _nonempty_iterable(a.expr, span)
                                                    for a in node.assignments)
                yield from children(node.body, maybe=None if nonempty else "loop", bindings=node.assignments)
            elif isinstance(node, ast.ModularLet):
                yield from children(node.children, bindings=node.assignments)
            elif isinstance(node, (ast.ModularAssert, ast.ModularEcho)):
                yield from children(node.children)
            elif isinstance(node, ast.ModularCall):
                name = node.name.name
                if name in modules or scope.resolve("module", name) is not None:
                    reason = "module"
                elif name in primitives or _file_extrusion(node):
                    reason = "primitive"
                elif not modern() and name == "assign":
                    yield from children(node.children, bindings=node.arguments)
                    continue
                elif name in groups or name == "group":
                    specials = [a for a in node.arguments if hasattr(a, "name") and a.name.name.startswith("$")]
                    yield from children(node.children, bindings=specials)
                    continue
                else:
                    reason = "unknown_module"
                if hidden:
                    yield node, "disabled", hidden
                elif uncertain or reason == "unknown_module":
                    yield node, "indeterminate", uncertain or reason
                else:
                    yield node, "active", reason
            else:
                raise ValueError(f"Unsupported model statement: {type(node).__name__}")

    best = {"status": "absent"}
    priority = {"absent": 0, "disabled": 1, "indeterminate": 2, "active": 3}
    for span in scope.statements:
        for node, status, reason in walk(project.node(span), set(), set()):
            if priority[status] > priority[best["status"]]:
                best = dict(status=status, reason=reason, name=node.name.name, source=span.position(node))
                if status == "active":
                    return best
    return best
