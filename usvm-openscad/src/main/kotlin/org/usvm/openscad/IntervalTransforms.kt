package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.math.abs

private typealias Axes = List<RealInterval>
private val zero = RealInterval(0.0, 0.0)
private val one = RealInterval(1.0, 1.0)

private fun reject(message: String): Nothing = unsupportedGeometry("Continuous geometry: $message")
private fun magnitude(x: RealInterval) = maxOf(abs(x.lower), abs(x.upper))
private fun dot(a: Axes, b: Axes) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
private fun cross(a: Axes, b: Axes) = List(3) { i ->
    val j = (i + 1) % 3
    val k = (i + 2) % 3
    a[j] * b[k] - a[k] * b[j]
}

private fun normSquared(axis: Axes): RealInterval {
    // Exclude near-zero denominators and intervals too wide for stable normalization.
    val norm = dot(axis, axis)
    if (norm.lower < 1e-12 || norm.upper > 4 * norm.lower) reject("degenerate or uncertain transform axis")
    return norm
}

private fun inverseAxisRotation(p: Axes, axis: Axes, angle: RealInterval): Axes {
    // Rodrigues' formula with the sine term negated for the inverse.
    val norm = normSquared(axis)
    val cosine = angle.cosDegrees()
    val sine = angle.sinDegrees() / norm.sqrt()
    val parallel = dot(axis, p) * (one - cosine) / norm
    val perpendicular = cross(axis, p)
    return List(3) { i -> p[i] * cosine + axis[i] * parallel - perpendicular[i] * sine }
}

internal fun inverseEuler(p: Axes, angles: Axes): Axes {
    val local = p.toMutableList()
    for (i in angles.indices.reversed()) {
        val j = (i + 1) % 3
        val k = (i + 2) % 3
        val c = angles[i].cosDegrees()
        val s = angles[i].sinDegrees()
        val x = local[j]
        val y = local[k]
        local[j] = x * c + y * s
        local[k] = y * c - x * s
    }
    return local
}

private fun inverseAffine(rows: List<Axes>, probe: GeometryBox, guard: RealInterval, limit: Double): GeometryBox {
    val shift = rows.map { it[3] }
    val travel = probe.translationMagnitude + shift.maxOf(::magnitude)
    if (travel > limit) reject("combined translation exceeds $limit model units")
    val linear = rows.map { it.take(3) }
    val cofactors = List(3) { i -> cross(linear[(i + 1) % 3], linear[(i + 2) % 3]) }
    val determinant = dot(linear[0], cofactors[0])
    if (determinant.lower <= 1e-6 && determinant.upper >= -1e-6) reject("possibly singular multmatrix")
    val inverse = List(3) { i -> List(3) { j -> cofactors[j][i] / determinant } }
    val p = List(3) { i -> probe.axes[i] + guard - shift[i] }
    fun norm(matrix: List<Axes>) = matrix.maxOf { row -> row.sumOf(::magnitude) }
    return probe.distorted(inverse.map { dot(it, p) }, maxOf(norm(linear), norm(inverse)))
        .copy(translationMagnitude = travel)
}

// Bound accumulated magnification and contraction, including nested cancelling transforms.
// The extra padding is applied in parent coordinates before pulling the box back.
private fun GeometryBox.distorted(local: Axes, factor: Double): GeometryBox {
    val total = distortion * maxOf(1.0, factor)
    if (total > 4.000001) reject("transform exceeds the accumulated scale guard")
    return copy(axes = local, distortion = total)
}

