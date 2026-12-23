package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal

private val unitRadius = RealInterval(1.0, 1.0)

/** Only two nonempty, individually recognized summands can use the
 * coordinatewise projection. Retain the two moving faces of each axis
 * separately, since the outer envelope alone cannot certify inclusion. */
internal sealed interface RoundOperand {
    fun translate(map: VolumeMap, vector: List<*>): RoundOperand
    fun rotate(turns: QuarterTurns): RoundOperand

    fun transform(node: BoundsNode, map: VolumeMap): RoundOperand? = when (node.operator) {
        "translate" -> (node.values.singleOrNull() as? List<*>)?.let { translate(map, it) }
        "rotate" -> QuarterTurns.parse(node.labels, node.values)?.let(::rotate)
        else -> null
    }
}

internal class RoundStock private constructor(
    private val lo: VolumeAxes, private val hi: VolumeAxes, private val shifts: List<Shift?>,
) : RoundOperand {
    constructor(lo: VolumeAxes, hi: VolumeAxes) : this(lo, hi, emptyList())

    // Remember only the last translation, with both faces *before* it.
    // A further translation replaces this information and a rotation clears it.
    private class Shift(val input: RealInput, val bounds: RealInterval, val low: RealInterval, val high: RealInterval)

    override fun translate(map: VolumeMap, vector: List<*>) =
        RoundStock(map.forward(lo), map.forward(hi), vector.mapIndexed { i, value ->
            (value as? AffineValue)?.input?.let { Shift(it, value.bounds, lo[i], hi[i]) }
        })

    override fun rotate(turns: QuarterTurns): RoundStock {
        val faces = turns.apply(lo.zip(hi), inverse = false) { (a, b) -> -b to -a }
        return RoundStock(faces.map { it.first }, faces.map { it.second })
    }

    private fun distance(a: RealInterval, b: RealInterval) =
        RealInterval(maxOf(0.0, a.lower, b.lower), maxOf(0.0, a.upper, b.upper))

    fun distances(q: VolumeAxes): VolumeAxes = List(3) { i -> distance(lo[i] - q[i], q[i] - hi[i]) }

    // Two lower faces must advance with the radius itself. On the third
    // axis the probe minus the kernel centre must be strictly in the stock.
    // Test the whole probe before selecting its nearest or farthest corner.
    fun diagonal(
        p: VolumeAxes, centre: VolumeAxes, input: RealInput, radius: RealInterval, cylinderAxis: Int?, nearest: Boolean,
    ): Pair<BigDecimal, RealInterval>? {
        var offset: BigDecimal? = null
        var active = 0
        var lower = maxOf(input.domain.lower, radius.lower)
        var upper = minOf(input.domain.upper, radius.upper)
        for (i in p.indices) {
            val q = p[i] - centre[i]
            if (q.lower > lo[i].upper && q.upper < hi[i].lower) continue
            if (i == cylinderAxis || q.upper >= lo[i].lower) return null
            val shift = shifts.getOrNull(i) ?: return null
            if (shift.input != input || shift.low.lower != shift.low.upper || centre[i].lower != centre[i].upper ||
                q.lower <= shift.low.upper) return null
            val edge = if (nearest) p[i].upper else p[i].lower
            val t = BigDecimal(edge) - BigDecimal(centre[i].lower) - BigDecimal(shift.low.lower)
            if (offset != null && t.compareTo(offset) != 0) return null
            offset = t
            // Earlier uses of the same input may predate path narrowing.
            // Every valuation of this tree must satisfy all three bounds.
            lower = maxOf(lower, shift.bounds.lower)
            upper = minOf(upper, shift.bounds.upper)
            active++
        }
        if (active != 2 || offset == null || lower > upper) return null
        return offset to RealInterval(lower, upper)
    }

    // R is strictly positive. For a direct shift by the very same input,
    // (L + R - q)/R = 1 + (L - q)/R, even when L is itself uncertain.
    // Matching ranges or equal linear coefficients do not establish this identity.
    fun normalized(q: VolumeAxes, distances: VolumeAxes, radius: RealInterval, input: RealInput?): VolumeAxes? {
        if (input == null || shifts.none { it?.input == input }) return null
        return try {
            List(3) { i ->
                val shift = shifts.getOrNull(i)
                if (shift == null || shift.input != input) distances[i] / radius
                else distance(unitRadius + (shift.low - q[i]) / radius, (q[i] - shift.high) / radius - unitRadius)
            }
        } catch (_: ArithmeticException) {
            // An extreme preimage may be representable only at the original scale.
            null
        }
    }
}

internal class RoundKernel(
    private val centre: VolumeAxes, private val radius: RealInterval, private val halfHeight: RealInterval?,
    private val section: Lazy<RegularSection>, private val input: RealInput?, private val axes: List<Int> = listOf(0, 1, 2),
) : RoundOperand {
    override fun translate(map: VolumeMap, vector: List<*>) =
        RoundKernel(map.forward(centre), radius, halfHeight, section, input, axes)

    override fun rotate(turns: QuarterTurns) = RoundKernel(
        turns.apply(centre, inverse = false) { -it }, radius, halfHeight, section, input,
        turns.apply(axes, inverse = false) { it },
    )

    fun contact(stock: RoundStock, charge: () -> Unit): IdealProbeContact? {
        val direct = input ?: return null
        val cylinderAxis = if (halfHeight == null) null else axes.indexOf(2)
        return IdealProbeContact { query, hints ->
            val n = section.value.n
            if (n % 8 != 0) return@IdealProbeContact null
            val nearest = query.partialOverlap || query.required == BoxRelation.OUTSIDE
            val (t, common) = stock.diagonal(query.box.axes, centre, direct, radius, cylinderAxis, nearest)
                ?: return@IdealProbeContact null
            diagonalContact(t, common, direct, n, halfHeight == null, query.required, hints, charge)
        }
    }

    // With even n both solids are convex and invariant under reflection
    // in each coordinate plane about their centre. Thus decreasing any
    // absolute coordinate preserves membership. The nearest point in the
    // stock minimizes all three absolute displacements simultaneously.
    fun classify(stock: RoundStock, p: VolumeAxes, charge: () -> Unit): BoxRelation {
        val q = List(3) { p[it] - centre[it] }
        val distances = stock.distances(q)
        val normalized = stock.normalized(q, distances, radius, input)
        val local = List(3) { (normalized ?: distances)[axes.indexOf(it)] }
        val r = if (normalized == null) radius else unitRadius
        if (halfHeight == null) return section.value.sphere(local, r, charge)
        // Cylinder height is independent of the radial normalization.
        val axial = distances[axes.indexOf(2)]
        if (axial.lower > halfHeight.upper) return BoxRelation.OUTSIDE
        val xy = section.value.classify(local, r, charge)
        if (xy == BoxRelation.INSIDE && axial.upper >= halfHeight.lower) return BoxRelation.UNKNOWN
        return xy
    }
}

internal fun roundedBox(
    operands: List<RoundOperand?>, outer: VolumeAxes, charge: () -> Unit,
): VolumePrimitive? {
    if (operands.size != 2) return null
    val stock = operands.filterIsInstance<RoundStock>().singleOrNull() ?: return null
    val kernel = operands.filterIsInstance<RoundKernel>().singleOrNull() ?: return null
    return VolumePrimitive(outer, contact = kernel.contact(stock, charge)) { kernel.classify(stock, it, charge) }
}
