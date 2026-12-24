package io.ksmt.solver.mathsat

import io.ksmt.solver.KSolverStatus
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

internal data class MathSatAnswer(val status: KSolverStatus, val reason: String? = null)

internal fun unknown(reason: String) = MathSatAnswer(KSolverStatus.UNKNOWN, reason)

// MathSAT can print (error ...) followed by sat and exit successfully.
// Only a single status token is a result for the entire query.
internal fun parseMathSatAnswer(output: String): MathSatAnswer = when (output.trim(' ', '\t', '\r', '\n')) {
    "sat" -> MathSatAnswer(KSolverStatus.SAT)
    "unsat" -> MathSatAnswer(KSolverStatus.UNSAT)
    "unknown" -> unknown("MathSAT returned unknown")
    else -> unknown("Unexpected MathSAT response")
}

internal class MathSatProcess(private val executable: String, private val cancelled: () -> Boolean) {
    private var active: Process? = null

    init {
        require(executable.isNotBlank() && '\u0000' !in executable) { "Expected a MathSAT executable" }
    }

    @Synchronized
    fun interrupt() {
        active?.destroyForcibly()
    }

    fun solve(query: String, remaining: () -> Duration): MathSatAnswer = try {
        if (remaining() <= Duration.ZERO) unknown("MathSAT timeout") else runProcess(query, remaining)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        unknown("MathSAT interrupted")
    } catch (_: IOException) {
        unknown("Cannot start MathSAT or exchange files")
    } catch (_: SecurityException) {
        unknown("Cannot access MathSAT")
    }

    private fun runProcess(query: String, remaining: () -> Duration): MathSatAnswer {
        val directory = Files.createTempDirectory("ksmt-mathsat-").toFile()
        try {
            // Redirect stdin from a file so a process that never reads cannot block the caller.
            val input = directory.resolve("query.smt2").apply { writeText(query) }
            val output = directory.resolve("stdout")
            val errors = directory.resolve("stderr")
            val command = ProcessBuilder(executable, "-input=smt2")
                .redirectInput(input).redirectOutput(output).redirectError(errors)
            command.environment()["LC_ALL"] = "C"
            val process = synchronized(this) {
                check(active == null) { "Concurrent MathSAT checks are not supported" }
                if (cancelled()) return unknown("MathSAT interrupted")
                if (remaining() <= Duration.ZERO) return unknown("MathSAT timeout")
                command.start().also { active = it }
            }
            try {
                val budget = remaining()
                if (budget <= Duration.ZERO || !process.waitFor(budget.inWholeNanoseconds, TimeUnit.NANOSECONDS)) {
                    return unknown("MathSAT timeout")
                }
                if (process.exitValue() != 0 || errors.length() != 0L || output.length() !in 1L..1024L) {
                    return unknown("MathSAT failed or produced unexpected output")
                }
                return parseMathSatAnswer(output.readText())
            } finally {
                synchronized(this) {
                    if (process.isAlive) process.destroyForcibly()
                    active = null
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
