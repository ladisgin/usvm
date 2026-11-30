package org.usvm.approximation

import java.io.IOException
import java.math.BigDecimal
import java.nio.file.Files
import java.util.concurrent.TimeUnit

enum class TrigSolver { CVC5, DREAL }

/**
 * Is there an argument in the closed domain whose ideal trigonometric value lies strictly
 * outside the proposed enclosure? Bounds are exact terminating decimal rationals of the input
 * doubles. For degrees, existentially relaxing pi to an enclosing pair of binary64 endpoints
 * preserves every genuine counterexample and can introduce spurious SAT results.
 */
fun TrigRangeQuery.toSmtLib(solver: TrigSolver): String {
    if (function == TrigonometricFunction.TAN) {
        // Division by zero is total but unspecified in SMT-LIB. Only export a tangent query
        // when the numeric backend can certify that the cosine is nonzero over the domain.
        if (unit == AngleUnit.DEGREES) argument.tanDegrees() else argument.tanRadians()
    }
    return buildString {
        appendLine(if (solver == TrigSolver.CVC5) "(set-logic ALL)" else "(set-logic QF_NRA)")
        appendLine("(declare-fun x () Real)")
        appendLine("(assert (and (<= ${realNumeral(argument.lower)} x) (<= x ${realNumeral(argument.upper)})))")
        val angle = if (unit == AngleUnit.DEGREES) {
            appendLine("(declare-fun pi_bound () Real)")
            // Exact binary64 endpoints also work with parsers that store numeric constants as doubles.
            appendLine("(assert (and (<= ${realNumeral(Math.nextDown(Math.PI))} pi_bound)")
            appendLine("             (<= pi_bound ${realNumeral(Math.nextUp(Math.PI))})))")
            "(/ (* x pi_bound) 180.0)"
        } else {
            "x"
        }
        val term = when (function) {
            TrigonometricFunction.SIN -> "(sin $angle)"
            TrigonometricFunction.COS -> "(cos $angle)"
            TrigonometricFunction.TAN -> "(/ (sin $angle) (cos $angle))"
        }
        appendLine("(assert (let ((y $term)) (or (< y ${realNumeral(enclosure.lower)}) (> y ${realNumeral(enclosure.upper)}))))")
        appendLine("(check-sat)")
        appendLine("(exit)")
    }
}

private fun realNumeral(value: Double): String {
    // BigDecimal.valueOf uses a shortest round-tripping spelling; BigDecimal(double)
    // converts the actual binary64 value exactly, including subnormal endpoints.
    val magnitude = BigDecimal(kotlin.math.abs(value)).toPlainString()
    return if (value < 0) "(- $magnitude)" else magnitude
}

/**
 * Run one query per process. Accept exactly one status on stdout and no diagnostic on stderr.
 * dReal also emits "delta-sat with delta = NUM". Tool errors and timeouts yield UNKNOWN.
 * [executable] is a path or an executable name on PATH, passed directly to ProcessBuilder.
 */
class SmtLibTrigOracle(
    val solver: TrigSolver,
    val executable: String,
    val timeoutMillis: Long,
) : TrigRangeOracle {
    init {
        require(executable.isNotBlank()) { "Solver executable must not be blank" }
        require(timeoutMillis > 0) { "Solver timeout must be positive" }
    }

    override fun check(query: TrigRangeQuery): TheoryAnswer {
        return try {
            val script = query.toSmtLib(solver)
            val directory = Files.createTempDirectory("usvm-trig-smt-").toFile()
            try {
                val input = directory.resolve("query.smt2").apply { writeText(script) }
                val output = directory.resolve("stdout")
                val errors = directory.resolve("stderr")
                val command = when (solver) {
                    TrigSolver.CVC5 -> listOf(executable, "--lang", "smt2", input.absolutePath)
                    TrigSolver.DREAL -> listOf(executable, input.absolutePath)
                }
                val process = ProcessBuilder(command).redirectOutput(output).redirectError(errors).start()
                try {
                    process.outputStream.close()
                    if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS) || process.exitValue() != 0 ||
                        errors.length() != 0L || output.length() !in 1L..4096L
                    ) {
                        TheoryAnswer.UNKNOWN
                    } else {
                        parseStatus(output.readText().trim())
                    }
                } finally {
                    if (process.isAlive) {
                        process.descendants().use { handles -> handles.forEach { it.destroyForcibly() } }
                        process.destroyForcibly()
                    }
                }
            } finally {
                directory.deleteRecursively()
            }
        } catch (_: ArithmeticException) {
            TheoryAnswer.UNKNOWN
        } catch (_: IOException) {
            TheoryAnswer.UNKNOWN
        } catch (_: SecurityException) {
            TheoryAnswer.UNKNOWN
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            TheoryAnswer.UNKNOWN
        }
    }

    private fun parseStatus(output: String): TheoryAnswer = when (output) {
        "sat" -> TheoryAnswer.SAT
        "unsat" -> TheoryAnswer.UNSAT
        "unknown" -> TheoryAnswer.UNKNOWN
        "delta-sat" -> if (solver == TrigSolver.DREAL) TheoryAnswer.DELTA_SAT else TheoryAnswer.UNKNOWN
        else -> {
            val delta = if (solver == TrigSolver.DREAL) DELTA_STATUS.matchEntire(output)?.groupValues?.get(1)?.toDoubleOrNull() else null
            if (delta != null && delta.isFinite() && delta > 0.0) TheoryAnswer.DELTA_SAT else TheoryAnswer.UNKNOWN
        }
    }

    private companion object {
        val DELTA_STATUS = Regex("""delta-sat with delta = ([0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)""")
    }
}
