package io.ksmt.solver.mathsat

import io.ksmt.KContext
import io.ksmt.decl.KConstDecl
import io.ksmt.expr.KApp
import io.ksmt.expr.KExpr
import io.ksmt.sort.KRealSort

/** Real trigonometric terms for the MathSAT QF_NRAT encoder. */
class KMathSatTrig(internal val ctx: KContext) {
    // A fresh declaration cannot alias a user function, even with identical spelling.
    internal val sine = ctx.mkFreshFuncDecl("sin", ctx.realSort, listOf(ctx.realSort))
    val pi: KExpr<KRealSort> = PiDecl(ctx).apply()

    fun sin(x: KExpr<KRealSort>): KExpr<KRealSort> {
        ctx.ensureContextMatch(x)
        return sine.apply(listOf(x))
    }

    fun cos(x: KExpr<KRealSort>): KExpr<KRealSort> = with(ctx) {
        ensureContextMatch(x)
        sin(pi / mkRealNum(2) - x)
    }

    fun radians(degrees: KExpr<KRealSort>): KExpr<KRealSort> = with(ctx) {
        ensureContextMatch(degrees)
        degrees * pi / mkRealNum(180)
    }

    fun sinDegrees(x: KExpr<KRealSort>): KExpr<KRealSort> = sin(radians(x))

    fun cosDegrees(x: KExpr<KRealSort>): KExpr<KRealSort> = cos(radians(x))

    // A dedicated declaration keeps pi distinct from any free real variable.
    private class PiDecl(ctx: KContext) : KConstDecl<KRealSort>(ctx, "pi", ctx.realSort) {
        override fun apply(args: List<KExpr<*>>): KApp<KRealSort, *> {
            require(args.isEmpty()) { "pi takes no arguments" }
            return ctx.mkConstApp(this)
        }
    }
}
