package io.ksmt.solver.dreal

import io.ksmt.KContext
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
import io.ksmt.expr.KGeArithExpr
import io.ksmt.expr.KGtArithExpr
import io.ksmt.expr.KImpliesExpr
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
import java.math.BigDecimal

internal data class DRealQuery(val smt: String, val variables: Map<String, KDecl<KRealSort>>)

internal fun buildDRealQuery(ctx: KContext, assertions: List<KExpr<KBoolSort>>): DRealQuery =
    QueryWriter(ctx).build(assertions)

private const val MAX_DEPTH = 96
private const val MAX_TERMS = 32_768
private const val MAX_VARIABLES = 256
private const val MAX_QUERY_SIZE = 1_048_576
private const val MAX_NUMERAL_BITS = 4096

private fun unsupported(reason: String): Nothing = throw KSolverUnsupportedFeatureException(reason)

private class QueryWriter(private val ctx: KContext) {
    private val names = linkedMapOf<KDecl<KRealSort>, String>()
    private val body = StringBuilder()
    private var remaining = MAX_TERMS

    fun build(assertions: List<KExpr<KBoolSort>>): DRealQuery {
        for (assertion in assertions) {
            body.append("(assert ")
            emit(assertion, 0)
            body.appendLine(")")
        }
        val smt = buildString {
            appendLine("(set-logic QF_NRA)")
            for (name in names.values) appendLine("(declare-fun $name () Real)")
            append(body)
            appendLine("(check-sat)")
            appendLine("(exit)")
        }
        if (smt.length > MAX_QUERY_SIZE) unsupported("dReal query too large")
        return DRealQuery(smt, names.entries.associate { (decl, name) -> name to decl })
    }

    // Charge occurrences, including repeated uses of a shared subexpression.
    // dReal's let bindings introduce extra variables in the reported box.
    private fun emit(expr: KExpr<*>, depth: Int) {
        if (depth > MAX_DEPTH || --remaining < 0 || body.length > MAX_QUERY_SIZE) {
            unsupported("dReal expression budget exceeded")
        }
        if (expr.ctx !== ctx) unsupported("dReal expression from a different KContext")
        when (expr) {
            is KTrue -> body.append("true")
            is KFalse -> body.append("false")
            is KConst<*> -> body.append(name(expr))
            is KRealNumExpr -> body.append(decimal(expr))
            is KApp<*, *> -> emitApplication(expr, depth)
            else -> unsupported("Unsupported dReal term")
        }
    }

    private fun name(expr: KConst<*>): String {
        if (expr.sort !is KRealSort || expr.decl !is KUninterpretedConstDecl<*>) {
            unsupported("dReal requires real variables")
        }
        @Suppress("UNCHECKED_CAST")
        val decl = expr.decl as KDecl<KRealSort>
        return names.getOrPut(decl) {
            if (names.size >= MAX_VARIABLES) unsupported("Too many dReal variables")
            "v${names.size}"
        }
    }

    private fun emitApplication(expr: KApp<*, *>, depth: Int) {
        val operator = operator(expr)
        val args = expr.args
        when {
            args.isEmpty() && expr is KAndExpr -> body.append("true")
            args.isEmpty() && expr is KOrExpr -> body.append("false")
            // KSMT represents unary negation separately from one-term subtraction.
            args.size == 1 && expr !is KNotExpr && expr !is KUnaryMinusArithExpr<*> ->
                emit(args.single(), depth + 1)
            else -> {
                body.append('(').append(operator)
                for (arg in args) {
                    body.append(' ')
                    emit(arg, depth + 1)
                }
                body.append(')')
            }
        }
    }
}

@Suppress("ComplexMethod")
private fun operator(expr: KApp<*, *>): String = when (expr) {
    is KAndExpr -> "and"
    is KOrExpr -> "or"
    is KXorExpr -> "xor"
    is KNotExpr -> "not"
    is KImpliesExpr -> "=>"
    is KEqExpr<*> -> "="
    is KLtArithExpr<*> -> "<"
    is KLeArithExpr<*> -> "<="
    is KGtArithExpr<*> -> ">"
    is KGeArithExpr<*> -> ">="
    is KAddArithExpr<*> -> "+"
    is KMulArithExpr<*> -> "*"
    is KSubArithExpr<*>, is KUnaryMinusArithExpr<*> -> "-"
    is KDivArithExpr<*> -> {
        val divisor = expr.rhs as? KRealNumExpr ?: unsupported("dReal requires a constant real divisor")
        // Require both divisor and reciprocal to be exactly representable.
        exactValue(divisor, reciprocal = true)
        "/"
    }
    else -> unsupported("Unsupported dReal application: ${expr.javaClass.simpleName}")
}

private fun exactValue(value: KRealNumExpr, reciprocal: Boolean = false): BigDecimal {
    val n = value.numerator.bigIntegerValue
    val d = value.denominator.bigIntegerValue
    if (n.bitLength() > MAX_NUMERAL_BITS || d.bitLength() > MAX_NUMERAL_BITS) {
        unsupported("dReal numeral too large")
    }
    val exact = try {
        if (reciprocal) BigDecimal(d).divide(BigDecimal(n)) else BigDecimal(n).divide(BigDecimal(d))
    } catch (_: ArithmeticException) {
        unsupported("Undefined or inexact dReal numeral")
    }
    val binary = exact.toDouble()
    if (!binary.isFinite() || BigDecimal(binary).compareTo(exact) != 0) {
        unsupported("dReal numeral cannot be represented exactly as binary64")
    }
    return exact
}

private fun decimal(value: KRealNumExpr): String {
    // dReal 4 parses bare integers via int64 and decimal tokens with directed
    // rounding. Emit the full decimal even for integral binary64 values.
    val exact = exactValue(value)
    val magnitude = exact.abs().toPlainString()
    val token = if ('.' in magnitude) magnitude else "$magnitude.0"
    return if (exact.signum() < 0) "(- $token)" else token
}
