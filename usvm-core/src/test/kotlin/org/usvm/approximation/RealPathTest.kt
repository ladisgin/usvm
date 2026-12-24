package org.usvm.approximation

import io.ksmt.solver.KSolverStatus
import io.ksmt.solver.z3.KZ3Solver
import org.junit.jupiter.api.Test
import org.usvm.approximation.RealPathTerm.Binary
import org.usvm.approximation.RealPathTerm.Input
import org.usvm.approximation.RealPathTerm.Literal
import org.usvm.approximation.RealPathTerm.Op
import org.usvm.approximation.RealPathTerm.Wave
import org.usvm.approximation.TheoryAnswer.SAT
import org.usvm.approximation.TheoryAnswer.UNKNOWN
import org.usvm.approximation.TheoryAnswer.UNSAT
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class RealPathTest {
    private val oracle = RealPathOracle { ctx, constraints, _, timeout ->
        KZ3Solver(ctx).use { solver ->
            solver.assert(constraints)
            when (solver.check(timeout)) {
                KSolverStatus.SAT -> RealPathAnswer(SAT)
                KSolverStatus.UNSAT -> RealPathAnswer(UNSAT)
                KSolverStatus.UNKNOWN -> RealPathAnswer(UNKNOWN)
            }
        }
    }

    private fun assertPath(expected: TheoryAnswer, vararg path: RealPathCondition) {
        assertEquals(expected, oracle.checkPath(path.toList(), 5.seconds).status, path.joinToString())
    }

    private fun point(x: Double) = RealInterval(x, x)

    @Test
    fun negationKeepsTheDomainAndIncludesEqualityOnlyOnTheCorrectSide() {
        val x = Input("x", point(1.0))
        for (relation in RealRelation.values()) {
            val test = RealPathCondition(x, relation, Literal(1.0))
            val holds = relation in setOf(RealRelation.LE, RealRelation.EQ, RealRelation.GE)
            assertPath(if (holds) SAT else UNSAT, test)
            assertPath(if (holds) UNSAT else SAT, test.copy(truth = false))
        }
    }

    @Test
    fun onlyTheMatchingPathCanExcludeTheCounterexample() {
        val x = Input("x", RealInterval(0.0, 1.0))
        val twice = Binary(Op.MUL, x, Literal(2.0), RealInterval(0.0, 2.0))
        val fourTimes = Binary(Op.MUL, x.copy(), Literal(4.0), RealInterval(0.0, 4.0))
        val guard = RealPathCondition(twice, RealRelation.LT, Literal(1.0))
        val violation = RealPathCondition(fourTimes, RealRelation.LT, Literal(2.01), truth = false)
        assertPath(SAT, violation)
        assertPath(UNSAT, guard, violation)
        assertPath(SAT, guard.copy(truth = false), violation)
        assertPath(UNSAT, guard.copy(truth = false), RealPathCondition(fourTimes, RealRelation.LE, Literal(1.99)))
        assertPath(UNSAT, RealPathCondition(twice, RealRelation.NE, twice.copy()))
    }

    @Test
    fun decimalLiteralsDenoteTheExactBinary64Value() {
        val x = Input("x", RealInterval(0.0, 1.0))
        val equality = RealPathCondition(x, RealRelation.EQ, Literal(0.1))
        val exact = RealPathOracle { ctx, constraints, inputs, timeout ->
            KZ3Solver(ctx).use { solver ->
                solver.assert(constraints)
                assertEquals(KSolverStatus.SAT, solver.check(timeout))
                // The closest binary64 to 0.1 is strictly above the rational 1/10.
                solver.assert(with(ctx) { inputs.getValue("x") le mkRealNum(1, 10) })
                assertEquals(KSolverStatus.UNSAT, solver.check(timeout))
            }
            RealPathAnswer(SAT)
        }
        assertEquals(SAT, exact.checkPath(listOf(equality), 5.seconds).status)
    }

    @Test
    fun roundingAtEachInstructionAllowsCancellationAndUnderflow() {
        val large = 9007199254740992.0 // 2^53
        val x = Input("x", point(1.0))
        val sum = Binary(Op.ADD, x, Literal(large), RealInterval(large, large + 2.0))
        val difference = Binary(Op.SUB, sum, Literal(large), RealInterval(0.0, 2.0))
        assertPath(SAT, RealPathCondition(difference, RealRelation.EQ, Literal(0.0)))

        val half = Binary(Op.DIV, Literal(Double.MIN_VALUE), Literal(2.0), point(0.0))
        assertPath(SAT, RealPathCondition(half, RealRelation.EQ, Literal(0.0)))
        assertPath(UNSAT, RealPathCondition(half, RealRelation.NE, Literal(0.0)))
    }

    @Test
    fun circleBoundsRequireMatchingArgumentsAndAllowTrigRoundoff() {
        val a = Input("a", RealInterval(0.0, 90.0))
        val range = RealInterval(0.0, 1.0)
        val sine = Wave(true, a, range)
        val cosine = Wave(false, a.copy(), range)
        val highSine = RealPathCondition(sine, RealRelation.GT, Literal(0.8))
        fun highCosine(angle: RealPathTerm) =
            RealPathCondition(cosine.copy(argument = angle), RealRelation.GT, Literal(0.8))
        assertPath(UNSAT, highSine, highCosine(a.copy()))
        assertPath(SAT, highSine, highCosine(a.copy(name = "b")))
        assertPath(SAT, highSine, highCosine(Binary(Op.SUB, Literal(90.0), a, a.domain)))
        assertPath(
            UNSAT,
            RealPathCondition(cosine, RealRelation.EQ, Literal(0.0)),
            RealPathCondition(sine, RealRelation.EQ, Literal(0.0)),
        )

        // Two identical binary64 approximations of sqrt(1/2) cannot square to exactly one.
        val diagonal = Literal(StrictMath.sqrt(0.5))
        assertPath(
            SAT,
            RealPathCondition(sine, RealRelation.EQ, diagonal),
            RealPathCondition(cosine, RealRelation.EQ, diagonal),
        )
    }

    @Test
    fun invalidOrOversizedExpressionsAreRejectedBeforeEncoding() {
        val x = Input("x", point(1.0))
        assertFailsWith<IllegalArgumentException> { Literal(Double.NaN) }
        assertFailsWith<IllegalArgumentException> { Binary(Op.DIV, x, Literal(-0.0), x.domain) }
        assertFailsWith<IllegalArgumentException> { Binary(Op.DIV, x, x, x.domain) }
        var term: RealPathTerm = x
        repeat(RealPathTerm.MAX_SIZE - 1) { term = Wave(true, term, RealInterval(-1.0, 1.0)) }
        assertEquals(RealPathTerm.MAX_SIZE, term.size)
        assertFailsWith<IllegalArgumentException> { Wave(false, term, RealInterval(-1.0, 1.0)) }
        assertFailsWith<IllegalArgumentException> { Binary(Op.ADD, term, term, RealInterval(-2.0, 2.0)) }
    }

    @Test
    fun aNameMustHaveOneDomainThroughoutTheQuery() {
        val x = Input("x", point(0.0))
        val y = Input("x", point(1.0))
        assertPath(UNKNOWN, RealPathCondition(x, RealRelation.NE, y))
    }

    @Test
    fun theDeadlineIncludesEncodingAndRejectsLateAnswers() {
        val guard = RealPathCondition(Input("x", point(1.0)), RealRelation.GE, Literal(1.0))
        val late = RealPathOracle { _, _, _, remaining ->
            assertTrue(remaining < 20.milliseconds)
            Thread.sleep(25)
            RealPathAnswer(UNSAT)
        }
        assertEquals(UNKNOWN, late.checkPath(listOf(guard), 20.milliseconds).status)
    }

    @Test
    fun emptyOrOverBudgetQueriesReturnUnknownWithoutInvokingTheSolver() {
        val guard = RealPathCondition(Input("x", point(1.0)), RealRelation.GE, Literal(1.0))
        val unused = RealPathOracle { _, _, _, _ -> error("Unexpected solver invocation") }
        assertEquals(UNKNOWN, unused.checkPath(emptyList(), 5.seconds).status)
        assertEquals(UNKNOWN, unused.checkPath(listOf(guard), 999.microseconds).status)
        assertEquals(UNKNOWN, unused.checkPath(List(33) { guard }, 5.seconds).status)
        assertEquals(SAT, oracle.checkPath(List(32) { guard }, 5.seconds).status)
    }
}
