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

    private fun offset(n: BoundsNode): Cell {
        val raw = geometryArguments(n.labels, n.values, listOf("v"))["v"] as? List<*> ?: unavailable()
        if (raw.size !in 2..3) unavailable()
        return raw.map(::number) + number(0)
    }

    private fun move(box: Cell, offset: Cell, inward: Boolean): Cell {
        charge(dim)
        return box.mapIndexed { i, axis ->
            val v = offset[i]
            if (inward) BoxSpan(axis.lo + v.hi, axis.hi + v.lo) else BoxSpan(axis.lo + v.lo, axis.hi + v.hi)
        }
    }

    private fun moveInner(cells: Cells, v: Cell) = cells.map { move(it, v, true) }.filter { it.solid() }

    private fun translate(n: BoundsNode, group: BoxCover): BoxCover {
        val v = offset(n)
        return BoxCover(moveInner(group.inner, v), group.outer.map { move(it, v, false) })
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

    // Only descend through additive groups in an already validated
    // section. In particular, skip a difference or intersection as a
    // whole. Its first operand alone need not contribute any material.
    private fun rectangles(nodes: List<BoundsNode>): Cells = nodes.flatMap { n ->
        charge()
        val cells = when (n.operator) {
            "square" -> primitive(n).inner
            "union" -> rectangles(n.children)
            "translate" -> moveInner(rectangles(n.children), offset(n))
            else -> emptyList()
        }
        charge(cells.size)
        cells
    }

    fun profile(nodes: List<BoundsNode>): (VolumeAxes) -> Boolean {
        val inner = rectangles(nodes)
        if (inner.size < 2) return { false }
        return { axes ->
            charge(dim)
            coversInterior(axes.map { BoxSpan(BigDecimal(it.lower), BigDecimal(it.upper)) }, inner)
        }
    }

    // The inner and outer covers forget which dimensions move. Recover
    // a candidate split only after an inconclusive, fully compiled tree.
    // A hint partitions inputs, it never proves that a face is exposed.
    fun split(roots: List<BoundsNode>, axes: VolumeAxes): IntervalSplitHint? {
        fun visit(n: BoundsNode, shift: Cell): IntervalSplitHint? {
            charge()
            val local = if (n.operator == "translate") move(shift, offset(n), false) else shift
            if (n.operator != "cube") return n.children.firstNotNullOfOrNull { visit(it, local) }
            val args = geometryArguments(n.labels, n.values, listOf("size", "center"))
            val raw = args.getOrDefault("size", 1)
            val sizes = if (raw is List<*>) raw else List(dim) { raw }
            for ((i, size) in sizes.withIndex()) {
                if (size !is AffineValue || local[i].lo.compareTo(local[i].hi) != 0) continue
                val extent = IdealCylinderHeight.of(size, args["center"] == true) ?: continue
                extent.hint(axes[i], local[i].lo)?.let { return it }
            }
            return null
        }
        val origin = List(dim) { number(0) }
        return roots.firstNotNullOfOrNull { visit(it, origin) }
    }

    fun check(roots: List<BoundsNode>, query: IntervalGeometryCheck.Probe): Boolean? {
        val cover = group(roots)
        charge(dim)
        val box = query.box.axes.map { BoxSpan(BigDecimal(it.lower), BigDecimal(it.upper)) }
        // Only the original positive-volume query ignores its boundary.
        // Profiles and neighbourhood tests still need a strict margin.
        val volume = dim == 3
        if (volume && !box.solid()) return null
        if (!query.partialOverlap && query.required == BoxRelation.INSIDE) {
            val covered = if (volume) subtract(listOf(box), cover.inner).isEmpty() else coversInterior(box, cover.inner)
            if (covered) return true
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
            val possible = if (volume) box.clip(part).solid() else box.indices.none { box[it].separated(part[it]) }
            if (possible) return null
        }
        return !query.partialOverlap
    }
}

/** Share a bounded optional proof across all sections of one volume
 * query. Only an interior predicate escapes, never an exterior estimate. */
internal class IdealProfileCovers(maxNodes: Int = 65536) {
    private val proof = BoxProof(2, maxNodes)

    fun union(nodes: List<BoundsNode>): (VolumeAxes) -> Boolean {
        val contains by lazy(LazyThreadSafetyMode.NONE) {
            try {
                proof.profile(nodes)
            } catch (_: NoBoxCover) {
                null
            }
        }
        return { axes ->
            try {
                contains?.invoke(axes) == true
            } catch (_: NoBoxCover) {
                false
            }
        }
    }
}

/** Optional exact face arithmetic for orthogonal ideal CSG. Unsupported
 * trees and inconclusive covers still get the usual spatial analysis. */
internal fun idealBoxCoverProbe(
    roots: List<BoundsNode>, query: IntervalGeometryCheck.Probe, maxNodes: Int,
    hints: IdealCapHints? = null,
): Boolean? = try {
    val axes = query.box.axes
    val proof = BoxProof(axes.size, maxNodes)
    proof.check(roots, query).also { result ->
        if (result == null && axes.size == 3 && axes.all { it.lower < it.upper })
            hints?.propose { proof.split(roots, axes) }
    }
} catch (_: NoBoxCover) {
    null
} catch (_: UnsupportedOperationException) {
    null
}
