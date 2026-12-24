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

    // Use the common radial gap only to propose boxes. Each box still
    // requires strict membership in the entire CSG.
    fun candidates(hole: RegularColumn): Sequence<VolumeAxes> = sequence {
        val left = angle.lower
        val right = 360.0 / n - angle.upper
        if (left < 0 || right < 0) return@sequence
        val half = Math.PI / n
        val holeApothem = hole.radius.upper * cos(half)
        val pinApothem = radius.lower * cos(half)
        // Try the hole normal first. The closest pin normal stays at
        // least min(left, right) degrees away throughout the arc.
        val d = Math.toRadians(minOf(left, right))
        yieldAll(radialBoxes(half, 0.0, holeApothem, pinApothem / cos(d)))

        // The two adjacent pin normals at the limiting rotations are
        // -right and +left degrees from the hole normal. Their bisector
        // points to the rotating vertex at mid-arc. Along this ray both
        // limiting facets give the same radius, even for a skewed arc.
        if (left == right) return@sequence
        val offset = Math.toRadians((left - right) / 2)
        val distance = Math.toRadians((left + right) / 2)
        yieldAll(radialBoxes(half, offset, holeApothem / cos(offset), pinApothem / cos(distance)))
    }

    private fun radialBoxes(half: Double, offset: Double, lo: Double, hi: Double): Sequence<VolumeAxes> = sequence {
        if (hi <= lo) return@sequence
        val mid = (hi + lo) / 2
        val zMid = (bottom + top).divide(two).toDouble()
        val width = minOf((hi - lo) / 8, height / 8)
        for (i in 0 until minOf(n, 8)) {
            val ray = (2 * i + 1) * half + offset
            val centre = listOf(x.toDouble() + sx * mid * cos(ray), y.toDouble() + sy * mid * sin(ray), zMid)
            if (centre.all { it.isFinite() && it - width < it + width })
                yield(centre.map { RealInterval(it - width, it + width) })
        }
    }
}
