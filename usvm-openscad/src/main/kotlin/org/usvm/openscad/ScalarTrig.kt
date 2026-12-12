package org.usvm.openscad

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import kotlin.math.cos
import kotlin.math.sin

/** An analysis launched by the source frontend has a Python interpreter and
 * an outer process-group deadline. Standalone JVM analyses use JVM math. */
internal object ScalarTrig {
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
        val pair = libm.values(radians)
        return if (sine) pair.first else pair.second
    }

    // The platform libm and JVM intrinsics can round a result one ulp apart.
    // Exchange only reduced binary64 arguments, never source or expressions.
    private val worker = """
        import math, struct, sys
        while data := sys.stdin.buffer.read(8):
            x, = struct.unpack('>d', data)
            sys.stdout.buffer.write(struct.pack('>dd', math.sin(x), math.cos(x)))
            sys.stdout.buffer.flush()
    """.trimIndent()

    private class Libm(private val python: String) : Closeable {
        private val cache = object : LinkedHashMap<Long, Pair<Double, Double>>(128, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Pair<Double, Double>>) = size > 4096
        }
        private var process: Process? = null
        private lateinit var input: DataInputStream
        private lateinit var output: DataOutputStream
        private var failed = false

        fun values(x: Double): Pair<Double, Double> {
            if (failed) throw UnsupportedOperationException("Platform trigonometry unavailable")
            return cache.getOrPut(x.toRawBits()) {
                try {
                    if (process == null) {
                        val child = ProcessBuilder(python, "-I", "-S", "-c", worker)
                            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
                        process = child
                        input = DataInputStream(child.inputStream)
                        output = DataOutputStream(child.outputStream)
                    }
                    output.writeDouble(x)
                    output.flush()
                    val s = input.readDouble()
                    val c = input.readDouble()
                    if (s !in -1.0..1.0 || c !in -1.0..1.0) throw IOException("Invalid libm result")
                    s to c
                } catch (e: IOException) {
                    failed = true
                    throw UnsupportedOperationException("Cannot evaluate platform trigonometry", e)
                }
            }
        }

        override fun close() {
            process?.destroyForcibly()
        }
    }
}
