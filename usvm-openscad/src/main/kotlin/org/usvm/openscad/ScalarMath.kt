package org.usvm.openscad

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/** An analysis launched by the source frontend has a Python interpreter and
 * an outer process-group deadline. Standalone JVM analyses use JVM math. */
internal object ScalarMath {
    private val current = ThreadLocal<Libm>()

    fun <T> withSourceMath(block: () -> T): T {
        val python = System.getenv("USVM_OPENSCAD_MATH_PYTHON") ?: return block()
        return Libm(python).use { libm ->
            current.set(libm)
            try {
                block()
            } finally {
                current.remove()
            }
        }
    }

    fun reduced(sine: Boolean, radians: Double): Double {
        if (radians == 0.0) return if (sine) radians else 1.0
        val libm = current.get() ?: return if (sine) sin(radians) else cos(radians)
        return libm.value(if (sine) 's' else 'c', radians)
    }

    fun logarithm(x: Double) = current.get()?.checked('l', x) ?: ln(x)
    fun exponential(x: Double) = current.get()?.checked('e', x) ?: exp(x)
    fun power(x: Double, y: Double) = current.get()?.checked('p', x, y) ?: x.pow(y)
    fun tangent(x: Double) = current.get()?.checked('t', x) ?: tan(x)
    fun arcSine(x: Double) = current.get()?.checked('S', x) ?: asin(x)
    fun arcCosine(x: Double) = current.get()?.checked('C', x) ?: acos(x)
    fun arcTangent(x: Double) = current.get()?.checked('T', x) ?: atan(x)
    fun arcTangent2(y: Double, x: Double) = current.get()?.checked('A', y, x) ?: atan2(y, x)

    // The platform libm and JVM intrinsics can round a result one ulp apart.
    // Exchange only an operation code and binary64 arguments. For domain
    // errors and overflow, Python raises where the JVM supplies NaN or +/-inf.
    private val worker = """
        import math, struct, sys
        unary = {b's':math.sin, b'c':math.cos, b't':math.tan, b'l':math.log, b'e':math.exp,
                 b'S':math.asin, b'C':math.acos, b'T':math.atan}
        binary = {b'p':math.pow, b'A':math.atan2}
        while data := sys.stdin.buffer.read(17):
            op, x, y = struct.unpack('>cdd', data)
            try:
                result = binary[op](x, y) if op in binary else unary[op](x)
            except (ValueError, OverflowError):
                result = math.nan
            sys.stdout.buffer.write(struct.pack('>d', result))
            sys.stdout.buffer.flush()
    """.trimIndent()

    private data class Key(val op: Char, val x: Long, val y: Long)

    private class Libm(private val python: String) : Closeable {
        private val cache = object : LinkedHashMap<Key, Double>(128, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Double>) = size > 4096
        }
        private var process: Process? = null
        private lateinit var input: DataInputStream
        private lateinit var output: DataOutputStream
        private var failed = false

        // Check sensitive results inside the selected interpreter, before
        // OpenSCAD rounds them for echo. No user data enters the probe.
        private val compatible by lazy {
            val log = value('l', 3.0)
            val probe = """
                ok = ln(3)==$log && exp($log)==${value('e', log)} &&
                     pow(5,1/3)==${value('p', 5.0, 1.0/3)} &&
                     3^34==${value('p', 3.0, 34.0)} && tan(33)==${value('t', Math.toRadians(33.0))};
                echo(!ok,ok);
            """.trimIndent()
            probeNativeChoice(probe) == true
        }

        fun checked(op: Char, x: Double, y: Double = 0.0): Double? {
            if (!compatible) throw UnsupportedOperationException("OpenSCAD and platform math disagree")
            return value(op, x, y).takeUnless { it.isNaN() }
        }

        fun value(op: Char, x: Double, y: Double = 0.0): Double {
            if (failed) throw UnsupportedOperationException("Platform math unavailable")
            return cache.getOrPut(Key(op, x.toRawBits(), y.toRawBits())) {
                try {
                    if (process == null) {
                        val child = ProcessBuilder(python, "-I", "-S", "-c", worker)
                            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
                        process = child
                        input = DataInputStream(child.inputStream)
                        output = DataOutputStream(child.outputStream)
                    }
                    output.writeByte(op.code)
                    output.writeDouble(x)
                    output.writeDouble(y)
                    output.flush()
                    val result = input.readDouble()
                    if ((op == 's' || op == 'c') && result !in -1.0..1.0) throw IOException("Invalid libm result")
                    result
                } catch (e: IOException) {
                    failed = true
                    throw UnsupportedOperationException("Cannot evaluate platform math", e)
                }
            }
        }

        override fun close() {
            process?.destroyForcibly()
        }
    }
}
