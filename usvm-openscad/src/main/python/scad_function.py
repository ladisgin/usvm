"""Display a closure from its original syntax, before lowering lexical names to machine slots."""
from decimal import Decimal, ROUND_HALF_UP, localcontext


def number_text(value):
    # Match ValueOperations.render, including the scientific notation thresholds.
    if value == 0:
        return "0"
    with localcontext() as context:
        context.prec = 6
        context.rounding = ROUND_HALF_UP
        decimal = Decimal.from_float(float(value)).normalize()
        if not decimal.is_finite():
            raise ValueError("non-finite function literal")
        exponent = decimal.adjusted()
        if -5 <= exponent <= 5:
            return format(decimal, "f")
        return f"{decimal.scaleb(-exponent):f}e{exponent:+d}"


def function_text(node, binary, decode_string, modern):
    def args(items):
        return ", ".join((item.name.name + " = " if hasattr(item, "name") else "") + expr(item.expr)
                         for item in items)

    def expr(n):
        kind = type(n).__name__
        if kind == "Identifier":
            return n.name
        if kind == "NumberLiteral":
            return number_text(n.val)
        if kind == "StringLiteral":
            escaped = decode_string(n.val).translate(str.maketrans({
                "\\": "\\\\", '"': '\\"', "\t": "\\t", "\n": "\\n", "\r": "\\r",
            }))
            return '"' + escaped + '"'
        if kind == "UndefinedLiteral":
            return "undef"
        if kind == "BooleanLiteral":
            return "true" if n.val else "false"
        if kind == "FunctionLiteral":
            params = ", ".join(p.name.name + (" = " + expr(p.default) if p.default is not None else "")
                               for p in n.parameters)
            return f"function({params}) {expr(n.body)}"
        if kind == "CommentedExpr":
            return expr(n.expr)
        if kind in binary:
            return f"({expr(n.left)} {binary[kind]} {expr(n.right)})"
        if kind in ("UnaryMinusOp", "LogicalNotOp", "BitwiseNotOp"):
            return {"UnaryMinusOp": "-", "LogicalNotOp": "!", "BitwiseNotOp": "~"}[kind] + expr(n.expr)
        if kind == "TernaryOp":
            return f"({expr(n.condition)} ? {expr(n.true_expr)} : {expr(n.false_expr)})"
        if kind == "PrimaryIndex":
            return f"{expr(n.left)}[{expr(n.index)}]"
        if kind == "PrimaryMember":
            return f"{expr(n.left)}.{n.member.name}"
        if kind == "PrimaryCall":
            target = expr(n.left)
            if type(n.left).__name__ != "Identifier":
                target = f"({target})"
            return f"{target}({args(n.arguments)})"
        if kind in ("AssertOp", "EchoOp"):
            call = "assert" if kind == "AssertOp" else "echo"
            return f"{call}({args(n.arguments)})" + (" " + expr(n.body) if n.body is not None else "")
        if kind == "LetOp":
            return f"let({args(n.assignments)}) {expr(n.body)}"
        if kind == "RangeLiteral":
            middle = "" if n.implicit_step else expr(n.step) + " : "
            return f"[{expr(n.start)} : {middle}{expr(n.end)}]"
        if kind == "ListComprehension":
            return "[" + ", ".join(map(expr, n.elements)) + "]"
        if kind == "ListCompCFor":
            return f"for({args(n.inits)};{expr(n.condition)};{args(n.incrs)}) {expr(n.body)}"
        if kind == "ListCompFor":
            body = expr(n.body)
            if modern:
                return f"for({args(n.assignments)}) ({body})"
            for assignment in reversed(n.assignments):
                body = f"for({args([assignment])}) ({body})"
            return body
        if kind == "ListCompLet":
            return f"let({args(n.assignments)}) ({expr(n.body)})"
        if kind == "ListCompEach":
            return f"each ({expr(n.body)})"
        if kind in ("ListCompIf", "ListCompIfElse"):
            suffix = f" else ({expr(n.false_expr)})" if kind == "ListCompIfElse" else ""
            return f"if({expr(n.condition)}) ({expr(n.true_expr)}){suffix}"
        raise ValueError("unknown function syntax")

    try:
        return expr(node)
    except (ValueError, OverflowError, RecursionError):
        # An unprintable expression must not make the closure itself unusable.
        return None
