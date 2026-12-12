package org.usvm.openscad

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader
import org.usvm.approximation.RealInterval
import kotlin.math.abs
import kotlin.math.max

/** Universal classifications over every point of a fixed spatial probe and every parameter in the current box. */
internal enum class BoxRelation { INSIDE, OUTSIDE, UNKNOWN }

internal data class GeometryBox(
    val axes: List<RealInterval>,
    val translationMagnitude: Double = 0.0,
    val distortion: Double = 1.0,
)

/** Positive-volume subsets of a probe, used only for refuting a point contract. */
internal fun faceStrips(box: GeometryBox): Sequence<GeometryBox> = sequence {
    if (box.axes.any { it.lower >= it.upper }) return@sequence
    // Try Z first to reuse the exact XY key of a cached extrusion section.
    // Stay off the extreme face: it can coincide with the physical cap.
    for (index in box.axes.indices.reversed()) {
        val axis = box.axes[index]
        val width = (axis.upper - axis.lower) / 4
        val left = axis.lower + width
        val right = axis.upper - width
        val start = axis.lower + width / 4
        val end = axis.upper - width / 4
        if (axis.lower <= start && start < left && left < right && right < end && end <= axis.upper) {
            for (strip in listOf(RealInterval(start, left), RealInterval(right, end))) {
                yield(box.copy(axes = box.axes.toMutableList().apply { set(index, strip) }))
            }
        }
    }
}

private val zero = RealInterval(0.0, 0.0)
private val one = RealInterval(1.0, 1.0)
private val two = RealInterval(2.0, 2.0)

/* Work in ordinary part coordinates. This guard excludes float32 overflow, tiny facets and large/cancelling
 * offsets. Within 4096 model units a float32 ulp is at most 2^-11. Allow 16 such ulps for native vertex
 * conversion and snapping on the OpenSCAD 2021.01 CGAL grid. Carry this slack through every translation. */
private const val coordinateLimit = 4096.0
private const val vertexSlack = 1.0 / 128.0
private fun magnitude(x: RealInterval) = max(abs(x.lower), abs(x.upper))
private fun unsupported(detail: String): Nothing = unsupportedGeometry("Continuous geometry: $detail")
private fun real(value: Any?): RealInterval {
    val x = intervalBoundsOrNull(value) ?: (value as? Number)?.toDouble()?.takeIf { it.isFinite() }?.let { RealInterval(it, it) }
        ?: unsupported("expected a finite numeric dimension")
    if (magnitude(x) > coordinateLimit) unsupported("coordinate exceeds $coordinateLimit model units")
    return x
}

private fun vector(value: Any?): List<RealInterval> {
    val axes = value as? List<*> ?: unsupported("expected a 3D vector")
    if (axes.size != 3) unsupported("expected a 3D vector")
    return axes.map(::real)
}

internal fun unionRelations(parts: List<BoxRelation>): BoxRelation = when {
    parts.any { it == BoxRelation.INSIDE } -> BoxRelation.INSIDE
    parts.all { it == BoxRelation.OUTSIDE } -> BoxRelation.OUTSIDE
    else -> BoxRelation.UNKNOWN
}

private fun Map<String, Any?>.centered(): Boolean =
    if ("center" in this) this["center"] as? Boolean ?: unsupported("expected Boolean center") else false

private fun span(size: RealInterval, centered: Boolean): Pair<RealInterval, RealInterval> =
    if (centered) (-(size / two) to size / two) else (zero to size)

internal fun slab(probe: RealInterval, lo: RealInterval, hi: RealInterval): BoxRelation = when {
    probe.lower > lo.upper + vertexSlack && probe.upper < hi.lower - vertexSlack -> BoxRelation.INSIDE
    probe.upper < lo.lower - vertexSlack || probe.lower > hi.upper + vertexSlack -> BoxRelation.OUTSIDE
    else -> BoxRelation.UNKNOWN
}

internal fun intersectRelations(parts: List<BoxRelation>): BoxRelation = when {
    parts.isEmpty() || parts.any { it == BoxRelation.OUTSIDE } -> BoxRelation.OUTSIDE
    parts.all { it == BoxRelation.INSIDE } -> BoxRelation.INSIDE
    else -> BoxRelation.UNKNOWN
}

