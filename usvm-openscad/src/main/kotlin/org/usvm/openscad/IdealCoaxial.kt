package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import kotlin.math.cos
import kotlin.math.sin

private val two = BigDecimal(2)
private val fullTurn = BigDecimal(360)
private fun fixed(x: Double) = RealInterval(x, x)

internal class RotatedProbe(val box: VolumeAxes, val degrees: RealInterval)

// Exact sums of binary64 translations distinguish shared axes from merely
// overlapping interval enclosures. Keep the diameter before outward rounding.
internal data class RegularColumn(
    val n: Int, val radius: RealInterval, private val size: RealInterval, private val diameter: Boolean,
    private val height: Double, private val centered: Boolean,
    private val x: BigDecimal = BigDecimal.ZERO, private val y: BigDecimal = BigDecimal.ZERO,
    private val z: BigDecimal = BigDecimal.ZERO, private val sx: Int = 1, private val sy: Int = 1,
    private val rotation: RealInterval? = null,
) {
    private val bottom get() = if (centered) z - BigDecimal(height).divide(two) else z
    private val top get() = bottom + BigDecimal(height)
    private val angle get() = rotation ?: fixed(0.0)

    fun translate(v: VolumeAxes): RegularColumn? {
        if (v.any { it.lower != it.upper }) return null
        return copy(x = x + BigDecimal(v[0].lower), y = y + BigDecimal(v[1].lower), z = z + BigDecimal(v[2].lower))
    }

    fun reflect(axis: Int) = if (axis == 0) copy(x = -x, sx = -sx) else copy(y = -y, sy = -sy)

    fun rotate(degrees: RealInterval): RegularColumn? {
        // A rotation before reflection has a different handedness. Accept
        // only a single rotation at the origin, then mirrors and shifts.
        if (rotation != null || sx != 1 || sy != 1 || x.signum() != 0 || y.signum() != 0) return null
        return copy(rotation = degrees)
    }

    fun matches(hole: RegularColumn) = n == hole.n && sx == hole.sx && sy == hole.sy &&
        x.compareTo(hole.x) == 0 && y.compareTo(hole.y) == 0 && hole.rotation == null

    private fun exactRadius(v: Double) = if (diameter) BigDecimal(v).divide(two) else BigDecimal(v)

    // A body bounded by this column contributes no volume to a stock
    // from which the entire other column was subtracted, even at contact.
    fun fits(hole: RegularColumn): Boolean {
        if (!matches(hole) || bottom < hole.bottom || top > hole.top) return false
        val a = angle
        if (a.lower == a.upper && (BigDecimal(a.lower) * BigDecimal(n) % fullTurn).signum() == 0 &&
            exactRadius(size.upper) <= hole.exactRadius(hole.size.lower)) return true
        val half = fixed(180.0) / fixed(n.toDouble())
        val clearance = hole.radius * half.cosDegrees()
        if (radius.upper <= clearance.lower) return true
        // In the first sector one vertex maximizes the projection on
        // each hole normal throughout the arc. Include the mid-arc maximum.
        return a.lower >= 0 && BigDecimal(a.upper) * BigDecimal(n) <= fullTurn &&
            (radius * (a - half).cosDegrees()).upper <= clearance.lower
    }

    // On a hole normal the nearest pin normal is at distance d or more
    // throughout this sector. Use the common radial gap only to propose
    // boxes. Each box still requires strict membership in the entire CSG.
    fun candidates(hole: RegularColumn): Sequence<VolumeAxes> = sequence {
        val d = minOf(angle.lower, 360.0 / n - angle.upper)
        if (d < 0) return@sequence
        val half = Math.PI / n
        val lo = hole.radius.upper * cos(half)
        val hi = radius.lower * cos(half) / cos(Math.toRadians(d))
        if (hi <= lo) return@sequence
        val mid = (hi + lo) / 2
        val zMid = (bottom + top).divide(two).toDouble()
        val width = minOf((hi - lo) / 8, height / 8)
        for (i in 0 until minOf(n, 8)) {
            val normal = (2 * i + 1) * half
            val centre = listOf(x.toDouble() + sx * mid * cos(normal), y.toDouble() + sy * mid * sin(normal), zMid)
            if (centre.all { it.isFinite() && it - width < it + width })
                yield(centre.map { RealInterval(it - width, it + width) })
        }
    }
}
