package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.math.abs

/** A bounded subset of the OpenSCAD 2021.01 DxfData reader. Unknown input or a
 * probe near a boundary must go through the existing native geometry path. */
internal class LineDxf(private val assets: Map<String, ByteArray>) {
    internal data class Point(val x: Long, val y: Long)
    internal data class Edge(val a: Point, val b: Point) {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lengthBound = abs(dx) + abs(dy)

        // Coordinates on the 1/1024 grid are bounded by 2^19, so all determinants
        // and their small integer multiples fit in a signed Long.
        fun side(p: Point) = dx * (p.y - a.y) - dy * (p.x - a.x)

        private fun beyond(other: Edge): Boolean {
            val u = side(other.a)
            val v = side(other.b)
            return minOf(u, v) > 2 * lengthBound || maxOf(u, v) < -2 * lengthBound
        }

        fun separated(other: Edge): Boolean =
            maxOf(a.x, b.x) + 2 < minOf(other.a.x, other.b.x) ||
                maxOf(other.a.x, other.b.x) + 2 < minOf(a.x, b.x) ||
                maxOf(a.y, b.y) + 2 < minOf(other.a.y, other.b.y) ||
                maxOf(other.a.y, other.b.y) + 2 < minOf(a.y, b.y) ||
                beyond(other) || other.beyond(this)
    }

    // Cache both success and refusal per immutable asset. Bound total quadratic
    // validation work by charging n^2 for each of at most 1024 edges per drawing.
    private data class Key(val file: String, val fragments: Int?)
    private val parsed = mutableMapOf<Key, List<Edge>?>()
    private var remainingBytes = 16 * 1024 * 1024
    private var remainingPairs = 4 * 1024 * 1024

    /** xy has already been expanded by extrusionRelation. Reject layer selection,
     * origin changes, scaling and all other import options beyond tessellation. */
    fun classify(labels: List<*>, values: List<*>, xy: List<RealInterval>): BoxRelation? {
        if (xy.size != 2 || labels.size != values.size || labels.distinct().size != labels.size) return null
        var name: String? = null
        var fn: Int? = null
        var fa: Double? = null
        var fs: Double? = null
        for (i in labels.indices) {
            val value = values[i]
            when (labels[i]) {
                "file" -> name = value as? String ?: return null
                "\$fn" -> {
                    val n = (value as? Number)?.toDouble() ?: return null
                    if (n !in 0.0..256.0 || n != Math.rint(n)) return null
                    fn = n.toInt()
                }
                "\$fa", "\$fs" -> {
                    val n = (value as? Number)?.toDouble() ?: return null
                    if (!n.isFinite() || n < 0.01) return null
                    if (labels[i] == "\$fa") fa = n else fs = n
                }
                else -> return null
            }
        }
        val file = name ?: return null
        // Require explicit effective settings for curves. An omitted value
        // in raw IR could inherit resolution from an enclosing extrusion.
        val key = Key(file, fn.takeIf { fa == 12.0 && fs == 2.0 })
        if (!parsed.containsKey(key)) {
            val bytes = assets[file] ?: return null
            if (bytes.size > remainingBytes || parsed.size >= 4096) return null
            remainingBytes -= bytes.size
            parsed[key] = parse(bytes, key.fragments)
        }
        val edges = parsed[key] ?: return null
        val (x, y) = xy
        // An entire connected rectangle disjoint from every edge has constant
        // parity. Include one extra cell so the rounded sample stays on its side.
        if (xy.any { it.lower < -512 || it.upper > 512 }) return null
        val p = Point(Math.round(x.lower * 1024), Math.round(y.lower * 1024))
        var inside = false
        for (e in edges) {
            val (a, b) = e
            if (x.upper * 1024 + 1 >= minOf(a.x, b.x) && x.lower * 1024 - 1 <= maxOf(a.x, b.x) &&
                y.upper * 1024 + 1 >= minOf(a.y, b.y) && y.lower * 1024 - 1 <= maxOf(a.y, b.y)) return null
            // Half-open Y avoids counting an extremum as a single crossing.
            if ((a.y > p.y) != (b.y > p.y) && (e.side(p) > 0) == (e.dy > 0)) inside = !inside
        }
        return if (inside) BoxRelation.INSIDE else BoxRelation.OUTSIDE
    }