private fun cubeRelation(args: Map<String, Any?>, probe: GeometryBox): BoxRelation {
    val size = args.getOrDefault("size", 1)
    val axes = if (size is List<*>) vector(size) else List(3) { real(size) }
    if (axes.any { it.lower <= 4 * vertexSlack }) unsupported("cube dimension is nonpositive or too small for the vertex guard")
    val centered = args.centered()
    return intersectRelations(axes.mapIndexed { i, s ->
        val (lo, hi) = span(s, centered)
        slab(probe.axes[i], lo, hi)
    })
}

private data class CylinderDimensions(
    val h: RealInterval, val fn: Double, val bottom: RealInterval, val top: RealInterval, val radius: RealInterval,
)

private fun cylinderDimensions(
    args: Map<String, Any?>, travel: Double?, clear: () -> Boolean = { true },
): CylinderDimensions {
    val h = real(args.getOrDefault("h", 1))
    val fn = (args["\$fn"] as? Number)?.toDouble()
    if (fn == null || fn !in 3.0..256.0 || fn != Math.rint(fn))
        unsupported("cylinder requires fixed integer \$fn in [3,256]")
    for (key in listOf("\$fa", "\$fs")) {
        if (key in args && (args[key] as? Number)?.toDouble()?.let { it.isFinite() && it >= 0.01 } != true)
            unsupported("unsupported cylinder $key")
    }
    val keys = args.keys.intersect(setOf("r", "d", "r1", "r2", "d1", "d2"))
    val (bottom, top) = when (keys) {
        emptySet<String>() -> one to one
        setOf("r") -> real(args["r"]).let { it to it }
        setOf("d") -> (real(args["d"]) / two).let { it to it }
        setOf("r1", "r2") -> real(args["r1"]) to real(args["r2"])
        setOf("d1", "d2") -> real(args["d1"]) / two to real(args["d2"]) / two
        else -> unsupported("ambiguous or incomplete radius arguments")
    }
    val radius = RealInterval(minOf(bottom.lower, top.lower), maxOf(bottom.upper, top.upper))
    // Keep each end edge 2*r*sin(pi/n) longer than 16 vertex guards.
    // Concavity on [0, pi/4] gives sin(pi/n) >= 2*sqrt(2)/n for n >= 4.
    // For triangles use the weaker bound 2/n on [0, pi/2].
    // In compact finite models the whole vertex path stays within 512 units:
    // rotations preserve length and sqrt(3) * 256 < 512. Here 16 float32 ulps
    // fit in 2^-10. Only relax the minimum facet size, not probe clearances.
    val factor = (if (fn >= 4) 3 else 4) * fn
    if (h.lower <= 4 * vertexSlack || radius.lower <= factor * vertexSlack &&
        (travel == null || travel + maxOf(h.upper, radius.upper) > 256.0 ||
            radius.lower <= factor / 1024 || !clear()))
        unsupported("cylinder too thin for the native facet and vertex guard")
    return CylinderDimensions(h, fn, bottom, top, radius)
}

private fun cylinderArguments(labels: List<*>, values: List<*>) =
    geometryArguments(labels, values, listOf("h", "r1", "r2", "center"),
        setOf("r", "d", "d1", "d2", "\$fn", "\$fa", "\$fs"))

internal fun cylinderEnvelope(labels: List<*>, values: List<*>, compact: Boolean): List<RealInterval> {
    val args = cylinderArguments(labels, values)
    // On a probe the classifier checks the actual path length separately.
    val dimensions = cylinderDimensions(args, if (compact) 0.0 else null)
    val radial = dimensions.radius.upper
    val (lo, hi) = span(dimensions.h, args.centered())
    return listOf(RealInterval(-radial, radial), RealInterval(-radial, radial), RealInterval(lo.lower, hi.upper))
}

