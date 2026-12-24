package io.ksmt.solver.real

import io.ksmt.KContext

/**
 * Check real formulas with the standalone Z3 executable.
 * A transcendental SAT answer is a candidate. See [rawStatus] and [getRationalValue].
 */
class KZ3RealSolver(
    ctx: KContext,
    executable: String = "z3",
    trig: KRealTrig = KRealTrig(ctx)
) : KRealSmtSolver(
    ctx,
    executable,
    trig,
    RealDialect(
        logic = "ALL",
        pi = "pi",
        arguments = listOf("-in", "-smt2"),
        options = listOf("(set-option :smt.arith.nl.transcendental true)"),
        trustTranscendentalSat = false
    )
)