    private val decimal = Regex("-?[0-9]{1,3}(?:[.][0-9]{1,3})?")

    private fun coordinate(text: String): Long? {
        if (!decimal.matches(text)) return null
        val value = text.toDoubleOrNull() ?: return null
        if (abs(value) > 512) return null
        // Millimetres with <=3 decimal places scale to multiples of 1/125
        // in Grid2d units. No tie is possible (distance to a half >= 0.004).
        return Math.round(value * 1024)
    }

    private fun parse(bytes: ByteArray, fragments: Int?): List<Edge>? {
        if (bytes.size !in 1..131072) return null
        val text = bytes.toString(Charsets.US_ASCII).replace("\r\n", "\n").removeSuffix("\n")
        if (text.any { it != '\n' && it !in ' '..'~' }) return null
        val lines = text.split('\n', limit = 12320).map { it.trim(' ') }
        if (lines.getOrNull(3) == "HEADER") {
            return validate(Ac1015Dxf.parse(lines, fragments ?: return null) ?: return null)
        }
        var i = 0
        fun take(code: String, data: String): Boolean {
            if (lines.getOrNull(i) != code || lines.getOrNull(i + 1) != data) return false
            i += 2
            return true
        }
        fun axis(code: String): Long? {
            if (lines.getOrNull(i) != code) return null
            i += 2
            return coordinate(lines.getOrNull(i - 1) ?: return null)
        }
        if (!take("0", "SECTION")) return null
        if (take("2", "BLOCKS") && (!take("0", "ENDSEC") || !take("0", "SECTION"))) return null
        if (!take("2", "ENTITIES")) return null
        val edges = mutableListOf<Edge>()
        while (take("0", "LINE")) {
            if (edges.size >= 1024 || !take("8", "0")) return null
            val x = axis("10") ?: return null
            val u = axis("11") ?: return null
            val y = axis("20") ?: return null
            val v = axis("21") ?: return null
            val edge = Edge(Point(x, y), Point(u, v))
            if (edges.isNotEmpty() && edges.last().b != edge.a) return null
            edges.add(edge)
        }
        if (!take("0", "ENDSEC")) return null
        if (take("0", "SECTION") &&
            (!take("2", "OBJECTS") || !take("0", "DICTIONARY") || !take("0", "ENDSEC"))) return null
        if (!take("0", "EOF") || i != lines.size || edges.size < 3 || edges.last().b != edges.first().a) return null
        return validate(edges)
    }

    // A simple graph of degree two is a disjoint union of cycles. This
    // mirrors DxfData's traversal without relying on entity order or winding.
    private fun validate(edges: List<Edge>): List<Edge>? {
        if (edges.size !in 3..1024) return null
        val charge = edges.size * edges.size
        if (charge > remainingPairs) return null
        remainingPairs -= charge
        val adjacent = mutableMapOf<Point, MutableList<Point>>()
        for ((a, b) in edges) {
            if (a == b) return null
            adjacent.getOrPut(a) { mutableListOf() }.add(b)
            adjacent.getOrPut(b) { mutableListOf() }.add(a)
        }
        for ((point, neighbors) in adjacent) {
            if (neighbors.size != 2 || neighbors[0] == neighbors[1]) return null
            val incoming = Edge(neighbors[0], point)
            val outgoing = Edge(point, neighbors[1])
            // All three altitudes exceed 1/8 of a Grid2d cell, hence 8
            // Clipper cells. CleanPolygon's 1.415-cell threshold cannot fire.
            if (8 * abs(incoming.side(outgoing.b)) <= incoming.lengthBound + outgoing.lengthBound) return null
            for (x in point.x-1..point.x+1) for (y in point.y-1..point.y+1) {
                if ((x != point.x || y != point.y) && Point(x, y) in adjacent) return null
            }
        }
        for ((index, edge) in edges.withIndex()) {
            for (j in 0 until index) {
                val prior = edges[j]
                if (edge.a == prior.a || edge.a == prior.b || edge.b == prior.a || edge.b == prior.b) continue
                if (!edge.separated(prior)) return null
            }
        }
        return edges
    }
}