private fun cylinderRelation(args: Map<String, Any?>, probe: GeometryBox, compact: (() -> Boolean)?): BoxRelation {
    val travel = probe.translationMagnitude.takeIf { compact != null && probe.distortion == 1.0 }
    val (h, fn, bottom, top, radius) = cylinderDimensions(args, travel, compact ?: { false })
    val (lo, hi) = span(h, args.centered())
    val z = slab(probe.axes[2], lo, hi)
    // Every regular n-gon contains the disk r*cos(pi/n). Rational lower bounds avoid depending
    // on the phase or on transcendental rounding. Its outer square contains every vertex.
    val innerFactor = when {
        fn >= 8 -> 0.90
        fn >= 4 -> 0.70
        else -> 0.49
    }
    val xy = probe.axes.take(2)
    val radial = when {
        xy.any { it.lower > radius.upper + vertexSlack || it.upper < -radius.upper - vertexSlack } -> BoxRelation.OUTSIDE
        StrictMath.hypot(magnitude(xy[0]), magnitude(xy[1])) < radius.lower * innerFactor - 2 * vertexSlack -> BoxRelation.INSIDE
        else -> BoxRelation.UNKNOWN
    }
    if (z == BoxRelation.OUTSIDE || radial != BoxRelation.UNKNOWN) return intersectRelations(listOf(z, radial))

    // A wide probe may miss the polygon along a box axis without lying
    // beyond any single facet. +X was covered by the outer square above.
    // The bound includes both end rings, so it also encloses a taper.
    val guard = 3 * vertexSlack
    val (minX, maxY) = radialExtrema(radius, fn.toInt())
    if (xy[0].upper < minX.lower - guard || xy[1].lower > maxY.upper + guard || xy[1].upper < -maxY.upper - guard)
        return BoxRelation.OUTSIDE

    // Enlarge Z before normalizing: a small vertex shift can change the
    // cross-section substantially on a steep wall. For a centered body,
    // z/h + 1/2 avoids treating the base and the height as independent.
    val t = (probe.axes[2] + RealInterval(-vertexSlack, vertexSlack)) / h +
        (if (args.centered()) one / two else zero)
    fun radiusAt(value: Double): RealInterval {
        val v = RealInterval(value, value)
        return (one - v) * bottom + v * top
    }
    // Each possible radius is affine in t, so its extrema occur at the ends.
    val first = radiusAt(t.lower.coerceIn(0.0, 1.0))
    val last = radiusAt(t.upper.coerceIn(0.0, 1.0))
    val apothem = StrictMath.cos(Math.PI / fn)
    val (minSupport, maxSupport) = longitudeSupports(xy[0], xy[1], fn.toInt())
    return when {
        minSupport > apothem * maxOf(first.upper, last.upper) + guard -> BoxRelation.OUTSIDE
        z == BoxRelation.INSIDE && maxSupport < apothem * minOf(first.lower, last.lower) - guard -> BoxRelation.INSIDE
        else -> BoxRelation.UNKNOWN
    }
}

private fun low(k: Double, axis: RealInterval) = k * if (k < 0) axis.upper else axis.lower
private fun high(k: Double, axis: RealInterval) = k * if (k < 0) axis.lower else axis.upper

// Strongest separating and containing tests over all polygon edge normals.
private fun longitudeSupports(x: RealInterval, y: RealInterval, n: Int): Pair<Double, Double> {
    var minSupport = Double.NEGATIVE_INFINITY
    var maxSupport = Double.NEGATIVE_INFINITY
    for (j in 0 until n) {
        val longitude = (2 * j + 1) * Math.PI / n
        val dx = StrictMath.cos(longitude)
        val dy = StrictMath.sin(longitude)
        minSupport = maxOf(minSupport, low(dx, x) + low(dy, y))
        maxSupport = maxOf(maxSupport, high(dx, x) + high(dy, y))
    }
    return minSupport to maxSupport
}

/** Test the supporting planes of the tessellation from OpenSCAD 2021.01.
 * At longitude bisector lambda the support of ring phi is a*r*sin(phi).
 * The plane between adjacent rings therefore has support a*r*cos(pi/(2m)):
 * substituting either ring into its normal gives a*r*cos(phi-theta).
 * A separating face suffices for OUTSIDE; other separating axes are optional.
 */
