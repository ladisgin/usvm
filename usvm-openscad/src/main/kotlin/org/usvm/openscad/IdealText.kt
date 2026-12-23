package org.usvm.openscad

import com.google.gson.Gson
import org.usvm.approximation.RealInterval
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The matcher queries Fontconfig, never OpenSCAD. It receives no source
 * text or model paths. A missing or unrecognised profile leaves text opaque. */
internal fun matchIdealFont(): String? {
    val python = System.getenv("USVM_OPENSCAD_PYTHON") ?: return null
    val matcher = System.getenv("USVM_OPENSCAD_FONT_MATCHER") ?: return null
    return try {
        val process = ProcessBuilder(python, "-E", "-S", "-B", matcher)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0) return null
            val data = process.inputStream.use { it.readNBytes(66) }
            if (data.size != 65 || data.last() != 10.toByte()) return null
            String(data, 0, 64, Charsets.US_ASCII)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    } catch (_: IOException) {
        null
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    }
}

private data class Glyph(val advance: Int, val box: List<Int>, val rect: List<Int>?)
private data class Metrics(val fontSha256: String, val chars: Map<String, Glyph>, val kern: Map<String, Int>)

private val metrics by lazy {
    IdealText::class.java.getResourceAsStream("liberation-sans.json")?.bufferedReader()?.use {
        Gson().fromJson(it, Metrics::class.java)
    }
}

private fun fixed(value: Double) = RealInterval(value, value)
private val layoutUnits = fixed(102400.0)
private val outlineUnits = fixed(100000.0)

// The outline and the shaped positions have different units. Bound the
// possible rounding of a half-advance to an integer and the summation of
// up to 256 binary64 positions by one layout unit in each direction.
private fun coordinate(offset: Double, point: Int) =
    RealInterval(offset - 1.0, offset + 1.0) / layoutUnits + fixed(point.toDouble()) / outlineUnits

private class Placement(private val glyph: Glyph, private val x: Double, private val y: Double) {
    private fun point(axis: Int, value: Int) = coordinate(if (axis == 0) x else y, value)

    // The grid-fitted control box encloses the outline, including all
    // Bezier controls. Use it only to exclude overlap with another glyph.
    val bounds = List(2) { i ->
        RealInterval(point(i, glyph.box[i]).lower, point(i, glyph.box[i + 2]).upper)
    }

    fun separate(other: Placement) = bounds.indices.any { i ->
        val a = bounds[i]
        val b = other.bounds[i]
        a.upper < b.lower || b.upper < a.lower
    }

    fun inner(size: RealInterval): VolumeAxes? {
        val rect = glyph.rect ?: return null
        return List(2) { i ->
            val lo = (point(i, rect[i]) * size).upper
            val hi = (point(i, rect[i + 2]) * size).lower
            if (lo >= hi) return null
            RealInterval(lo, hi)
        }
    }
}

/** Common open rectangles for every size in the input interval. Other
 * glyphs can still contribute material anywhere outside these rectangles. */
internal class IdealText private constructor(val fontSha256: String, val boxes: List<VolumeAxes>) {
    fun contains(p: VolumeAxes, charge: () -> Unit) = boxes.any { box ->
        charge()
        p.size == box.size && p.indices.all { box[it].lower < p[it].lower && p[it].upper < box[it].upper }
    }

    fun extrude(node: BoundsNode): IdealText? {
        val sweep = unscaledSweep(node) ?: return null
        if (sweep.angle != 0.0 || sweep.low.upper >= sweep.high.lower) return null
        val z = RealInterval(sweep.low.upper, sweep.high.lower)
        return IdealText(fontSha256, boxes.map { it + z })
    }

    companion object {
        fun of(node: BoundsNode, approvedFont: () -> String?, charge: () -> Unit): IdealText? {
            if (node.children.isNotEmpty()) return null
            val args = try {
                geometryArguments(node.labels, node.values, listOf("text", "size"),
                    setOf("halign", "valign", "spacing", "direction", "language", "script", "\$fa", "\$fs", "\$fn"))
            } catch (_: UnsupportedOperationException) {
                return null
            }
            val text = args["text"] as? String ?: return null
            if (text.length !in 1..256 || text.none { it in 'a'..'z' || it in 'A'..'Z' }) return null
            if (args.getOrDefault("direction", "ltr") != "ltr" || args.getOrDefault("language", "en") != "en" ||
                args.getOrDefault("script", "Latn") != "Latn" ||
                (args.getOrDefault("spacing", 1) as? Number)?.toDouble() != 1.0) return null
            val raw = args.getOrDefault("size", 10)
            val size = intervalBoundsOrNull(raw) ?: (raw as? Number)?.toDouble()?.takeIf { it.isFinite() }
                ?.let(::fixed) ?: return null
            if (size.lower < 0.1 || size.upper > 256.0) return null
            val font = metrics ?: return null
            val glyphs = text.map {
                charge()
                font.chars[it.toString()] ?: return null
            }
            if (glyphs.none { it.rect != null } || approvedFont() != font.fontSha256) return null

            // Shaping in this pinned face preserves printable Latin ASCII
            // glyphs. PairPos adds a correction to the first advance only.
            val origins = IntArray(text.length)
            var advance = 0
            for ((i, glyph) in glyphs.withIndex()) {
                origins[i] = advance
                advance += glyph.advance
                if (i < text.lastIndex) advance += font.kern[text.substring(i, i + 2)] ?: 0
            }
            val dx = when (args.getOrDefault("halign", "left")) {
                "left" -> 0.0
                "center" -> -advance * .5
                "right" -> -advance.toDouble()
                else -> return null
            }
            val ascent = maxOf(0, glyphs.maxOf { it.box[3] })
            val descent = maxOf(0, -glyphs.minOf { it.box[1] })
            val dy = when (args.getOrDefault("valign", "baseline")) {
                "baseline" -> 0.0
                "center" -> (descent - ascent) * .5
                "top" -> -ascent.toDouble()
                "bottom" -> descent.toDouble()
                else -> return null
            }
            val placed = glyphs.mapIndexed { i, glyph -> Placement(glyph, dx + origins[i], dy) }
            val boxes = placed.mapNotNull { candidate ->
                val rect = candidate.inner(size) ?: return@mapNotNull null
                // Test separation before applying the common positive scale.
                for (other in placed) {
                    charge()
                    if (other !== candidate && !candidate.separate(other)) return@mapNotNull null
                }
                rect
            }
            return if (boxes.isEmpty()) null else IdealText(font.fontSha256, boxes)
        }
    }
}
