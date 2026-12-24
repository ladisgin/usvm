package io.ksmt.solver.real

import io.ksmt.KContext
import io.ksmt.expr.KRealNumExpr
import java.io.IOException
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import kotlin.time.Duration

internal class RealProcess(executable: String, arguments: List<String>) {
    private val command = listOf(executable) + arguments
    private var active: Process? = null
    @Volatile private var cancelled = false

    init {
        require(executable.isNotBlank() && '\u0000' !in executable) { "Expected a solver executable" }
    }

    fun begin() {
        cancelled = false
    }

    @Synchronized
    fun interrupt() {
        cancelled = true
        active?.stopSolver()
    }

    // Launchers may wait for a separate solver process. Snapshot the descendants
    // before killing the launcher, using the Java 9 API only when available.
    private fun Process.stopSolver() {
        try {
            val descendants = Process::class.java.getMethod("descendants").invoke(this) as Stream<*>
            descendants.use { handles ->
                val destroy = Class.forName("java.lang.ProcessHandle").getMethod("destroyForcibly")
                handles.toArray().reversedArray().forEach { destroy.invoke(it) }
            }
        } catch (_: ReflectiveOperationException) {
            // Java 8 can terminate only the direct process.
        } catch (_: SecurityException) {
            // Process inspection may be forbidden even if we own the launcher.
        } finally {
            destroyForcibly()
        }
    }

    // File redirection also bounds the wait when the executable never consumes stdin.
    fun run(script: String, remaining: () -> Duration): String {
        validate(remaining())
        val dir = Files.createTempDirectory("ksmt-real-").toFile()
        try {
            val input = dir.resolve("query.smt2").apply { writeText(script) }
            val output = dir.resolve("stdout")
            val errors = dir.resolve("stderr")
            val builder = ProcessBuilder(command).redirectInput(input).redirectOutput(output).redirectError(errors)
            builder.environment()["LC_ALL"] = "C"
            val process = synchronized(this) {
                check(active == null) { "Concurrent solver calls are unsupported" }
                validate(remaining())
                builder.start().also { active = it }
            }
            try {
                val budget = remaining()
                if (budget <= Duration.ZERO || !process.waitFor(budget.inWholeNanoseconds, TimeUnit.NANOSECONDS)) {
                    throw IOException("Solver timeout")
                }
                validate(remaining())
                if (process.exitValue() != 0 || errors.length() != 0L || output.length() !in 1L..MAX_OUTPUT) {
                    throw IOException("Solver failed or produced invalid output")
                }
                return output.readText().trim(' ', '\t', '\r', '\n')
            } finally {
                synchronized(this) {
                    if (process.isAlive) process.stopSolver()
                    active = null
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    fun validate(remaining: Duration) {
        if (cancelled) throw IOException("Solver interrupted")
        if (remaining <= Duration.ZERO) throw IOException("Solver timeout")
    }

    private companion object {
        const val MAX_OUTPUT = 16_384L
    }
}

// Accept exactly one binding of the requested variable. In particular, never
// turn symbolic values, algebraic roots or decimal approximations into witnesses.
private val binding = Regex("""sat\s+\(\(\s*(v[0-9]+)\s+(.+?)\s*\)\)""", RegexOption.DOT_MATCHES_ALL)
private const val NUM = """[0-9]+(?:\.[0-9]+)?"""
private val rational = Regex("""\(/\s+(?:($NUM)|\(-\s+($NUM)\))\s+($NUM)\)""")
private val numeral = Regex(NUM)

internal fun parseRealValue(ctx: KContext, output: String, name: String): KRealNumExpr? {
    val (_, symbol, term) = binding.matchEntire(output)?.groupValues ?: return null
    if (symbol != name) return null
    val negative = term.startsWith("(- ") && term.endsWith(')')
    val value = if (negative) term.removeSurrounding("(- ", ")").trim() else term
    val fraction = rational.matchEntire(value)
    val (n, d) = when {
        numeral.matches(value) -> BigDecimal(value) to BigDecimal.ONE
        fraction != null -> {
            // cvc5 prints (/ (- 3) 5), Z3 usually wraps the quotient in unary minus.
            val (positive, negated, divisor) = fraction.destructured
            val dividend = if (positive.isEmpty()) -BigDecimal(negated) else BigDecimal(positive)
            dividend to BigDecimal(divisor)
        }
        else -> return null
    }
    if (d.signum() == 0) return null
    val numerator = n.unscaledValue() * BigInteger.TEN.pow(d.scale())
    val denominator = d.unscaledValue() * BigInteger.TEN.pow(n.scale())
    val gcd = numerator.gcd(denominator)
    val signed = if (negative) -numerator else numerator
    return ctx.mkRealNum(ctx.mkIntNum(signed / gcd), ctx.mkIntNum(denominator / gcd))
}