private fun sphereRelation(sphere: FacetedSphere, probe: GeometryBox): BoxRelation {
    val (x, y, z) = probe.axes
    val (r, n) = sphere
    val m = sphere.rings
    val c = sphere.pole
    val a = StrictMath.cos(Math.PI / n)
    // The normals have length <= 1. Three coordinate guards dominate the
    // displacement of every triangle and the fixed-angle evaluation error.
    val guard = 3 * vertexSlack
    if (z.lower > c * r.upper + guard || -z.upper > c * r.upper + guard) return BoxRelation.OUTSIDE
    var contained = magnitude(z) < c * r.lower - guard

    val (minSupport, maxSupport) = longitudeSupports(x, y, n)
    for (k in 1 until m) {
        val theta = k * Math.PI / m
        val radial = StrictMath.sin(theta)
        val dz = a * StrictMath.cos(theta)
        if (radial * minSupport + low(dz, z) > a * c * r.upper + guard) return BoxRelation.OUTSIDE
        if (radial * maxSupport + high(dz, z) >= a * c * r.lower - guard) contained = false
    }
    return if (contained) BoxRelation.INSIDE else BoxRelation.UNKNOWN
}

/** An untwisted, unscaled extrusion is the product of a fixed planar section and a Z interval. */
internal fun extrusionRelation(labels: List<*>, values: List<*>, probe: GeometryBox,
                              classifySection: (List<RealInterval>) -> BoxRelation): BoxRelation {
    val args = geometryArguments(labels, values, listOf("height"), setOf("center", "convexity", "twist", "slices",
        "scale", "\$fn", "\$fa", "\$fs"))
    val height = real(args.getOrDefault("height", 100))
    if (height.lower <= 4 * vertexSlack) unsupported("linear_extrude height too small for the vertex guard")
    fun number(value: Any?) = (value as? Number)?.toDouble()
    val scale = args.getOrDefault("scale", 1)
    if (number(scale) != 1.0 && !(scale is List<*> && scale.size == 2 && scale.all { number(it) == 1.0 }))
        unsupported("linear_extrude requires unit scale")
    if (number(args.getOrDefault("twist", 0)) != 0.0 || number(args.getOrDefault("slices", 1)) != 1.0)
        unsupported("linear_extrude requires zero twist and a single slice")
    for (label in listOf("convexity", "\$fn", "\$fa", "\$fs")) {
        if (label in args && number(args[label])?.let { it.isFinite() && it >= 0.0 } != true)
            unsupported("invalid or variable linear_extrude $label")
    }
    val (lo, hi) = span(height, args.centered())
    // Validate the profile even when the Z range alone separates the probe. A native
    // diagnostic (such as an unreadable DXF) must keep the check inconclusive.
    val guardedXY = probe.axes.take(2).map { it + RealInterval(-vertexSlack, vertexSlack) }
    return intersectRelations(listOf(slab(probe.axes[2], lo, hi), classifySection(guardedXY)))
}

/** OpenSCAD applies Euler rotations in X, Y, Z order. A quarter turn
 * preserves axis alignment, so pulling back a box requires no hull. */
internal class QuarterTurns private constructor(private val turns: List<Int>) {
    companion object {
        fun parse(labels: List<*>, values: List<*>): QuarterTurns? {
            if (labels.size != 1 || values.size != 1 || (labels[0] != null && labels[0] != "a")) return null
            val angles = when (val angle = values[0]) {
                is Number -> listOf(0, 0, angle)
                is List<*> -> angle.takeIf { it.size <= 3 } ?: return null
                else -> return null
            }
            return QuarterTurns(angles.map {
                val degrees = (it as? Number)?.toDouble() ?: return null
                if (abs(degrees) > coordinateLimit || degrees % 90.0 != 0.0) return null
                Math.floorMod((degrees / 90.0).toInt(), 4)
            })
        }
    }

    fun <T> apply(input: List<T>, inverse: Boolean, negate: (T) -> T): List<T> {
        val axes = input.toMutableList()
        for (axis in if (inverse) turns.indices.reversed() else turns.indices) {
            val i = (axis + 1) % 3
            val j = (axis + 2) % 3
            repeat(if (inverse) (4 - turns[axis]) % 4 else turns[axis]) {
                val old = axes[i]
                axes[i] = negate(axes[j])
                axes[j] = old
            }
        }
        return axes
    }
}

