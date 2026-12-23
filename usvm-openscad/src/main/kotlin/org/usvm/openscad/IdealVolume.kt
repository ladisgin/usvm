package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval

// A missing outer bound means unknown. A zero dimension is reserved for an
// absent group, never for a failed proof or for an unsupported primitive.
private class Solid(
    val op: String, val dim: Int, val outer: VolumeAxes?,
    val parts: List<Solid> = emptyList(), val map: VolumeMap? = null, val primitive: VolumePrimitive? = null,
)

private fun envelope(parts: List<Solid>): VolumeAxes? {
    val boxes = parts.map { it.outer ?: return null }
    if (boxes.isEmpty()) return null
    return List(boxes.first().size) { i -> RealInterval(boxes.minOf { it[i].lower }, boxes.maxOf { it[i].upper }) }
}

private fun disjoint(a: VolumeAxes, b: VolumeAxes) =
    a.indices.any { i -> a[i].upper < b[i].lower || a[i].lower > b[i].upper }

private class VolumeProof(private var remaining: Int) {
    private fun charge() {
        if (--remaining < 0) throw DiagramBudgetExceeded("Ideal volume traversal budget exceeded")
    }

    private fun compile(n: BoundsNode): Solid {
        charge()
        val op = n.operator
        if (op in setOf("cube", "cylinder", "sphere")) {
            val primitive = volumePrimitive(n)
            return Solid(op, 3, primitive.outer, primitive = primitive)
        }
        val children = n.children.map(::compile)
        val parts = children.filter { it.dim != 0 }
        val dim = parts.firstOrNull()?.dim ?: 0
        if (parts.any { it.dim != dim }) rejectVolume("mixed dimensions")
        val box = envelope(parts)
        return when (op) {
            "union", "hull", "intersection", "difference", "minkowski" -> {
                if (n.labels.isNotEmpty()) rejectVolume("unexpected arguments on $op")
                if (op == "intersection" && parts.size != children.size ||
                    op == "difference" && children.firstOrNull()?.dim == 0)
                    rejectVolume("absent Boolean operand")
                // A difference stays within its stock. An unbounded
                // Minkowski operand cannot be dropped from a union or cut.
                val bound = when (op) {
                    "difference" -> parts.firstOrNull()?.outer
                    "minkowski" -> null
                    else -> box
                }
                Solid(op, dim, bound, parts)
            }
            "render", "color" -> Solid("union", dim, box, parts)
            "translate", "scale", "rotate", "multmatrix" -> {
                val map = volumeMap(n, dim)
                Solid(op, dim, box?.let(map.forward), parts, map)
            }
            "square", "polygon", "circle", "polyhedron", "offset", "projection", "linear_extrude", "rotate_extrude" -> {
                val size = if (op in setOf("polyhedron", "linear_extrude", "rotate_extrude")) 3 else 2
                Solid(op, size, idealProfileEnvelope(n, box, ::charge))
            }
            else -> rejectVolume("unsupported operator $op")
        }
    }

    // A proof is directional. In particular, the exterior of every operand
    // of a hull does not imply the exterior of the hull itself.
    private fun proves(s: Solid, p: VolumeAxes, inside: Boolean): Boolean {
        charge()
        if (s.outer != null && disjoint(s.outer, p)) return !inside
        s.primitive?.let { return it.classify(p) == if (inside) BoxRelation.INSIDE else BoxRelation.OUTSIDE }
        if (s.parts.isEmpty()) return false
        val q = s.map?.inverse?.invoke(p) ?: p
        return when (s.op) {
            "difference" -> if (inside) {
                proves(s.parts.first(), q, true) && (1 until s.parts.size).all { proves(s.parts[it], q, false) }
            } else {
                // A cut can protect material from an enclosing subtraction
                // even when its own stock has no useful outer bound.
                (1 until s.parts.size).any { proves(s.parts[it], q, true) } || proves(s.parts.first(), q, false)
            }
            "intersection" -> if (inside) s.parts.all { proves(it, q, true) } else s.parts.any { proves(it, q, false) }
            "hull" -> inside && s.parts.any { proves(it, q, true) }
            "minkowski" -> false
            else -> if (inside) s.parts.any { proves(it, q, true) } else s.parts.all { proves(it, q, false) }
        }
    }

