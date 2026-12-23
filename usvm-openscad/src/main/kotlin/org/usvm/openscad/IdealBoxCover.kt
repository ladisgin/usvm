package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal

// Use the exact values of the binary64 inputs. Decimal round trips and
// rounded addition can both make distinct faces appear to coincide.
private val half = BigDecimal("0.5")
private data class BoxSpan(val lo: BigDecimal, val hi: BigDecimal) {
    fun clip(b: BoxSpan) = BoxSpan(maxOf(lo, b.lo), minOf(hi, b.hi))
    fun separated(b: BoxSpan) = hi < b.lo || lo > b.hi
}

private typealias Cell = List<BoxSpan>
private typealias Cells = List<Cell>

// Unions of regular closed boxes guaranteed to be present, and enclosing
// all possible material, respectively. An empty inner cover proves nothing.
private class BoxCover(val inner: Cells, val outer: Cells)

private fun Cell.solid() = all { it.lo < it.hi }
private fun Cell.clip(b: Cell) = zip(b, BoxSpan::clip)
private fun Cell.replacing(i: Int, span: BoxSpan) = toMutableList().also { it[i] = span }

// Peel off the two sides along each axis, shortening the remaining
// core before the next axis. Dropping a face alone is regularization.
private fun Cell.subtract(mask: Cell, result: MutableList<Cell>) {
    val overlap = clip(mask)
    if (!overlap.solid()) {
        result.add(this)
        return
    }
    var core = this
    for (i in indices) {
        val a = core[i]
        val b = overlap[i]
        if (a.lo < b.lo) result.add(core.replacing(i, BoxSpan(a.lo, b.lo)))
        if (a.hi > b.hi) result.add(core.replacing(i, BoxSpan(b.hi, a.hi)))
        core = core.replacing(i, b)
    }
}

private class NoBoxCover : RuntimeException(null, null, false, false)
private fun unavailable(): Nothing = throw NoBoxCover()

private class BoxProof(private val dim: Int, maxNodes: Int) {
    // An optional proof must not exhaust the budget of the general path.
    // Bound pairwise clipping and fragmentation as well as tree visits.
    private var remaining = minOf(maxNodes, 65536)
    private fun charge(cost: Int = 1) {
        if (cost > remaining) unavailable()
        remaining -= cost
    }

    private fun number(value: Any?): BoxSpan {
        val bounds = intervalBoundsOrNull(value) ?: (value as? Number)?.toDouble()?.takeIf { it.isFinite() }
            ?.let { RealInterval(it, it) } ?: unavailable()
        if (bounds.lower < -4096 || bounds.upper > 4096) unavailable()
        return BoxSpan(BigDecimal(bounds.lower), BigDecimal(bounds.upper))
    }

    private fun primitive(n: BoundsNode): BoxCover {
        if (n.children.isNotEmpty() || n.operator != (if (dim == 2) "square" else "cube")) unavailable()
        val args = geometryArguments(n.labels, n.values, listOf("size", "center"))
        val centered = args.getOrDefault("center", false) as? Boolean ?: unavailable()
        val raw = args.getOrDefault("size", 1)
        val sizes = if (raw is List<*>) raw else List(dim) { raw }
        if (sizes.size != dim) unavailable()
        charge(dim)
        val bounds = sizes.map { number(it) }
        if (bounds.any { it.lo.signum() <= 0 }) unavailable()
        fun extent(x: BigDecimal) = if (centered) BoxSpan(-x * half, x * half) else BoxSpan(BigDecimal.ZERO, x)
        return BoxCover(listOf(bounds.map { extent(it.lo) }), listOf(bounds.map { extent(it.hi) }))
    }

    private fun translate(n: BoundsNode, group: BoxCover): BoxCover {
        val raw = geometryArguments(n.labels, n.values, listOf("v"))["v"] as? List<*> ?: unavailable()
        if (raw.size !in 2..3) unavailable()
        val offset = raw.map(::number) + number(0)
        fun move(box: Cell, inward: Boolean): Cell {
            charge(dim)
            return box.mapIndexed { i, axis ->
                val v = offset[i]
                if (inward) BoxSpan(axis.lo + v.hi, axis.hi + v.lo) else BoxSpan(axis.lo + v.lo, axis.hi + v.hi)
            }
        }
        return BoxCover(group.inner.map { move(it, true) }.filter { it.solid() }, group.outer.map { move(it, false) })
    }

