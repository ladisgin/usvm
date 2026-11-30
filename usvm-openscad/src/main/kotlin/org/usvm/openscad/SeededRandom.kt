package org.usvm.openscad

import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** The 2021.01 rands builtin reads argument values in call-site order, even when named. */
internal fun scadRandom(args: List<Any?>): List<Double>? {
    if (args.size !in 3..4 || args.any { it !is Number }) return null
    val values = args.map { (it as Number).toDouble() }
    if (values.any { !it.isFinite() }) throw UnsupportedOperationException("rands requires finite arguments")
    // Preserve the first endpoint's sign when +0 and -0 compare equal.
    val reversed = values[1] < values[0]
    val lower = if (reversed) values[1] else values[0]
    val upper = if (reversed) values[0] else values[1]
    val size = abs(values[2]).toLong()
    if (size > 100_000L) throw UnsupportedOperationException("rands exceeds 100000 elements")
    if (size == 0L || lower == upper) return List(size.toInt()) { lower }
    val seed = values.getOrNull(3) ?: throw UnsupportedOperationException("rands requires an explicit seed")
    val width = upper - lower
    if (!width.isFinite()) throw UnsupportedOperationException("rands range spans more than binary64 can represent")
    val generator = MersenneTwister(seedHash(seed))
    return List(size.toInt()) {
        // generate_canonical<double,53> consumes two 32-bit words, least significant first.
        val lowWord = generator.nextWord().toDouble()
        val highWord = generator.nextWord().toDouble()
        val unit = Math.scalb(Math.scalb(highWord, 32) + lowWord, -64)
        val result = lower + width * unit
        if (unit == 1.0) throw UnsupportedOperationException("rands draw rounded to the end of the unit interval")
        val fused = Math.fma(width, unit, lower)
        if (result.toRawBits() == fused.toRawBits()) result else when (nativeFusedScaling) {
            true -> fused
            false -> result
            null -> throw UnsupportedOperationException("Cannot determine native rands distribution rounding")
        }
    }
}

// C++ uniform_real_distribution can contract (max-min)*u+min. Determine the installed
// build's behaviour once if it affects a draw. Both literals round-trip exactly.
private val nativeFusedScaling: Boolean? by lazy {
    try {
        val dir = Files.createTempDirectory("usvm-rands-").toFile()
        try {
            val source = dir.resolve("check.scad")
            val output = dir.resolve("check.echo")
            source.writeText("v=rands(-1,4,1,17)[0]; echo(v==-0.09111114068112225,v==-0.09111114068112222);")
            val process = ProcessBuilder("openscad", "-o", output.path, source.path)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0 || output.length() !in 1..256L) null
                else when (output.readText().trim()) {
                    "ECHO: true, false" -> false
                    "ECHO: false, true" -> true
                    else -> null
                }
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } finally {
            dir.deleteRecursively()
        }
    } catch (_: IOException) {
        null
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    }
}

/** Hash the exact binary rational modulo 2^31-1, with the sign restored (OpenSCAD linalg.cc). */
private fun seedHash(seed: Double): Int {
    val mask = 0x7fffffffL
    val bits = abs(seed).toRawBits()
    val exponent = (bits ushr 52).toInt()
    val fraction = bits and ((1L shl 52) - 1)
    val significand = if (exponent == 0) fraction else fraction or (1L shl 52)
    val power = maxOf(1, exponent) - 1023 - 52
    val shift = Math.floorMod(power, 31)
    val residue = significand % mask
    val hash = (((residue shl shift) and mask) or (residue ushr (31 - shift))).toInt()
    return if (seed < 0.0) -hash else hash
}

/** MT19937 as specified for std::mt19937; Int operations wrap modulo 2^32. */
private class MersenneTwister(seed: Int) {
    private val words = IntArray(624)
    private var index = words.size

    init {
        words[0] = seed
        for (i in 1 until words.size) {
            val previous = words[i - 1]
            words[i] = 1812433253 * (previous xor (previous ushr 30)) + i
        }
    }

    fun nextWord(): Long {
        if (index == words.size) {
            for (i in words.indices) {
                val joined = (words[i] and Int.MIN_VALUE) or (words[(i + 1) % words.size] and Int.MAX_VALUE)
                val twist = if ((joined and 1) == 0) 0 else 0x9908b0df.toInt()
                words[i] = words[(i + 397) % words.size] xor (joined ushr 1) xor twist
            }
            index = 0
        }
        var word = words[index++]
        word = word xor (word ushr 11)
        word = word xor ((word shl 7) and 0x9d2c5680.toInt())
        word = word xor ((word shl 15) and 0xefc60000.toInt())
        return (word xor (word ushr 18)).toLong() and 0xffffffffL
    }
}
