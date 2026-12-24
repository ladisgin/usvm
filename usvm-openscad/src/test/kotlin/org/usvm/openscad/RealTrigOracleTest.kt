package org.usvm.openscad

import io.ksmt.KContext
import org.usvm.approximation.AngleUnit
import org.usvm.approximation.RealInterval
import org.usvm.approximation.TheoryAnswer
import org.usvm.approximation.TrigRangeQuery
import org.usvm.approximation.TrigonometricFunction
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration

class RealTrigOracleTest {
    private val query = TrigRangeQuery(
        TrigonometricFunction.SIN, AngleUnit.DEGREES, RealInterval(0.0, 30.0), RealInterval(0.0, 0.5),
    )

    private fun script(name: String, query: TrigRangeQuery): String =
        KContext(simplificationMode = KContext.SimplificationMode.NO_SIMPLIFY).use { ctx ->
            openRealSolver(ctx, name, name).use { solver ->
                ctx.assertRangeViolation(solver, query)
                solver.toSmtLib()
            }
        }

    @Test
    fun solverDialectsUseExactPiAndStrictViolationsOfClosedBounds() {
        for ((name, logic, pi) in listOf(Triple("cvc5", "QF_NRAT", "real.pi"), Triple("z3", "ALL", "pi"))) {
            val text = script(name, query)
            assertContains(text, "(set-logic $logic)")
            assertContains(text, "(assert (<= (/ (* 0 $pi) 180) v0))")
            assertContains(text, "(assert (<= v0 (/ (* 30 $pi) 180)))")
            assertContains(text, "(assert (or (< (sin v0) 0) (> (sin v0) (/ 1 2))))")
            assertFalse("pi_bound" in text)
        }
    }

    @Test
    fun radiansPreserveBinary64EndpointsWithoutDegreeConversion() {
        val radians = query.copy(
            function = TrigonometricFunction.COS, unit = AngleUnit.RADIANS, argument = RealInterval(0.1, 0.5),
        )
        val text = script("cvc5", radians)
        assertContains(text, "(<= (/ 3602879701896397 36028797018963968) v0)")
        assertContains(text, "(<= v0 (/ 1 2))")
        assertContains(text, "(cos v0)")
        assertFalse("pi" in text)
    }

    @Test
    fun tangentBranchesOnBothSignsAndRejectsPoles() {
        val tangent = query.copy(function = TrigonometricFunction.TAN, enclosure = RealInterval(-1.0, 2.0))
        val text = script("z3", tangent)
        val lower = "(* (- 1) (cos v0))"
        val upper = "(* 2 (cos v0))"
        assertContains(text, "(= (cos v0) 0)")
        assertContains(text, "(and (> (cos v0) 0) (or (< (sin v0) $lower) (> (sin v0) $upper)))")
        assertContains(text, "(and (< (cos v0) 0) (or (> (sin v0) $lower) (< (sin v0) $upper)))")
        val reasons = mutableListOf<String>()
        val oracle = RealTrigOracle("z3", "unused") { reasons.add(it) }
        for ((unit, bound) in listOf(AngleUnit.DEGREES to 90.0, AngleUnit.RADIANS to 2.0)) {
            val pole = tangent.copy(unit = unit, argument = RealInterval(0.0, bound))
            assertEquals(TheoryAnswer.UNKNOWN, oracle.check(pole))
        }
        assertEquals(List(2) { "Tangent domain may contain a pole" }, reasons)
    }

    @Test
    fun missingExecutablesAndTimeoutNeverCertifyAnEnclosure() {
        val reasons = mutableListOf<String>()
        val missing = RealTrigOracle("z3", "") { reasons.add(it) }
        val unavailable = RealTrigOracle("z3", "/missing/private/path/to/z3") { reasons.add(it) }
        val timeout = RealTrigOracle("cvc5", "unused", Duration.ZERO) { reasons.add(it) }
        assertEquals(TheoryAnswer.UNKNOWN, missing.check(query))
        assertEquals(TheoryAnswer.UNKNOWN, unavailable.check(query))
        assertEquals(TheoryAnswer.UNKNOWN, timeout.check(query))
        assertEquals(listOf("Missing z3 executable", "Cannot run z3 query", "Solver timeout"), reasons)
    }
}