    private fun subtract(source: Cells, masks: Cells): Cells {
        var rest = source
        for (mask in masks) {
            if (rest.isEmpty()) break
            val next = mutableListOf<Cell>()
            for (box in rest) {
                charge(dim)
                box.subtract(mask, next)
                if (next.size > 1024) unavailable()
            }
            rest = next
        }
        return rest
    }

    private fun intersect(a: Cells, b: Cells): Cells {
        val result = mutableListOf<Cell>()
        for (box in a) for (other in b) {
            charge(dim)
            val overlap = box.clip(other)
            if (overlap.solid()) result.add(overlap)
            if (result.size > 1024) unavailable()
        }
        return result
    }

    private fun group(nodes: List<BoundsNode>, op: String = "union"): BoxCover {
        // An absent child can be skipped by OpenSCAD. Do not give it the
        // semantics of a typed empty operand of intersection or difference.
        if (nodes.isEmpty()) unavailable()
        val parts = nodes.map { compile(it).also { cover -> charge(cover.inner.size + cover.outer.size) } }
        if (op == "union") return BoxCover(parts.flatMap { it.inner }, parts.flatMap { it.outer })
        return parts.reduce { a, b ->
            if (op == "intersection") BoxCover(intersect(a.inner, b.inner), intersect(a.outer, b.outer))
            else BoxCover(subtract(a.inner, b.outer), subtract(a.outer, b.inner))
        }
    }

    private fun compile(n: BoundsNode): BoxCover {
        charge()
        return when (n.operator) {
            "cube", "square" -> primitive(n)
            "union", "difference", "intersection" -> {
                if (n.labels.isNotEmpty()) unavailable()
                group(n.children, n.operator)
            }
            "translate" -> translate(n, group(n.children))
            else -> unavailable()
        }
    }

    // Demand an open neighbourhood of the entire closed probe, including
    // edges and corners. The closest strictly extending faces suffice for
    // a finite union. No numerical tolerance is introduced at a seam.
    private fun coversInterior(box: Cell, inner: Cells): Boolean {
        val expanded = box.mapIndexed { i, axis ->
            charge(inner.size)
            val lo = inner.map { it[i].lo }.filter { it < axis.lo }.maxOrNull() ?: return false
            val hi = inner.map { it[i].hi }.filter { it > axis.hi }.minOrNull() ?: return false
            BoxSpan(lo, hi)
        }
        return subtract(listOf(expanded), inner).isEmpty()
    }

    fun check(roots: List<BoundsNode>, query: IntervalGeometryCheck.Probe): Boolean? {
        val cover = group(roots)
        charge(dim)
        val box = query.box.axes.map { BoxSpan(BigDecimal(it.lower), BigDecimal(it.upper)) }
        if (!query.partialOverlap && query.required == BoxRelation.INSIDE) {
            if (coversInterior(box, cover.inner)) return true
            // Only a positive-size remainder outside even the outer union
            // refutes containment. Failure of the inner proof is insufficient.
            return if (subtract(listOf(box), cover.outer).isNotEmpty()) false else null
        }
        for (part in cover.inner) {
            charge(dim)
            if (box.clip(part).solid()) return query.partialOverlap
        }
        for (part in cover.outer) {
            charge(dim)
            if (box.indices.none { box[it].separated(part[it]) }) return null
        }
        return !query.partialOverlap
    }
}

/** Optional exact face arithmetic for orthogonal ideal CSG. Unsupported
 * trees and inconclusive covers still get the usual spatial analysis. */
internal fun idealBoxCoverProbe(
    roots: List<BoundsNode>, query: IntervalGeometryCheck.Probe, maxNodes: Int,
): Boolean? = try {
    BoxProof(query.box.axes.size, maxNodes).check(roots, query)
} catch (_: NoBoxCover) {
    null
} catch (_: UnsupportedOperationException) {
    null
}
