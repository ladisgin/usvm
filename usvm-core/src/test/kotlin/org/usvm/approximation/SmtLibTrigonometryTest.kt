package org.usvm.approximation

import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class SmtLibTrigonometryTest {
    private val query = TrigRangeQuery(
        TrigonometricFunction.SIN, AngleUnit.DEGREES,
        RealInterval(-0.1, 30.0), RealInterval(-Double.MIN_VALUE, 0.5),
    )

    @Test
    fun `counterexample query preserves binary64 endpoints and strict violations`() {
        val script = query.toSmtLib(TrigSolver.CVC5)
        assertContains(script, "(set-logic ALL)")
        assertContains(script, "(<= (- 0.1000000000000000055511151231257827021181583404541015625) x)")
        assertContains(script, "(<= x 30)")
        assertContains(script, "(<= ${BigDecimal(Math.nextDown(Math.PI)).toPlainString()} pi_bound)")
        assertContains(script, "(<= pi_bound ${BigDecimal(Math.nextUp(Math.PI)).toPlainString()})")
        assertContains(script, "(sin (/ (* x pi_bound) 180.0))")
        assertContains(script, "(or (< y (- ${BigDecimal(Double.MIN_VALUE).toPlainString()})) (> y 0.5))")
    }

    @Test
    fun `radian query does not introduce a degree conversion and tangent guards poles`() {
        val radians = query.copy(unit = AngleUnit.RADIANS, argument = RealInterval(-0.5, 0.5))
        val script = radians.copy(function = TrigonometricFunction.COS).toSmtLib(TrigSolver.DREAL)
        assertContains(script, "(set-logic QF_NRA)")
        assertContains(script, "(cos x)")
        assertFalse("pi_bound" in script)
        assertContains(radians.copy(function = TrigonometricFunction.TAN).toSmtLib(TrigSolver.DREAL),
            "(/ (sin x) (cos x))")

        val pole = query.copy(function = TrigonometricFunction.TAN, argument = RealInterval(80.0, 100.0))
        assertFailsWith<ArithmeticException> { pole.toSmtLib(TrigSolver.CVC5) }
        assertEquals(TheoryAnswer.UNKNOWN, SmtLibTrigOracle(TrigSolver.CVC5, "missing-solver", 200).check(pole))
    }

    @Test
    fun `missing solver yields an inconclusive answer`(@TempDir tmp: Path) {
        val missing = tmp.resolve("nonexistent").toString()
        assertEquals(TheoryAnswer.UNKNOWN, SmtLibTrigOracle(TrigSolver.CVC5, missing, 200).check(query))
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun `oracle requires one successful solver status with no diagnostics`(@TempDir tmp: Path) {
        fun invoke(solver: TrigSolver, body: String, timeout: Long = 2_000): TheoryAnswer {
            val program = tmp.resolve("solver with spaces").toFile()
            program.writeText("#!/bin/sh\n$body\n")
            check(program.setExecutable(true))
            return SmtLibTrigOracle(solver, program.path, timeout).check(query)
        }
        val cvc5Response = """
            [ "$#" = 3 ] && [ "$1" = --lang ] && [ "$2" = smt2 ] && [ -s "$3" ] || exit 1
            echo unsat
        """.trimIndent()
        assertEquals(TheoryAnswer.UNSAT, invoke(TrigSolver.CVC5, cvc5Response))
        assertEquals(TheoryAnswer.SAT, invoke(TrigSolver.CVC5, "echo sat"))
        assertEquals(TheoryAnswer.DELTA_SAT, invoke(TrigSolver.DREAL,
            "[ \"\$#\" = 1 ] && [ -s \"\$1\" ] && echo 'delta-sat with delta = 1e-3'"))
        for (body in listOf("echo unsat; echo sat", "echo unsat; exit 1", "echo unsat; echo diagnostic >&2",
            "echo 'delta-sat with delta = -1'", "echo 'unsat extra'")) {
            assertEquals(TheoryAnswer.UNKNOWN, invoke(TrigSolver.DREAL, body), body)
        }
        assertEquals(TheoryAnswer.UNKNOWN, invoke(TrigSolver.CVC5, "echo delta-sat"))
        assertEquals(TheoryAnswer.UNKNOWN, invoke(TrigSolver.CVC5, "exec sleep 5", timeout = 100))
    }
}
