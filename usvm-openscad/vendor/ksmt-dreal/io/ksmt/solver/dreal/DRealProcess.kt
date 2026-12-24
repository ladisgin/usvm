package io.ksmt.solver.dreal

import io.ksmt.decl.KDecl
import io.ksmt.solver.dreal.KDRealResult.DeltaSat
import io.ksmt.solver.dreal.KDRealResult.Unknown
import io.ksmt.solver.dreal.KDRealResult.UnverifiedUnsat
import io.ksmt.sort.KRealSort
import java.io.IOException
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

private const val MAX_RESPONSE_BYTES = 1L shl 20
private const val MAX_ENDPOINT_LENGTH = 64
private const val PRINTED_PRECISION_DIGITS = 6
private const val NUMBER = """[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?"""
private val status = Regex("""delta-sat with delta = ($NUMBER)""")
private val interval = Regex("""(v[0-9]+)\s*:\s*\[\s*($NUMBER)\s*,\s*($NUMBER)\s*]""")

private fun endpoint(value: String): Double? {
    if (value.length > MAX_ENDPOINT_LENGTH) return null
    val parsed = value.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
    if (parsed == 0.0 && value.toBigDecimalOrNull()?.signum() != 0) return null
    return parsed
}

/** dReal 4 --model prints the status, then one line per declared real. */
internal fun readDRealResult(query: DRealQuery, precision: Double, output: String): KDRealResult {
    val lines = output.trim().lineSequence().iterator()
    val first = lines.next()
    if (first == "unsat" && !lines.hasNext()) return UnverifiedUnsat
    if (first == "unknown" && !lines.hasNext()) return Unknown("dReal returned unknown")
    val delta = status.matchEntire(first)?.groupValues?.get(1)?.let(::endpoint)
        ?: return Unknown("Invalid dReal status")
    // The status uses the six significant digits of C++ defaultfloat.
    val printed = BigDecimal(precision).round(MathContext(PRINTED_PRECISION_DIGITS, RoundingMode.HALF_EVEN)).toDouble()
    if (delta != precision && delta != printed) return Unknown("Unexpected dReal precision")
    return readBox(query, precision, lines)
}

private fun readBox(query: DRealQuery, precision: Double, lines: Iterator<String>): KDRealResult {
    val box = linkedMapOf<KDecl<KRealSort>, KDRealInterval>()
    for (line in lines) {
        val match = interval.matchEntire(line) ?: return Unknown("Invalid dReal interval")
        val (id, low, high) = match.destructured
        val decl = query.variables[id] ?: return Unknown("Undeclared dReal variable")
        val lower = endpoint(low) ?: return Unknown("Invalid lower endpoint")
        val upper = endpoint(high) ?: return Unknown("Invalid upper endpoint")
        val exactLow = low.toBigDecimalOrNull() ?: return Unknown("Invalid lower endpoint")
        val exactHigh = high.toBigDecimalOrNull() ?: return Unknown("Invalid upper endpoint")
        if (exactLow > exactHigh || box.containsKey(decl)) return Unknown("Reversed or duplicate dReal interval")
        box[decl] = KDRealInterval(lower, upper)
    }
    if (box.size != query.variables.size) return Unknown("Incomplete dReal model")
    return DeltaSat(precision, box)
}

internal class DRealProcess(private val executable: String, private val cancelled: () -> Boolean) {
    private var active: Process? = null

    init {
        require(executable.isNotBlank() && '\u0000' !in executable) { "Expected a dReal executable" }
    }

    @Synchronized
    fun interrupt() {
        active?.destroyForcibly()
    }

    fun solve(query: DRealQuery, precision: Double, remaining: () -> Duration): KDRealResult {
        if (remaining() <= Duration.ZERO) return Unknown("dReal timeout")
        return try {
            invoke(query, precision, remaining)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            Unknown("dReal interrupted")
        } catch (_: IOException) {
            Unknown("Cannot start dReal or exchange files")
        } catch (_: SecurityException) {
            Unknown("Cannot access dReal")
        }
    }

    private fun invoke(query: DRealQuery, precision: Double, remaining: () -> Duration): KDRealResult {
        val directory = Files.createTempDirectory("ksmt-dreal-").toFile()
        try {
            val input = directory.resolve("query.smt2").apply { writeText(query.smt) }
            val output = directory.resolve("stdout")
            val errors = directory.resolve("stderr")
            val command = ProcessBuilder(executable, "--precision", precision.toString(), "--model", input.path)
                .redirectOutput(output).redirectError(errors)
            command.environment()["LC_ALL"] = "C"
            val process = synchronized(this) {
                check(active == null) { "Concurrent dReal checks are not supported" }
                if (cancelled()) return Unknown("dReal interrupted")
                if (remaining() <= Duration.ZERO) return Unknown("dReal timeout")
                command.start().also { active = it }
            }
            try {
                process.outputStream.close()
                if (!process.waitFor(remaining().inWholeNanoseconds, TimeUnit.NANOSECONDS)) {
                    return Unknown("dReal timeout")
                }
                if (process.exitValue() != 0 || errors.length() != 0L ||
                    output.length() !in 1L..MAX_RESPONSE_BYTES
                ) return Unknown("dReal failed or produced unexpected output")
                return readDRealResult(query, precision, output.readText())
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