private fun inverseRotation(labels: List<*>, values: List<*>, probe: GeometryBox): GeometryBox {
    val rotation = QuarterTurns.parse(labels, values)
        ?: return inverseTransform("rotate", labels, values, probe, coordinateLimit, vertexSlack, ::real)
    val axes = rotation.apply(probe.axes, inverse = true) { -it }
    val guard = RealInterval(-vertexSlack, vertexSlack)
    return probe.copy(axes = axes.map { it + guard })
}

/** Interpret a CSG node with the same ordered children as the native renderer. */
internal fun classifyGeometry(
    name: String, labels: List<*>, values: List<*>, children: Int, probe: GeometryBox,
    compact: (() -> Boolean)? = null, classifyChild: (Int, GeometryBox) -> BoxRelation,
): BoxRelation {
    if (name == "sphere") {
        if (children != 0) unsupported("unexpected sphere children")
        val sphere = facetedSphere(labels, values, probe.translationMagnitude)
            ?: unsupported("sphere requires a supported radius and fixed integer fragment count")
        return sphereRelation(sphere, probe)
    }
    if (name == "cube" || name == "cylinder") {
        if (children != 0) unsupported("unexpected primitive children")
        return if (name == "cube") cubeRelation(geometryArguments(labels, values, listOf("size", "center")), probe)
        else cylinderRelation(cylinderArguments(labels, values), probe, compact)
    }
    val local = when (name) {
        "rotate" -> inverseRotation(labels, values, probe)
        "scale", "mirror", "color", "multmatrix" -> {
            // 2021.01 ignores the named argument a. Accept an explicit default
            // opacity only, while still checking the color itself and all children.
            val names = if (compact != null && name == "color" && labels.size == 2 &&
                labels.last() == "a" && (values.last() as? Number)?.toDouble() == 1.0
            ) listOf(labels.first(), "alpha") else labels
            inverseTransform(name, names, values, probe, coordinateLimit, vertexSlack, ::real)
        }
        "translate" -> {
            val args = geometryArguments(labels, values, listOf("v"))
            val v = args["v"]
            val offset = if (compact != null && v is List<*> && v.size == 2) v.map(::real) + zero else vector(v)
            val travel = probe.translationMagnitude + offset.maxOf(::magnitude)
            if (travel > coordinateLimit) unsupported("combined translation exceeds $coordinateLimit model units")
            GeometryBox(probe.axes.zip(offset).map { (axis, shift) ->
                (axis - shift) + RealInterval(-vertexSlack, vertexSlack)
            }, travel, probe.distortion)
        }
        "union", "intersection", "difference" -> {
            if (labels.isNotEmpty()) unsupported("unexpected Boolean operator arguments")
            probe
        }
        else -> unsupported("unsupported operator $name")
    }
    val parts = (0 until children).map { classifyChild(it, local) }
    return when (name) {
        "intersection" -> intersectRelations(parts)
        "difference" -> when {
            parts.isEmpty() || parts.first() == BoxRelation.OUTSIDE || parts.drop(1).any { it == BoxRelation.INSIDE } -> BoxRelation.OUTSIDE
            parts.first() == BoxRelation.INSIDE && parts.drop(1).all { it == BoxRelation.OUTSIDE } -> BoxRelation.INSIDE
            else -> BoxRelation.UNKNOWN
        }
        else -> unionRelations(parts)
    }
}

internal sealed interface IntervalGeometryCheck {
    data class Probe(val box: GeometryBox, val required: BoxRelation) : IntervalGeometryCheck
    data class AxisBounds(val axis: Int, val min: Double?, val max: Double?, val tolerance: Double) : IntervalGeometryCheck {
        /** Each interval encloses the attained extremum for every configuration on this path. */
        fun check(extrema: Pair<RealInterval, RealInterval>): Boolean {
            fun agrees(actual: RealInterval, expected: Double?): Boolean? {
                if (expected == null) return true
                // Match the binary64 subtraction used by the native bounds predicate. Its absolute
                // value is monotone on either side of expected, including at a rounded threshold.
                val loError = abs(actual.lower - expected)
                val hiError = abs(actual.upper - expected)
                if (maxOf(loError, hiError) <= tolerance) return true
                if (expected !in actual.lower..actual.upper && minOf(loError, hiError) > tolerance) return false
                return null
            }
            val low = agrees(extrema.first, min)
            val high = agrees(extrema.second, max)
            if (low == false || high == false) return false
            if (low == null || high == null) throw IntervalRefinement("Bounds on axis $axis overlap the contract tolerance")
            return true
        }
    }
}

