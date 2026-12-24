package io.ksmt.solver.mathsat

import io.ksmt.decl.KDecl
import io.ksmt.decl.KUninterpretedConstDecl
import io.ksmt.expr.KAddArithExpr
import io.ksmt.expr.KAndExpr
import io.ksmt.expr.KApp
import io.ksmt.expr.KConst
import io.ksmt.expr.KDivArithExpr
import io.ksmt.expr.KEqExpr
import io.ksmt.expr.KExpr
import io.ksmt.expr.KFalse
import io.ksmt.expr.KFunctionApp
import io.ksmt.expr.KGeArithExpr
import io.ksmt.expr.KGtArithExpr
import io.ksmt.expr.KImpliesExpr
import io.ksmt.expr.KIteExpr
import io.ksmt.expr.KLeArithExpr
import io.ksmt.expr.KLtArithExpr
import io.ksmt.expr.KMulArithExpr
import io.ksmt.expr.KNotExpr
import io.ksmt.expr.KOrExpr
import io.ksmt.expr.KRealNumExpr
import io.ksmt.expr.KSubArithExpr
import io.ksmt.expr.KTrue
import io.ksmt.expr.KUnaryMinusArithExpr
import io.ksmt.expr.KXorExpr
import io.ksmt.solver.KSolverUnsupportedFeatureException
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KRealSort
import io.ksmt.utils.ArithUtils.bigIntegerValue
import java.math.BigInteger

private const val MAX_DEPTH = 96
private const val MAX_TERMS = 32_768
private const val MAX_VARIABLES = 256
private const val MAX_QUERY_SIZE = 1_048_576
private const val MAX_NUMERAL_BITS = 4096

private fun unsupported(message: String): Nothing = throw KSolverUnsupportedFeatureException(message)

internal fun buildMathSatQuery(trig: KMathSatTrig, assertions: List<KExpr<KBoolSort>>): String =
    MathSatWriter(trig).build(assertions)

private class MathSatWriter(private val trig: KMathSatTrig) {
    private val names = linkedMapOf<KDecl<*>, String>()
    private val body = StringBuilder()
    private var remaining = MAX_TERMS

    fun build(assertions: List<KExpr<KBoolSort>>): String {
        for (assertion in assertions) {
            body.append("(assert ")
            emit(assertion, 0)
            body.appendLine(")")
        }
        val query = buildString {
            appendLine("(set-logic QF_NRAT)")
            for ((decl, name) in names) {
                val sort = if (decl.sort is KBoolSort) "Bool" else "Real"
                appendLine("(declare-fun $name () $sort)")
            }
            append(body)
            appendLine("(check-sat)")
            appendLine("(exit)")
        }
        if (query.length > MAX_QUERY_SIZE) unsupported("MathSAT query too large")
        return query
    }

    private fun emit(expr: KExpr<*>, depth: Int) {
        if (depth > MAX_DEPTH || --remaining < 0 || body.length > MAX_QUERY_SIZE) {
            unsupported("MathSAT expression budget exceeded")
        }
        if (expr.ctx !== trig.ctx) unsupported("Foreign MathSAT expression")
        when (expr) {
            is KTrue -> body.append("true")
            is KFalse -> body.append("false")
            is KRealNumExpr -> body.append(rational(expr))
            is KConst<*> -> body.append(if (expr === trig.pi) "pi" else variable(expr))
            is KApp<*, *> -> application(expr, depth)
            else -> unsupported("Unsupported MathSAT expression")
        }
    }

    private fun variable(expr: KConst<*>): String {
        if (expr.decl !is KUninterpretedConstDecl<*> || (expr.sort !is KRealSort && expr.sort !is KBoolSort)) {
            unsupported("MathSAT requires Real or Bool variables")
        }
        return names.getOrPut(expr.decl) {
            if (names.size >= MAX_VARIABLES) unsupported("Too many MathSAT variables")
            "v${names.size}"
        }
    }

    private fun application(expr: KApp<*, *>, depth: Int) {
        val op = operator(expr)
        val args = expr.args
        when {
            args.isEmpty() && expr is KAndExpr -> body.append("true")
            args.isEmpty() && expr is KOrExpr -> body.append("false")
            args.size == 1 && (expr is KAddArithExpr<*> || expr is KSubArithExpr<*> ||
                expr is KMulArithExpr<*> || expr is KAndExpr || expr is KOrExpr) -> emit(args.single(), depth + 1)
            else -> {
                body.append('(').append(op)
                for (arg in args) {
                    body.append(' ')
                    emit(arg, depth + 1)
                }
                body.append(')')
            }
        }
    }

    @Suppress("ComplexMethod")
    private fun operator(expr: KApp<*, *>): String = when (expr) {
        is KFunctionApp<*> -> {
            if (expr.decl !== trig.sine || expr.args.size != 1 || expr.args.single().sort !is KRealSort) {
                unsupported("Unknown function in MathSAT query")
            }
            "sin"
        }
        is KAndExpr -> "and"
        is KOrExpr -> "or"
        is KNotExpr -> "not"
        is KImpliesExpr -> "=>"
        is KXorExpr -> "xor"
        is KEqExpr<*> -> "="
        is KIteExpr<*> -> "ite"
        is KLtArithExpr<*> -> "<"
        is KLeArithExpr<*> -> "<="
        is KGtArithExpr<*> -> ">"
        is KGeArithExpr<*> -> ">="
        is KAddArithExpr<*> -> "+"
        is KMulArithExpr<*> -> "*"
        is KSubArithExpr<*>, is KUnaryMinusArithExpr<*> -> "-"
        is KDivArithExpr<*> -> {
            val rhs = expr.rhs as? KRealNumExpr ?: unsupported("MathSAT requires a real numeral divisor")
            if (rhs.numerator.bigIntegerValue.signum() == 0) unsupported("Division by zero in MathSAT query")
            "/"
        }
        else -> unsupported("Unsupported MathSAT operation: ${expr.javaClass.simpleName}")
    }
}

private fun rational(expr: KRealNumExpr): String {
    val n = expr.numerator.bigIntegerValue
    val d = expr.denominator.bigIntegerValue
    if (d.signum() == 0 || n.bitLength() > MAX_NUMERAL_BITS || d.bitLength() > MAX_NUMERAL_BITS) {
        unsupported("Invalid or oversized MathSAT numeral")
    }
    val common = n.gcd(d)
    val numerator = n.abs() / common
    val denominator = d.abs() / common
    val text = if (denominator == BigInteger.ONE) numerator.toString() else "(/ $numerator $denominator)"
    return if (n.signum() * d.signum() < 0) "(- $text)" else text
}
