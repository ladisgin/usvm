package io.ksmt.solver.real

import io.ksmt.KContext
import io.ksmt.decl.KDecl
import io.ksmt.decl.KUninterpretedConstDecl
import io.ksmt.expr.KAddArithExpr
import io.ksmt.expr.KAndExpr
import io.ksmt.expr.KApp
import io.ksmt.expr.KConst
import io.ksmt.expr.KDistinctExpr
import io.ksmt.expr.KDivArithExpr
import io.ksmt.expr.KEqExpr
import io.ksmt.expr.KExpr
import io.ksmt.expr.KFalse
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

internal data class RealDialect(
    val logic: String,
    val pi: String,
    val arguments: List<String>,
    val options: List<String> = emptyList(),
    val trustTranscendentalSat: Boolean = true
)

internal class RealQuery(
    private val ctx: KContext,
    private val dialect: RealDialect,
    assertions: List<KExpr<KBoolSort>>
) {
    private val names = linkedMapOf<KDecl<*>, String>()
    private val body = StringBuilder()
    private var remaining = MAX_TERMS
    var transcendental = false
        private set

    init {
        assertions.forEach {
            body.append("(assert ")
            emit(it, 0)
            body.appendLine(")")
        }
    }

    fun name(variable: KExpr<KRealSort>): String? = (variable as? KConst<*>)?.let { names[it.decl] }

    fun script(value: String? = null): String = buildString {
        appendLine("(set-logic ${dialect.logic})")
        dialect.options.forEach { appendLine(it) }
        if (value != null) appendLine("(set-option :produce-models true)")
        names.forEach { (decl, name) ->
            val sort = if (decl.sort is KBoolSort) "Bool" else "Real"
            appendLine("(declare-fun $name () $sort)")
        }
        append(body)
        appendLine("(check-sat)")
        if (value != null) appendLine("(get-value ($value))")
        appendLine("(exit)")
        if (length > MAX_SIZE) unsupported("Query too large")
    }

    private fun emit(expr: KExpr<*>, depth: Int) {
        if (depth > MAX_DEPTH || --remaining < 0 || body.length > MAX_SIZE) unsupported("Expression budget exceeded")
        if (expr.ctx !== ctx) unsupported("Foreign expression")
        if (expr.sort !is KRealSort && expr.sort !is KBoolSort) unsupported("Expected a real or Boolean term")
        when (expr) {
            is KTrue -> body.append("true")
            is KFalse -> body.append("false")
            is KRealNumExpr -> body.append(rational(expr))
            is KConst<*> -> variable(expr)
            is TrigTerm -> trigonometry(expr, depth)
            is KApp<*, *> -> application(expr, depth)
            else -> unsupported("Unsupported real expression")
        }
    }

    private fun variable(expr: KConst<*>) {
        if (expr.decl !is KUninterpretedConstDecl<*>) unsupported("Unsupported constant")
        body.append(names.getOrPut(expr.decl) { "v${names.size}" })
    }

    private fun trigonometry(expr: TrigTerm, depth: Int) {
        transcendental = true
        when (expr.op) {
            TrigOp.PI -> body.append(dialect.pi)
            TrigOp.SIN, TrigOp.COS -> {
                body.append('(').append(expr.op.name.lowercase()).append(' ')
                emit(checkNotNull(expr.argument), depth + 1)
                body.append(')')
            }
        }
    }

    private fun application(expr: KApp<*, *>, depth: Int) {
        val op = operator(expr)
        val args = expr.args
        when {
            args.isEmpty() && expr is KAndExpr -> body.append("true")
            args.isEmpty() && expr is KOrExpr -> body.append("false")
            args.size < 2 && expr is KDistinctExpr<*> -> body.append("true")
            args.size == 1 && isIdentity(expr) -> emit(args.single(), depth + 1)
            else -> {
                body.append('(').append(op)
                args.forEach {
                    body.append(' ')
                    emit(it, depth + 1)
                }
                body.append(')')
            }
        }
    }

    private fun isIdentity(expr: KApp<*, *>) = expr is KAddArithExpr<*> || expr is KSubArithExpr<*> ||
        expr is KMulArithExpr<*> || expr is KAndExpr || expr is KOrExpr

    @Suppress("ComplexMethod")
    private fun operator(expr: KApp<*, *>): String = when (expr) {
        is KAndExpr -> "and"
        is KOrExpr -> "or"
        is KNotExpr -> "not"
        is KImpliesExpr -> "=>"
        is KXorExpr -> "xor"
        is KEqExpr<*> -> "="
        is KDistinctExpr<*> -> "distinct"
        is KIteExpr<*> -> "ite"
        is KLtArithExpr<*> -> "<"
        is KLeArithExpr<*> -> "<="
        is KGtArithExpr<*> -> ">"
        is KGeArithExpr<*> -> ">="
        is KAddArithExpr<*> -> "+"
        is KMulArithExpr<*> -> "*"
        is KSubArithExpr<*>, is KUnaryMinusArithExpr<*> -> "-"
        is KDivArithExpr<*> -> {
            val divisor = expr.rhs as? KRealNumExpr ?: unsupported("Expected a numeral divisor")
            if (divisor.numerator.bigIntegerValue.signum() == 0) unsupported("Division by zero")
            "/"
        }
        else -> unsupported("Unsupported operation: ${expr.javaClass.simpleName}")
    }

    private fun rational(expr: KRealNumExpr): String {
        val n = expr.numerator.bigIntegerValue
        val d = expr.denominator.bigIntegerValue
        if (d.signum() == 0 || n.bitLength() > MAX_BITS || d.bitLength() > MAX_BITS) unsupported("Invalid numeral")
        val gcd = n.gcd(d)
        val numerator = n.abs() / gcd
        val denominator = d.abs() / gcd
        val value = if (denominator == BigInteger.ONE) "$numerator" else "(/ $numerator $denominator)"
        return if (n.signum() * d.signum() < 0) "(- $value)" else value
    }

    private fun unsupported(message: String): Nothing = throw KSolverUnsupportedFeatureException(message)

    private companion object {
        const val MAX_TERMS = 32_768
        const val MAX_DEPTH = 96
        const val MAX_SIZE = 1_048_576
        const val MAX_BITS = 4096
    }
}