    private class Seed(val outer: VolumeAxes, val cuts: Int)

    // Candidate locations only. Neither a primitive's envelope nor a
    // positive occurrence alone suffices to certify the final object.
    private fun seeds(root: Solid): List<Seed> {
        val found = mutableListOf<Seed>()
        val maps = mutableListOf<VolumeMap>()
        fun visit(s: Solid, cuts: Int) {
            charge()
            if (s.primitive != null) {
                var box = s.primitive.outer
                for (map in maps.asReversed()) {
                    charge()
                    box = map.forward(box)
                }
                found.add(Seed(box, cuts))
            }
            if (s.op == "minkowski") return
            if (s.map != null) maps.add(s.map)
            for ((i, child) in s.parts.withIndex()) {
                visit(child, if (s.op == "difference" && i > 0) cuts + 1 else cuts)
            }
            if (s.map != null) maps.removeAt(maps.lastIndex)
        }
        visit(root, 0)
        return found
    }

    // On small trees a web can be much thinner than either operand. Split at
    // both faces of each primitive's enclosure, including negative occurrences.
    // The cells only guide the search (rotated and curved faces can cross them).
    private fun betweenFaces(root: Solid, seeds: List<Seed>): VolumeAxes? {
        if (seeds.size !in 2..8) return null
        val regions = List(3) { i ->
            val faces = seeds.flatMap { listOf(it.outer[i].lower, it.outer[i].upper) }.distinct().sorted()
            faces.zipWithNext().mapNotNull { (a, b) ->
                val gap = (b - a) / 4
                if (a < a + gap && a + gap < b - gap && b - gap < b) RealInterval(a + gap, b - gap) else null
            }
        }
        for (x in regions[0]) for (y in regions[1]) for (z in regions[2]) {
            val box = listOf(x, y, z)
            if (proves(root, box, true)) return box
        }
        return null
    }

    fun witness(roots: List<BoundsNode>): VolumeAxes? {
        val root = compile(BoundsNode("union", emptyList<String>(), emptyList<Any>(), roots))
        if (root.dim != 3) return null
        val seeds = seeds(root)
        betweenFaces(root, seeds)?.let { return it }
        // Nested subtractions often leave narrow supports inside a hollow shell.
        for (seed in seeds.filter { it.cuts % 2 == 0 }.sortedByDescending { it.cuts }) {
            val width = seed.outer.map { it.upper - it.lower }
            val radius = width.min() / 256
            if (!radius.isFinite() || radius <= 0) continue
            val mid = seed.outer.map { it.lower * .5 + it.upper * .5 }
            fun tryBox(x: Double, y: Double, z: Double): VolumeAxes? {
                val position = listOf(x, y, z)
                val box = List(3) { i ->
                    val v = mid[i] + position[i] * width[i]
                    if (!(v - radius < v && v < v + radius) || !(v - radius).isFinite() || !(v + radius).isFinite())
                        return null
                    RealInterval(v - radius, v + radius)
                }
                return box.takeIf { proves(root, it, true) }
            }
            tryBox(0.0, 0.0, 0.0)?.let { return it }
            for (z in listOf(-.25, .25, 0.0)) {
                if (z != 0.0) tryBox(0.0, 0.0, z)?.let { return it }
                for (d in listOf(.25, -.25, .4375, -.4375)) {
                    tryBox(d, 0.0, z)?.let { return it }
                    tryBox(0.0, d, z)?.let { return it }
                }
            }
        }
        return null
    }
}

/** Certify a fixed positive-volume box for every parameter valuation.
 * Failure is inconclusive, including when a tool removes all material. */
internal fun idealVolume(roots: List<BoundsNode>, maxNodes: Int, result: JsonObject): Boolean? {
    val axes = try {
        VolumeProof(maxNodes).witness(roots)
    } catch (_: ArithmeticException) {
        rejectVolume("cannot enclose transformed coordinates")
    } ?: return null
    result.add("witnessBox", JsonObject().apply {
        add("min", JsonArray().apply { axes.forEach { add(it.lower) } })
        add("max", JsonArray().apply { axes.forEach { add(it.upper) } })
    })
    return true
}