/** Read the tokens before constructing geometry checks. A JSON object tree would silently
 * discard duplicate keys, changing the contract compared with the native kernel. */
internal fun intervalGeometryChecks(contract: String): List<IntervalGeometryCheck> {
    val checks = mutableListOf<IntervalGeometryCheck>()
    val reader = JsonReader(StringReader(contract)).apply { strictness = Strictness.STRICT }

    fun expect(token: JsonToken) {
        if (reader.peek() != token) unsupported("invalid geometry query: expected $token")
    }

    fun coordinates(): List<Double?> {
        expect(JsonToken.BEGIN_ARRAY)
        reader.beginArray()
        val axes = List(3) {
            if (reader.peek() == JsonToken.NULL) {
                reader.nextNull()
                null
            } else {
                expect(JsonToken.NUMBER)
                reader.nextString().toDoubleOrNull()?.takeIf { it.isFinite() && abs(it) <= coordinateLimit }
                    ?: unsupported("query coordinate out of range")
            }
        }
        expect(JsonToken.END_ARRAY)
        reader.endArray()
        return axes
    }

    fun readQuery(depth: Int) {
        if (depth > 64) unsupported("geometry query is too deeply nested")
        expect(JsonToken.BEGIN_OBJECT)
        reader.beginObject()
        val fields = mutableSetOf<String>()
        var kind: String? = null
        var low = emptyList<Double?>()
        var high = emptyList<Double?>()
        var tolerance = 0.0
        while (reader.hasNext()) {
            val key = reader.nextName()
            if (!fields.add(key)) unsupported("duplicate geometry query field $key")
            when (key) {
                "kind" -> {
                    expect(JsonToken.STRING)
                    kind = reader.nextString()
                }
                "min" -> low = coordinates()
                "max" -> high = coordinates()
                "tolerance" -> {
                    expect(JsonToken.NUMBER)
                    tolerance = reader.nextString().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
                        ?: unsupported("expected a nonnegative bounds tolerance")
                }
                "checks" -> {
                    expect(JsonToken.BEGIN_ARRAY)
                    reader.beginArray()
                    if (!reader.hasNext()) unsupported("empty compound geometry query")
                    while (reader.hasNext()) readQuery(depth + 1)
                    reader.endArray()
                }
                else -> unsupported("unknown geometry query field $key")
            }
        }
        reader.endObject()
        if (kind == "all") {
            if (fields != setOf("kind", "checks")) unsupported("invalid compound geometry query")
            return
        }
        if (kind == "bounds") {
            if (fields - "tolerance" != setOf("kind", "min", "max")) unsupported("invalid bounds fields")
            if (low.all { it == null } && high.all { it == null }) unsupported("bounds require a coordinate")
            for (axis in low.indices) {
                val lo = low[axis]
                val hi = high[axis]
                if (lo == null && hi == null) continue
                if (lo != null && hi != null && lo > hi) unsupported("reversed bounds")
                checks.add(IntervalGeometryCheck.AxisBounds(axis, lo, hi, tolerance))
            }
            return
        }
        if (fields != setOf("kind", "min", "max")) unsupported("invalid geometry box query")
        val required = when (kind) {
            "contains_box" -> BoxRelation.INSIDE
            "disjoint_box" -> BoxRelation.OUTSIDE
            else -> unsupported("expected disjoint_box, contains_box or all")
        }
        val axes = low.zip(high).map { (a, b) ->
            if (a == null || b == null || a >= b) unsupported("probe must have positive side lengths")
            RealInterval(a, b)
        }
        checks.add(IntervalGeometryCheck.Probe(GeometryBox(axes), required))
    }

    try {
        reader.use {
            readQuery(0)
            expect(JsonToken.END_DOCUMENT)
        }
    } catch (_: IOException) {
        unsupported("invalid geometry query JSON")
    }
    // Validate the entire document before any proof, including leaves following a failed check.
    return checks
}
