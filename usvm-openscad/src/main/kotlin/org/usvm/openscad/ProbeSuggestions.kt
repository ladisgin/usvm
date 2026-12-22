package org.usvm.openscad

import com.google.gson.Gson
import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval

private const val maxPairs = 16
private typealias Position = List<Double>
private typealias Transform = (Position) -> Position
private val identity: Transform = { it }
private val origin = GeometryBox(List(3) { RealInterval(0.0, 0.0) })

private fun invalid(): Nothing = unsupportedGeometry("Cannot locate a probe in this subtree")
private fun number(value: Any?): Double = (value as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: invalid()

private fun vector(value: Any?, z: Double): Position {
    if (value !is List<*> || value.size !in 2..3) invalid()
    return if (value.size == 2) value.map(::number) + z else value.map(::number)
}

private fun axis(v: Position): Int {
    val i = v.indices.singleOrNull { v[it] != 0.0 } ?: invalid()
    val normSquared = v[i] * v[i]
    if (!normSquared.isFinite() || normSquared == 0.0) invalid()
    return i
}

private fun rotation(args: Map<String, Any?>): QuarterTurns {
    val a = args["a"]
    val angles = when {
        args["v"] != null -> {
            val v = vector(args["v"], 0.0)
            val i = axis(v)
            val angle = number(a) * (if (v[i] < 0) -1 else 1)
            List(3) { if (it == i) angle else 0.0 }
        }
        a is List<*> && a.size in 1..3 -> a.map(::number)
        else -> listOf(0.0, 0.0, number(a))
    }
    return QuarterTurns.parse(listOf("a"), listOf(angles.map { it % 360.0 })) ?: invalid()
}

private fun matrixTransform(value: Any?): Transform {
    // Each output axis must depend on exactly one distinct input axis.
    if (value !is List<*> || value.size !in 3..4) invalid()
    val rows = value.map { row ->
        if (row !is List<*> || row.size != 4) invalid()
        row.map(::number)
    }
    if (rows.size == 4 && (rows[3].take(3).any { it != 0.0 } || rows[3][3] != 1.0)) invalid()
    val columns = rows.take(3).map { row -> (0..2).singleOrNull { row[it] != 0.0 } ?: invalid() }
    if (columns.toSet().size != 3) invalid()
    return { p -> List(3) { i -> rows[i][columns[i]] * p[columns[i]] + rows[i][3] } }
}

// Only signed axis permutations with nonzero scale preserve a box under this mapping.
private fun BoundsNode.transform(): Transform {
    fun v() = geometryArguments(labels, values, listOf("v"))["v"]
    when (operator) {
        "translate" -> {
            val shift = vector(v(), 0.0)
            return { p -> List(3) { p[it] + shift[it] } }
        }
        "rotate" -> {
            val turns = rotation(geometryArguments(labels, values, listOf("a", "v")))
            return { p -> turns.apply(p, inverse = false) { -it } }
        }
        "multmatrix" -> return matrixTransform(geometryArguments(labels, values, listOf("m"))["m"])
        "mirror" -> {
            val i = axis(vector(v(), 0.0))
            return { p -> List(3) { if (it == i) -p[it] else p[it] } }
        }
        "scale" -> {
            val raw = v()
            val factors = if (raw is List<*>) vector(raw, 1.0) else List(3) { number(raw) }
            if (factors.any { it == 0.0 }) invalid()
            return { p -> List(3) { p[it] * factors[it] } }
        }
        "color" -> {
            // Use the same name and channel validation as spatial checks.
            inverseTransform(operator, labels, values, origin, 0.0, 0.0) {
                val channel = number(it)
                RealInterval(channel, channel)
            }
            return identity
        }
        "render" -> {
            // Only probe placement passes through this wrapper. Material checks keep the original CSG.
            if (labels.isNotEmpty() || children.size != 1) invalid()
            return identity
        }
        "union", "intersection", "difference" -> {
            if (labels.isNotEmpty()) invalid()
            return identity
        }
        else -> invalid()
    }
}

private data class End(val z: Double, val dx: Double, val dy: Double)
private data class Cutter(
    val x: Double, val y: Double, val lower: End, val upper: End, val half: Double, val fn: Double = 0.0,
)

private fun BoundsNode.cutter(): Cutter {
    if (children.isNotEmpty()) invalid()
    val args = if (operator == "cube") geometryArguments(labels, values, listOf("size", "center"))
        else geometryArguments(labels, values, listOf("h", "r1", "r2", "center"),
            setOf("r", "d", "d1", "d2", "\$fn", "\$fa", "\$fs", "\$fe"))
    val centered = args.getOrDefault("center", false) as? Boolean ?: invalid()
    if (operator == "cube") {
        val size = args.getOrDefault("size", 1)
        val (w, d, h) = if (size is List<*> && size.size == 3) size.map(::number) else List(3) { number(size) }
        val a = minOf(w / 2, d / 2, h) / 16
        if (a <= 0.0) invalid()
        val bottom = End(if (centered) -h / 2 else 0.0, w / 2, d / 2)
        return Cutter(if (centered) 0.0 else w / 2, if (centered) 0.0 else d / 2,
            bottom, bottom.copy(z = if (centered) h / 2 else h), a)
    }
    val fn = number(args.getOrDefault("\$fn", 0))
    if (fn < 0 || fn % 1.0 != 0.0 || number(args.getOrDefault("\$fa", 12)) < 0.01 ||
        number(args.getOrDefault("\$fs", 2)) < 0.01 || number(args["\$fe"] ?: 0) < 0.0) invalid()
    val h = number(args.getOrDefault("h", 1))
    // Wrappers can forward all six options and leave the unused radii undefined.
    val given = args.filterValues { it != null }.keys
    val (r1, r2) = when (given.intersect(setOf("r", "d", "r1", "r2", "d1", "d2"))) {
        emptySet<String>() -> 1.0 to 1.0
        setOf("r") -> number(args["r"]).let { it to it }
        setOf("d") -> (number(args["d"]) / 2).let { it to it }
        setOf("r1", "r2") -> number(args["r1"]) to number(args["r2"])
        setOf("d1", "d2") -> number(args["d1"]) / 2 to number(args["d2"]) / 2
        else -> invalid()
    }
    val a = minOf(r1, r2, h) / 16
    if (a <= 0.0) invalid()
    return Cutter(0.0, 0.0, End(if (centered) -h / 2 else 0.0, r1, r1),
        End(if (centered) h / 2 else h, r2, r2), a, fn)
}

private data class ProbeBox(val min: Position, val max: Position)
private data class RadialChoice(
    val radius: Double, val height: Double, val centered: Boolean, val position: String, val scale: Double,
)
private data class ProbePair(
    val operator: String, val path: List<Int> = emptyList(), val cap: String, val inner: ProbeBox, val outer: ProbeBox,
    val key: Int? = null, val occurrences: Int? = null, val faces: List<ProbeBox>? = null,
    val radialChoice: RadialChoice? = null, val slot: ProbeSlot? = null,
)

// Nominal rectangles at the two local ends, in model coordinates. They can
// change even if the minimum dimension that sets the probe size stays fixed.
private fun Cutter.faces(world: Transform) = listOf(lower, upper).map { end ->
    val a = world(listOf(x - end.dx, y - end.dy, end.z))
    val b = world(listOf(x + end.dx, y + end.dy, end.z))
    if (a.indices.any { !(a[it] - b[it]).isFinite() } || a.indices.count { a[it] == b[it] } != 1) invalid()
    ProbeBox(List(3) { minOf(a[it], b[it]) }, List(3) { maxOf(a[it], b[it]) })
}

private fun Cutter.box(x: Double, y: Double, z: Double, world: Transform): ProbeBox {
    // The two opposite corners remain opposite even through reflections.
    val a = world(listOf(x - half, y - half, z - half))
    val b = world(listOf(x + half, y + half, z + half))
    val low = List(3) { minOf(a[it], b[it]) }
    val high = List(3) { maxOf(a[it], b[it]) }
    if (low.indices.any { low[it] >= high[it] || !(high[it] - low[it]).isFinite() }) invalid()
    return ProbeBox(low, high)
}

private fun pair(operator: String, label: String, inner: ProbeBox, outer: ProbeBox): ProbePair {
    if (inner.min.indices.none { inner.max[it] < outer.min[it] || outer.max[it] < inner.min[it] }) invalid()
    return ProbePair(operator, cap = label, inner = inner, outer = outer)
}

private fun Cutter.endPairs(operator: String, world: Transform): List<ProbePair> {
    fun at(z: Double) = box(x, y, z, world)
    val offset = 2 * half
    return listOf(
        pair(operator, "lower", at(lower.z + offset), at(lower.z - offset)),
        pair(operator, "upper", at(upper.z - offset), at(upper.z + offset)),
    )
}

internal data class RadialOffsets(
    val scale: Double = 1.0,
    val wallThickness: Double? = null,
    val position: String = "middle",
    val auto: Boolean = false,
)

// The pivot is the point at the nominal radius, transformed into model coordinates.
// Locate its normal after any axis swaps or reflections. Only the outer box moves.
private fun ProbeBox.towards(pivot: Position, offsets: RadialOffsets): ProbeBox {
    val axis = min.indices.singleOrNull { pivot[it] < min[it] || pivot[it] > max[it] } ?: invalid()
    val far = maxOf(max[axis] - pivot[axis], pivot[axis] - min[axis])
    if (!far.isFinite()) invalid()
    val limit = offsets.wallThickness?.div(2) ?: Double.POSITIVE_INFINITY
    val scale = minOf(offsets.scale, limit / far)
    if (scale == 1.0) return this
    fun move(corner: Position) = List(3) { i ->
        val value = pivot[i] + (corner[i] - pivot[i]) * scale
        // Addition at a translated origin may round one step past the bound.
        if (i == axis && kotlin.math.abs(value - pivot[i]) > limit) Math.nextAfter(value, pivot[i]) else value
    }
    val low = move(min)
    val high = move(max)
    if (low.indices.any { !(low[it] < high[it]) || !(high[it] - low[it]).isFinite() } ||
        pivot[axis] in low[axis]..high[axis] ||
        maxOf(high[axis] - pivot[axis], pivot[axis] - low[axis]) > limit) invalid()
    return ProbeBox(low, high)
}

private fun Cutter.radialPairs(world: Transform, requested: RadialOffsets): List<ProbePair> {
    // Decide from local dimensions alone, before any anisotropic scaling.
    val choice = if (requested.auto) {
        val height = upper.z - lower.z
        val centered = lower.z < 0.0
        val position = if (!centered && height >= 16 * lower.dx) "lower" else "middle"
        RadialChoice(lower.dx, height, centered, position, scale = 0.25)
    } else null
    val offsets = if (choice == null) requested else RadialOffsets(scale = choice.scale, position = choice.position)
    // Long subtraction tools can extend far beyond the workpiece. Keep a
    // half-side of clearance from the chosen local end before transforms.
    val z = when (offsets.position) {
        "lower" -> lower.z + 2 * half
        "middle" -> (lower.z + upper.z) / 2
        "upper" -> upper.z - 2 * half
        else -> invalid()
    }
    if (offsets.position != "middle" && (z - half <= lower.z || z + half >= upper.z)) invalid()
    val radius = lower.dx
    // In the nominal regular n-gon, the farthest inner corner has radius at
    // most sqrt(226)/16 times r for n >= 10, or sqrt(50)/16 even for n = 3.
    // Tiny radii can force three facets regardless of the requested count.
    val fine = fn in 10.0..256.0 && radius >= 1.0 / 1048576
    val inner = radius * (if (fine) 0.875 else 0.375)
    val outer = radius * 1.125
    fun side(label: String, dx: Double, dy: Double): ProbePair {
        fun at(distance: Double) = box(dx * distance, dy * distance, z, world)
        val outside = at(outer)
        val adjusted = if (offsets.scale == 1.0 && offsets.wallThickness == null) outside
            else outside.towards(world(listOf(dx * radius, dy * radius, z)), offsets)
        return pair("cylinder", label, at(inner), adjusted).copy(radialChoice = choice)
    }
    val pairs = listOf(
        side("x-", -1.0, 0.0), side("x+", 1.0, 0.0),
        side("y-", 0.0, -1.0), side("y+", 0.0, 1.0),
    )
    if (choice != null || offsets.position != "middle") {
        // A large translation can round away the clearance without collapsing the box.
        val a = world(listOf(0.0, 0.0, lower.z))
        val b = world(listOf(0.0, 0.0, upper.z))
        val axial = a.indices.singleOrNull { a[it] != b[it] } ?: invalid()
        val lo = minOf(a[axial], b[axial])
        val hi = maxOf(a[axial], b[axial])
        if (!lo.isFinite() || !hi.isFinite()) invalid()
        fun inside(box: ProbeBox) = lo < box.min[axial] && box.max[axial] < hi
        if (pairs.any { !inside(it.inner) || !inside(it.outer) }) invalid()
    }
    return pairs
}

private fun BoundsNode.isCutter() = operator == "cube" || operator == "cylinder"

// Charge the full selected tree before filtering or truncating the output. Even
// a background or unsupported subtree can make a visible cutter key ambiguous.
private class Census(val signedCounts: Map<List<*>, Int>, val depth: Int, val visits: Int)

private fun countOccurrences(roots: List<BoundsNode>, maxNodes: Int, sites: ProbeSites?): Census {
    val signedCounts = mutableMapOf<List<*>, Int>()
    val pending = ArrayDeque<Pair<BoundsNode, Int>>()
    var remaining = maxNodes
    var deepest = 0
    var missingKey = false
    fun enqueue(children: List<BoundsNode>, depth: Int) {
        if (children.size > remaining) throw DiagramBudgetExceeded("Probe traversal exceeds $maxNodes CSG occurrences")
        remaining -= children.size
        for (child in children) pending.addLast(child to depth)
    }
    enqueue(roots, 1)
    while (pending.isNotEmpty()) {
        val (node, depth) = pending.removeLast()
        deepest = maxOf(deepest, depth)
        if (sites != null && node.isCutter()) {
            val key = node.probeKey
            if (key == null) missingKey = true else {
                sites.counts.merge(key.exact, 1, Int::plus)
                key.signed?.let { signedCounts.merge(it, 1, Int::plus) }
            }
        }
        enqueue(node.children, depth + 1)
    }
    if (missingKey) unsupportedGeometry("Missing cutter identity")
    return Census(signedCounts, deepest, maxNodes - remaining)
}

// Gson expands each path in every frame. The limit accommodates both ends of
// one full-depth cutter. A group of four radial pairs consumes twice that space.
internal class ProbePathBudget {
    private var indices = 0L
    fun charge(depth: Int, maxNodes: Int, pairCount: Int) {
        val limit = maxOf(128L * maxPairs * 16, 2L * maxNodes)
        indices += pairCount.toLong() * depth
        if (indices > limit) throw DiagramBudgetExceeded("Probe report exceeds $limit path indices")
    }
}

private class ProbeFrame(
    val children: List<BoundsNode>, val negative: Boolean = false,
    val difference: Boolean = false, val local: Transform = identity,
) {
    var next = 0
    var first = true
}

/** Propose fixed boxes from one evaluated CSG, without asserting that either contains material.
 * The caller must check the hypothesis on the original model. Paths use unfiltered child indices. */
internal fun probeSuggestions(
    roots: List<BoundsNode>, maxNodes: Int, keys: MutableMap<List<*>, Int>? = null,
    paths: ProbePathBudget = ProbePathBudget(), radial: Boolean = false,
    offsets: RadialOffsets = RadialOffsets(), sites: ProbeSites = ProbeSites(),
): JsonObject {
    val census = countOccurrences(roots, maxNodes, if (keys == null) null else sites)
    val pairs = mutableListOf<ProbePair>()
    val stack = mutableListOf(ProbeFrame(roots))
    val transforms = mutableListOf<Transform>()
    // Evaluate from cutter to root. Composing the mappings in advance changes binary64 rounding.
    val world: Transform = { p -> transforms.foldRight(p) { transform, point -> transform(point) } }
    // Retain the previous worst-case work per tree without limiting any individual chain.
    val transformBudget = 128L * maxNodes
    var remaining = transformBudget
    val skipped = mutableMapOf<String, Int>()
    var truncated = false
    while (stack.isNotEmpty()) {
        val frame = stack.last()
        if (frame.next == frame.children.size) {
            if (frame.local !== identity) transforms.removeLast()
            stack.removeLast()
            continue
        }
        val node = frame.children[frame.next++]
        if (node.operator == "background") continue
        val negative = frame.negative xor (frame.difference && !frame.first)
        frame.first = false
        try {
            if (node.labels.size != node.values.size || node.labels.any { it != null && it !is String }) invalid()
            if (node.isCutter()) {
                val cutter = node.cutter()
                if (!negative) continue
                if (radial && (node.operator != "cylinder" || cutter.lower.dx != cutter.upper.dx)) continue
                remaining -= transforms.size
                if (remaining < 0) throw DiagramBudgetExceeded("Probe transformation work exceeds $transformBudget steps")
                // Emit a complete group or none, even when a later box collapses.
                val group = if (radial) cutter.radialPairs(world, offsets) else cutter.endPairs(node.operator, world)
                if (pairs.size == maxPairs) {
                    truncated = true
                    continue
                }
                // Snapshot only emitted paths, so deep or rejected cutters cannot cause quadratic copying.
                val faces = if (keys == null) null else cutter.faces(world)
                paths.charge(stack.size, maxNodes, group.size)
                val path = stack.map { it.next - 1 }
                if (keys == null) {
                    group.mapTo(pairs) { it.copy(path = path) }
                } else {
                    val site = requireNotNull(node.probeKey)
                    val id = keys.getOrPut(site.exact) { keys.size }
                    val count = sites.counts.getValue(site.exact)
                    val slot = site.slot?.copy(occurrences = census.signedCounts.getValue(requireNotNull(site.signed)))
                    group.mapTo(pairs) {
                        sites.pairs.add(site)
                        it.copy(path = path, key = id, occurrences = count, faces = faces, slot = slot)
                    }
                }
                continue
            }
            val local = node.transform()
            if (local !== identity) transforms.add(local)
            stack.add(ProbeFrame(node.children, negative, node.operator == "difference", local))
        } catch (_: UnsupportedOperationException) {
            skipped[node.operator] = 1 + (skipped[node.operator] ?: 0)
        }
    }
    return JsonObject().apply {
        add("pairs", Gson().toJsonTree(pairs))
        addProperty("maxDepth", census.depth)
        addProperty("visited", census.visits)
        addProperty("skipped", skipped.values.sum())
        add("skippedByOperator", Gson().toJsonTree(skipped))
        addProperty("truncated", truncated)
    }
}
