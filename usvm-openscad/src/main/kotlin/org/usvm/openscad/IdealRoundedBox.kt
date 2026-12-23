package org.usvm.openscad

import org.usvm.approximation.RealInterval

/** Only two nonempty, individually recognized summands can use the
 * coordinatewise projection. Retain the two moving faces of each axis
 * separately, since the outer envelope alone cannot certify inclusion. */
internal sealed interface RoundOperand {
    fun translate(map: VolumeMap): RoundOperand
    fun rotate(turns: QuarterTurns): RoundOperand

    fun transform(node: BoundsNode, map: VolumeMap): RoundOperand? = when (node.operator) {
        "translate" -> translate(map)
        "rotate" -> QuarterTurns.parse(node.labels, node.values)?.let(::rotate)
        else -> null
    }
}

internal class RoundStock(private val lo: VolumeAxes, private val hi: VolumeAxes) : RoundOperand {
    override fun translate(map: VolumeMap) = RoundStock(map.forward(lo), map.forward(hi))

    override fun rotate(turns: QuarterTurns): RoundStock {
        val faces = turns.apply(lo.zip(hi), inverse = false) { (a, b) -> -b to -a }
        return RoundStock(faces.map { it.first }, faces.map { it.second })
    }

    fun distances(p: VolumeAxes, centre: VolumeAxes): VolumeAxes = List(3) { i ->
        val coordinate = p[i] - centre[i]
        val a = lo[i] - coordinate
        val b = coordinate - hi[i]
        RealInterval(maxOf(0.0, a.lower, b.lower), maxOf(0.0, a.upper, b.upper))
    }
}

internal class RoundKernel(
    private val centre: VolumeAxes, private val radius: RealInterval, private val halfHeight: RealInterval?,
    private val section: Lazy<RegularSection>, private val axes: List<Int> = listOf(0, 1, 2),
) : RoundOperand {
    override fun translate(map: VolumeMap) = RoundKernel(map.forward(centre), radius, halfHeight, section, axes)

    override fun rotate(turns: QuarterTurns) = RoundKernel(
        turns.apply(centre, inverse = false) { -it }, radius, halfHeight, section,
        turns.apply(axes, inverse = false) { it },
    )

    // With even n both solids are convex and invariant under reflection
    // in each coordinate plane about their centre. Thus decreasing any
    // absolute coordinate preserves membership. The nearest point in the
    // stock minimizes all three absolute displacements simultaneously.
    fun classify(stock: RoundStock, p: VolumeAxes, charge: () -> Unit): BoxRelation {
        val distances = stock.distances(p, centre)
        val local = List(3) { distances[axes.indexOf(it)] }
        if (halfHeight == null) return section.value.sphere(local, radius, charge)
        if (local[2].lower > halfHeight.upper) return BoxRelation.OUTSIDE
        val xy = section.value.classify(local, radius, charge)
        if (xy == BoxRelation.INSIDE && local[2].upper >= halfHeight.lower) return BoxRelation.UNKNOWN
        return xy
    }
}

internal fun roundedBox(
    operands: List<RoundOperand?>, outer: VolumeAxes, charge: () -> Unit,
): VolumePrimitive? {
    if (operands.size != 2) return null
    val stock = operands.filterIsInstance<RoundStock>().singleOrNull() ?: return null
    val kernel = operands.filterIsInstance<RoundKernel>().singleOrNull() ?: return null
    return VolumePrimitive(outer) { kernel.classify(stock, it, charge) }
}
