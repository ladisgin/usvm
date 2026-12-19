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
        "v" in args -> {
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
        "union", "intersection", "difference" -> {
            if (labels.isNotEmpty()) invalid()
            return identity
        }
        else -> invalid()
    }
}

private data class End(val z: Double, val dx: Double, val dy: Double)
private data class Cutter(val x: Double, val y: Double, val lower: End, val upper: End, val half: Double)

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
    val (r1, r2) = when (args.keys.intersect(setOf("r", "d", "r1", "r2", "d1", "d2"))) {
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
        End(if (centered) h / 2 else h, r2, r2), a)
}

private data class ProbeBox(val min: Position, val max: Position)
private data class ProbePair(
    val operator: String, val path: List<Int>, val cap: String, val inner: ProbeBox, val outer: ProbeBox,
    val key: Int? = null, val occurrences: Int? = null, val faces: List<ProbeBox>? = null,
)

// Nominal rectangles at the two local ends, in model coordinates. They can
// change even if the minimum dimension that sets the probe size stays fixed.
private fun Cutter.faces(world: Transform) = listOf(lower, upper).map { end ->
    val a = world(listOf(x - end.dx, y - end.dy, end.z))
    val b = world(listOf(x + end.dx, y + end.dy, end.z))
    if (a.indices.any { !(a[it] - b[it]).isFinite() } || a.indices.count { a[it] == b[it] } != 1) invalid()
    ProbeBox(List(3) { minOf(a[it], b[it]) }, List(3) { maxOf(a[it], b[it]) })
}

private fun Cutter.pair(operator: String, path: List<Int>, top: Boolean, world: Transform): ProbePair {
    fun box(z: Double): ProbeBox {
        // The two opposite corners remain opposite even through reflections.
        val a = world(listOf(x - half, y - half, z - half))
        val b = world(listOf(x + half, y + half, z + half))
        val low = List(3) { minOf(a[it], b[it]) }
        val high = List(3) { maxOf(a[it], b[it]) }
        if (low.indices.any { low[it] >= high[it] || !(high[it] - low[it]).isFinite() }) invalid()
        return ProbeBox(low, high)
    }
    val cap = if (top) upper.z else lower.z
    val offset = if (top) -2 * half else 2 * half
    val inner = box(cap + offset)
    val outer = box(cap - offset)
    if (inner.min.indices.none { inner.max[it] < outer.min[it] || outer.max[it] < inner.min[it] }) invalid()
    return ProbePair(operator, path, if (top) "upper" else "lower", inner, outer)
}

/** Propose fixed boxes from one evaluated CSG, without asserting that either contains material.
 * The caller must check the hypothesis on the original model. Paths use unfiltered child indices. */
internal fun probeSuggestions(roots: List<BoundsNode>, keys: MutableMap<List<*>, Int>? = null): JsonObject {
    val pairs = mutableListOf<ProbePair>()
    // Count before filtering, including occurrences beyond the output limit
    // and under unsupported transforms. An unseen duplicate cannot be unique.
    val counts = mutableMapOf<List<*>, Int>()
    fun count(node: BoundsNode) {
        if (node.operator == "cube" || node.operator == "cylinder") {
            val key = node.probeKey ?: unsupportedGeometry("Missing cutter identity")
            counts[key] = (counts[key] ?: 0) + 1
        }
        node.children.forEach(::count)
    }
    if (keys != null) roots.forEach(::count)
    var skipped = 0
    var truncated = false
    fun visit(node: BoundsNode, path: List<Int>, negative: Boolean, world: Transform) {
        if (node.operator == "background") return
        try {
            if (node.labels.size != node.values.size || node.labels.any { it != null && it !is String }) invalid()
            if (node.operator == "cube" || node.operator == "cylinder") {
                val cutter = node.cutter()
                if (negative) {
                    // Keep the two ends together even if rounding collapses the second pair.
                    val lower = cutter.pair(node.operator, path, false, world)
                    val upper = cutter.pair(node.operator, path, true, world)
                    if (pairs.size == maxPairs) truncated = true else if (keys == null) {
                        pairs.add(lower)
                        pairs.add(upper)
                    } else {
                        val site = requireNotNull(node.probeKey)
                        val faces = cutter.faces(world)
                        val id = keys.getOrPut(site) { keys.size }
                        val count = counts.getValue(site)
                        pairs.add(lower.copy(key = id, occurrences = count, faces = faces))
                        pairs.add(upper.copy(key = id, occurrences = count, faces = faces))
                    }
                }
                return
            }
            val local = node.transform()
            val childWorld: Transform = if (local === identity) world else { point -> world(local(point)) }
            var first = true
            for ((index, child) in node.children.withIndex()) {
                if (child.operator == "background") continue
                val subtract = node.operator == "difference" && !first
                visit(child, path + index, negative xor subtract, childWorld)
                first = false
            }
        } catch (_: UnsupportedOperationException) {
            skipped++
        }
    }
    for ((index, root) in roots.withIndex()) visit(root, listOf(index), false, identity)
    return JsonObject().apply {
        add("pairs", Gson().toJsonTree(pairs))
        addProperty("skipped", skipped)
        addProperty("truncated", truncated)
    }
}
