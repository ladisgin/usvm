package io.ksmt.solver.real

import io.ksmt.KContext

/** Run quantifier-free real arithmetic queries with the standalone cvc5 executable. */
class KCvc5RealSolver(
    ctx: KContext,
    executable: String = "cvc5",
    trig: KRealTrig = KRealTrig(ctx)
) : KRealSmtSolver(
    ctx,
    executable,
    trig,
    RealDialect(logic = "QF_NRAT", pi = "real.pi", arguments = listOf("--lang=smt2"))
)
