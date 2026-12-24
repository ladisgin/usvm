package io.ksmt.solver.real

import io.ksmt.KContext
import io.ksmt.cache.hash
import io.ksmt.cache.mkAstInterner
import io.ksmt.expr.KExpr
import io.ksmt.expr.printer.ExpressionPrinter
import io.ksmt.expr.transformer.KTransformerBase
import io.ksmt.solver.KSolverUnsupportedFeatureException
import io.ksmt.sort.KRealSort

private const val HALF_TURN_DEGREES = 180

/** Real SMT-LIB terms. All angles are in radians unless explicitly marked as degrees. */
class KRealTrig(internal val ctx: KContext) {
    private val terms = mkAstInterner<TrigTerm>(ctx.operationMode, ctx.astManagementMode)
    val pi: KExpr<KRealSort> = TrigTerm(ctx, TrigOp.PI, null)

    fun sin(x: KExpr<KRealSort>): KExpr<KRealSort> = apply(TrigOp.SIN, x)
    fun cos(x: KExpr<KRealSort>): KExpr<KRealSort> = apply(TrigOp.COS, x)
    fun radians(degrees: KExpr<KRealSort>): KExpr<KRealSort> = with(ctx) {
        ensureContextMatch(degrees)
        degrees * pi / mkRealNum(HALF_TURN_DEGREES)
    }

    fun sinDegrees(x: KExpr<KRealSort>): KExpr<KRealSort> = sin(radians(x))
    fun cosDegrees(x: KExpr<KRealSort>): KExpr<KRealSort> = cos(radians(x))

    private fun apply(op: TrigOp, x: KExpr<KRealSort>): TrigTerm {
        check(ctx.isActive) { "KContext is closed" }
        ctx.ensureContextMatch(x)
        return terms.intern(TrigTerm(ctx, op, x))
    }
}

internal enum class TrigOp { PI, SIN, COS }

// A solver unaware of this extension must never treat a sine as an unconstrained function.
internal class TrigTerm(
    ctx: KContext,
    val op: TrigOp,
    val argument: KExpr<KRealSort>?
) : KExpr<KRealSort>(ctx) {
    override val sort: KRealSort get() = ctx.realSort

    override fun print(printer: ExpressionPrinter) {
        if (argument == null) {
            printer.append("pi")
        } else {
            printer.append("(${op.name.lowercase()} ")
            printer.append(argument)
            printer.append(")")
        }
    }

    override fun internHashCode(): Int = hash(op, argument)
    override fun internEquals(other: Any): Boolean =
        other is TrigTerm && other.ctx === ctx && other.op == op && other.argument === argument

    override fun accept(transformer: KTransformerBase): KExpr<KRealSort> =
        throw KSolverUnsupportedFeatureException("Real trigonometric terms require the real SMT-LIB encoder")
}