private val webColors = """
    aliceblue antiquewhite aqua aquamarine azure beige bisque black blanchedalmond blue blueviolet brown
    burlywood cadetblue chartreuse chocolate coral cornflowerblue cornsilk crimson cyan darkblue darkcyan
    darkgoldenrod darkgray darkgreen darkgrey darkkhaki darkmagenta darkolivegreen darkorange darkorchid
    darkred darksalmon darkseagreen darkslateblue darkslategray darkslategrey darkturquoise darkviolet
    deeppink deepskyblue dimgray dimgrey dodgerblue firebrick floralwhite forestgreen fuchsia gainsboro
    ghostwhite gold goldenrod gray green greenyellow grey honeydew hotpink indianred indigo ivory khaki
    lavender lavenderblush lawngreen lemonchiffon lightblue lightcoral lightcyan lightgoldenrodyellow
    lightgray lightgreen lightgrey lightpink lightsalmon lightseagreen lightskyblue lightslategray
    lightslategrey lightsteelblue lightyellow lime limegreen linen magenta maroon mediumaquamarine mediumblue
    mediumorchid mediumpurple mediumseagreen mediumslateblue mediumspringgreen mediumturquoise mediumvioletred
    midnightblue mintcream mistyrose moccasin navajowhite navy oldlace olive olivedrab orange orangered orchid
    palegoldenrod palegreen paleturquoise palevioletred papayawhip peachpuff peru pink plum powderblue purple
    rebeccapurple red rosybrown royalblue saddlebrown salmon sandybrown seagreen seashell sienna silver skyblue
    slateblue slategray slategrey snow springgreen steelblue tan teal thistle tomato turquoise violet wheat
    white whitesmoke yellow yellowgreen transparent
""".trim().split(Regex("\\s+")).toSet()
private val hexColor = Regex("#(?:[a-fA-F0-9]{3,4}|[a-fA-F0-9]{6}|[a-fA-F0-9]{8})")

/** Pull a spatial probe back through a transform. The axis-aligned hull can lose precision,
 * but a uniform classification of the hull still applies to every actual preimage. */
internal fun inverseTransform(
    name: String, labels: List<*>, values: List<*>, probe: GeometryBox,
    limit: Double, slack: Double, real: (Any?) -> RealInterval,
): GeometryBox {
    fun vector(value: Any?, z: RealInterval): Axes {
        if (value !is List<*> || value.size !in 2..3) reject("expected a two- or three-vector")
        return if (value.size == 2) value.map(real) + z else value.map(real)
    }
    fun argument(key: String) = geometryArguments(labels, values, listOf(key))[key]
    val guard = RealInterval(-4 * slack, 4 * slack)
    val p = probe.axes.map { it + guard }
    return when (name) {
        "rotate" -> {
            val args = geometryArguments(labels, values, listOf("a", "v"))
            val angle = args["a"]
            val local = when {
                "v" in args -> inverseAxisRotation(p, vector(args["v"], zero), real(angle))
                angle is List<*> && angle.size <= 3 -> inverseEuler(p, angle.map(real))
                else -> inverseEuler(p, listOf(zero, zero, real(angle)))
            }
            probe.copy(axes = local)
        }
        "mirror" -> {
            val normal = vector(argument("v"), zero)
            val factor = (one + one) / normSquared(normal)
            // Form the coefficients first so reflecting a wide box twice does not triple its width.
            probe.copy(axes = List(3) { i ->
                dot(List(3) { j -> (if (i == j) one else zero) - factor * normal[i] * normal[j] }, p)
            })
        }
        "scale" -> {
            val value = argument("v")
            val scales = if (value is List<*>) vector(value, one) else List(3) { real(value) }
            if (scales.any { it.lower < 0.25 && it.upper > -0.25 }) reject("scale may vanish or be too small")
            val factor = scales.maxOf { maxOf(magnitude(it), magnitude(one / it)) }
            probe.distorted(List(3) { i -> p[i] / scales[i] }, factor)
        }
        "multmatrix" -> {
            val matrix = argument("m")
            if (matrix !is List<*> || matrix.size !in 3..4) reject("expected a 3x4 or 4x4 matrix")
            val rows = matrix.map { row ->
                if (row !is List<*> || row.size != 4) reject("expected four columns")
                row.map(real)
            }
            if (rows.size == 4 && rows[3] != listOf(zero, zero, zero, one)) reject("expected an affine matrix")
            inverseAffine(rows.take(3), probe, guard, limit)
        }
        "color" -> {
            val args = geometryArguments(labels, values, listOf("c", "alpha"))
            fun channel(value: Any?) {
                val span = real(value)
                if (span.lower < 0.0 || span.upper > 1.0) reject("invalid color channel")
            }
            when (val color = args["c"]) {
                is String -> if (color.lowercase() !in webColors && !hexColor.matches(color)) reject("unknown color")
                is List<*> -> if (color.size in 3..4) color.forEach(::channel) else reject("expected RGB or RGBA")
                else -> reject("invalid color")
            }
            if ("alpha" in args) channel(args["alpha"])
            probe
        }
        else -> reject("unsupported transform $name")
    }
}
