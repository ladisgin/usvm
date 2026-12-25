package org.usvm.openscad

import org.usvm.approximation.RealInterval

internal typealias VolumeAxes = List<RealInterval>

internal fun rejectVolume(detail: String): Nothing = unsupportedGeometry("Ideal volume: $detail")

private fun number(value: Any?): RealInterval {
    val span = intervalBoundsOrNull(value) ?: (value as? Number)?.toDouble()?.takeIf { it.isFinite() }
        ?.let { RealInterval(it, it) } ?: rejectVolume("expected a finite number")
    if (span.lower < -4096 || span.upper > 4096) rejectVolume("coordinate out of range")
    return span
}

private val zero = RealInterval(0.0, 0.0)
private val one = RealInterval(1.0, 1.0)
private val half = RealInterval(.5, .5)

internal class VolumeMap(
    val forward: (VolumeAxes) -> VolumeAxes,
    val inverse: ((VolumeAxes) -> VolumeAxes)?,
    val translationZ: AffineValue? = null,
    val prismInverse: ((IdealPrismFrame) -> IdealPrismFrame?)? = null,
    val planarAngle: RealInterval? = null,
    val placeColumn: ((RegularColumn) -> RegularColumn?)? = null,
    private val translation: List<*>? = null,
) {
    // Only pure translations carry the original arguments. Never
    // identify two transforms by equality of their interval images.
    val zeroTranslation: Boolean get() = translation?.all { number(it).let { x ->
        x.lower == 0.0 && x.upper == 0.0
    } } == true

    fun sameTranslation(other: VolumeMap): Boolean {
        val a = translation ?: return false
        val b = other.translation ?: return false
        return (0..2).all { i ->
            val left = a.getOrElse(i) { 0 }
            val right = b.getOrElse(i) { 0 }
            val span = number(left)
            val motion = (left as? AffineValue)?.motion
            span.lower == span.upper && span == number(right) ||
                motion != null && motion == (right as? AffineValue)?.motion
        }
    }
}

// The determinant is the product of the pivots. Each pivot must
// stay away from zero throughout the input box.
private fun upperTriangular(m: List<VolumeAxes>): VolumeMap {
    if ((0..2).any { i -> m[i][i].lower <= 0 && m[i][i].upper >= 0 })
        rejectVolume("possibly singular transform")
    return VolumeMap({ p ->
        List(3) { i ->
            var value = m[i][i] * p[i] + m[i][3]
            for (j in i + 1..2) value += m[i][j] * p[j]
            value
        }
    }, { p ->
        // Subtract each contribution in source coordinates. The Z
        // translation and scale must be undone before solving for Y.
        val q = p.toMutableList()
        for (i in 2 downTo 0) {
            var value = p[i] - m[i][3]
            for (j in i + 1..2) value -= m[i][j] * q[j]
            q[i] = value / m[i][i]
        }
        q
    })
}

// Test the components themselves: a tiny nonzero vector can also
// have a squared norm whose lower bound rounds to zero.
internal fun hasZeroMirrorNormal(node: BoundsNode): Boolean {
    val v = geometryArguments(node.labels, node.values, listOf("v"))["v"] as? List<*> ?: return false
    return v.size in 2..3 && v.all { number(it).let { x -> x.lower == 0.0 && x.upper == 0.0 } }
}

/** Enclose both a transformed bounding box and the preimage of a probe.
 * A forward image of an inner box generally is NOT an inner box. */
internal fun volumeMap(node: BoundsNode, dim: Int): VolumeMap {
    fun vector(v: Any?, z: RealInterval): VolumeAxes {
        if (v !is List<*> || v.size !in 2..3) rejectVolume("expected a vector")
        return if (v.size == 2) v.map(::number) + z else v.map(::number)
    }
    fun diagonal(
        scale: VolumeAxes, shift: VolumeAxes, translationZ: AffineValue? = null, rawShift: List<*>? = null,
    ): VolumeMap {
        if (scale.take(dim).any { it.lower <= 0 && it.upper >= 0 }) rejectVolume("possibly singular transform")
        return VolumeMap(
            { p -> List(dim) { p[it] * scale[it] + shift[it] } },
            { p -> List(dim) { (p[it] - shift[it]) / scale[it] } },
            translationZ, { it.inverse(scale, shift, rawShift) },
            placeColumn = if (rawShift != null && dim == 3) ({ it.translate(shift) }) else null,
            translation = rawShift,
        )
    }
    fun arg(key: String) = geometryArguments(node.labels, node.values, listOf(key))[key]
    return when (node.operator) {
        "translate" -> {
            val raw = arg("v")
            val shift = vector(raw, zero)
            val dz = if (shift[2] == zero) unchangedZ else AffineValue.of((raw as? List<*>)?.getOrNull(2))
            diagonal(List(3) { one }, shift, dz, raw as? List<*>)
        }
        "mirror" -> idealVolumeMirror(node, dim, ::number)
        "scale" -> {
            val v = arg("v")
            val scale = if (v is List<*>) vector(v, one) else List(3) { number(v) }
            // A collapsed image can be excluded away from its supporting
            // plane. Its extent alone proves neither material nor emptiness.
            if (scale.take(dim).any { it.lower == 0.0 && it.upper == 0.0 })
                return VolumeMap({ p -> List(dim) { p[it] * scale[it] } }, null)
            diagonal(scale, List(3) { zero })
        }
        "multmatrix" -> {
            val rows = arg("m") as? List<*> ?: rejectVolume("expected matrix")
            if (rows.size !in 3..4) rejectVolume("expected affine matrix")
            val m = rows.map { row ->
                if (row !is List<*> || row.size != 4) rejectVolume("expected four columns")
                row.map(::number)
            }
            val affine = m.size == 3 || m.last() == listOf(zero, zero, zero, one)
            if (affine && (0..2).all { i -> (0..2).all { j -> i == j || m[i][j] == zero } })
                diagonal(List(3) { m[it][it] }, List(3) { m[it][3] })
            else if (affine && dim == 3 && m[1][0] == zero && m[2][0] == zero && m[2][1] == zero)
                upperTriangular(m)
            else if (affine && dim == 3) idealVolumeAffine(m)
            else if (dim == 3) rejectVolume("expected affine transform")
            else rejectVolume("expected diagonal affine transform")
        }
        "rotate" -> {
            val args = geometryArguments(node.labels, node.values, listOf("a", "v"))
            val a = args["a"]
            val v = args["v"]
            val angles = when {
                v != null -> {
                    if (dim != 3 || v !is List<*> || v.size != 3) rejectVolume("expected a 3D rotation axis")
                    val axis = v.map(::number)
                    val i = axis.indices.singleOrNull { axis[it].lower != 0.0 || axis[it].upper != 0.0 }
                        ?: rejectVolume("expected a coordinate axis")
                    val d = axis[i]
                    if (d.lower != d.upper || d.lower * d.lower < java.lang.Double.MIN_NORMAL)
                        rejectVolume("expected a fixed nonzero rotation axis")
                    val angle = if (d.lower < 0) -number(a) else number(a)
                    List(3) { if (it == i) angle else zero }
                }
                a is List<*> -> vector(a, zero)
                else -> listOf(zero, zero, number(a))
            }
            if (dim == 2 && angles.take(2).any { it != zero }) rejectVolume("expected planar rotation")
            fun padded(p: VolumeAxes) = if (dim == 2) p + zero else p
            VolumeMap({ p ->
                val q = padded(p).toMutableList()
                for (i in angles.indices) {
                    val j = (i + 1) % 3
                    val k = (i + 2) % 3
                    val x = q[j]
                    val y = q[k]
                    val c = angles[i].cosDegrees()
                    val s = angles[i].sinDegrees()
                    q[j] = x * c - y * s
                    q[k] = x * s + y * c
                }
                q.take(dim)
            }, { p -> inverseEuler(padded(p), angles).take(dim) },
                if (angles[0] == zero && angles[1] == zero) unchangedZ else null,
                prismInverse = { it.unrotate(angles) },
                planarAngle = angles[2].takeIf { dim == 3 && angles[0] == zero && angles[1] == zero })
        }
        else -> rejectVolume("unsupported transform")
    }
}

// A terminal answer for the original positive-volume probe, never
// a neighbourhood certificate for a face or an intermediate CSG node.
internal fun interface IdealProbeContact {
    fun check(query: IntervalGeometryCheck.Probe, hints: IdealCapHints): Boolean?
}

internal class VolumePrimitive(
    val outer: VolumeAxes,
    val operand: RoundOperand? = null,
    val movingCube: ((VolumeAxes, IdealProbeZ) -> BoxRelation)? = null,
    val axis: Pair<RealInterval, RealInterval>? = null,
    val movingCap: ((VolumeAxes, IdealCapProbe, Boolean) -> BoxRelation)? = null,
    val contact: IdealProbeContact? = null,
    val prism: IdealPrismMotion? = null,
    val facet: IdealFacetMotion? = null,
    val rectangle: ((IdealPrismFrame, Boolean) -> BoxRelation)? = null,
    val column: RegularColumn? = null,
    val deferredSeed: Boolean = false,
    val classify: (VolumeAxes) -> BoxRelation,
)

// In a regular n-gon the normals bisect consecutive vertex angles, starting
// at 180/n degrees. Enclose even constant angles and the apothem outwards.
// Cache only the directions, never a model's radius or its probe.
internal class RegularSection(val n: Int) {
    private val step = RealInterval(180.0, 180.0) / number(n)
    private val scale = step.cosDegrees()
    private val normals = List(n) { i ->
        val angle = step * number(2 * i + 1)
        angle.cosDegrees() to angle.sinDegrees()
    }
    // For even n a sphere has n/2 latitude rings at half-step offsets.
    private val latitudes by lazy {
        List(n / 2 - 1) { i ->
            val angle = step * number(2 * (i + 1))
            angle.sinDegrees() to scale * angle.cosDegrees()
        }
    }

    fun classify(p: VolumeAxes, radius: RealInterval, charge: () -> Unit): BoxRelation {
        val support = radius * scale
        var contained = true
        for ((x, y) in normals) {
            charge()
            val projection = p[0] * x + p[1] * y
            if (projection.lower > support.upper) return BoxRelation.OUTSIDE
            if (projection.upper >= support.lower) contained = false
        }
        return if (contained) BoxRelation.INSIDE else BoxRelation.UNKNOWN
    }

    /** Nonnegative distances in the sphere's own frame. Ring i lies at
     * colatitude (2i+1)pi/n. Adjacent rings share a supporting plane per
     * longitude with coefficients sin(theta), cos(pi/n)*cos(theta).
     * The greatest XY projection is common to all latitudes. */
    fun sphere(p: VolumeAxes, radius: RealInterval, charge: () -> Unit): BoxRelation {
        val cap = radius * scale
        charge()
        if (p[2].lower > cap.upper) return BoxRelation.OUTSIDE
        var contained = p[2].upper < cap.lower
        var low = 0.0
        var high = 0.0
        for ((x, y) in normals) {
            charge()
            val projection = p[0] * x + p[1] * y
            low = maxOf(low, projection.lower)
            high = maxOf(high, projection.upper)
        }
        val radial = RealInterval(low, high)
        val support = cap * scale
        for ((xy, z) in latitudes) {
            charge()
            val projection = radial * xy + p[2] * z
            if (projection.lower > support.upper) return BoxRelation.OUTSIDE
            if (projection.upper >= support.lower) contained = false
        }
        return if (contained) BoxRelation.INSIDE else BoxRelation.UNKNOWN
    }
}

private val sections = Array(257) { n -> lazy { RegularSection(n) } }

/** Null means a definitely empty 3D primitive. Unsupported arguments must
 * not take this path: an undefined dimension can activate a default. */
internal fun volumePrimitive(node: BoundsNode, chargeFacet: (() -> Unit)? = null): VolumePrimitive? {
    if (node.children.isNotEmpty()) rejectVolume("unexpected primitive children")
    fun args(vararg names: String, extra: Set<String> = emptySet()) =
        geometryArguments(node.labels, node.values, names.toList(), extra)
    fun span(size: RealInterval, centered: Boolean): Pair<RealInterval, RealInterval> {
        if (size.lower <= 0) rejectVolume("possibly nonpositive dimension")
        return if (centered) -(size * half) to size * half else zero to size
    }
    fun Map<String, Any?>.centered() = getOrDefault("center", false) as? Boolean
        ?: rejectVolume("expected Boolean center")
    if (node.operator == "cube") {
        val a = args("size", "center")
        val size = a.getOrDefault("size", 1)
        val axes = if (size is List<*>) size else List(3) { size }
        if (axes.size != 3) rejectVolume("expected three dimensions")
        val sizes = axes.map(::number)
        val centered = a.centered()
        if (sizes.any { it.upper <= 0.0 }) return null
        val spans = sizes.map { span(it, centered) }
        val stock = if (chargeFacet != null) RoundStock(spans.map { it.first }, spans.map { it.second }) else null
        val height = axes[2] as? AffineValue
        fun relation(p: VolumeAxes, z: IdealProbeZ?): BoxRelation = intersectRelations(
            spans.mapIndexed { i, (lo, hi) ->
                val local = slab(p[i], lo, hi, 0.0)
                if (i == 2 && local == BoxRelation.UNKNOWN && z != null && height != null)
                    z.relation(height, centered) else local
            }
        )
        val moving = if (height == null) null else ::relation
        val contact = IdealBoxContact(sizes, centered, axes)
        val outer = spans.map { RealInterval(it.first.lower, it.second.upper) }
        return VolumePrimitive(outer, stock, moving, contact = contact) { p -> relation(p, null) }
    }

    val sphere = node.operator == "sphere"
    val fragments = setOf("\$fn", "\$fa", "\$fs")
    // cylinder(d=..., height): both legacy positional counting and
    // skipping named slots assign the only positional argument to h.
    // Keep rejecting ambiguous overrides and multiple mixed positions.
    val labels = node.labels
    val a = if (sphere) args("r", extra = fragments + "d")
        else geometryArguments(
            if ("h" !in labels && labels.indexOf(null) > 0 && labels.count { it == null } == 1)
                labels.map { it ?: "h" } else labels,
            node.values, listOf("h", "r1", "r2", "center"), fragments + setOf("r", "d", "d1", "d2"),
        )
    // Library wrappers pass undef for unused radius alternatives.
    val radii = a.filterValues { it != null }.keys.intersect(setOf("r", "d", "r1", "r2", "d1", "d2"))
    val ends = when (radii) {
        emptySet<String>() -> if (a.keys.any { it in setOf("r", "d", "r1", "r2", "d1", "d2") })
            rejectVolume("undefined radii") else listOf(one)
        setOf("r") -> listOf(number(a["r"]))
        setOf("d") -> listOf(number(a["d"]) * half)
        setOf("r1", "r2") -> listOf(number(a["r1"]), number(a["r2"]))
        setOf("d1", "d2") -> listOf(number(a["d1"]) * half, number(a["d2"]) * half)
        else -> rejectVolume("ambiguous or incomplete radii")
    }
    val minRadius = ends.minOf { it.lower }
    val maxRadius = ends.maxOf { it.upper }
    for (key in fragments) if (key in a) {
        val setting = (a[key] as? Number)?.toDouble() ?: rejectVolume("variable fragment count")
        if (!setting.isFinite() || setting < 0 || setting > 1e6) rejectVolume("invalid fragment settings")
    }
    // Raw IR may leave a parent's fragment count implicit on the child.
    // Only an explicit zero selects automatic resolution unambiguously.
    val fn = (a["\$fn"] as? Number)?.toDouble()
    val height = if (sphere) null else number(a.getOrDefault("h", 1))
    val centered = a.centered()
    if (ends.any { it.upper < 0.0 } || maxRadius <= 0.0 || height != null && height.upper <= 0.0) return null
    if (minRadius < 0.0 || ends.none { it.lower > 0.0 }) rejectVolume("possibly degenerate radius")
    // An n-gon encloses the disk r*cos(pi/n). Automatic resolution uses
    // at least 5 sides above the tiny-radius cutoff. On a sphere the two
    // rings nearest the equator already enclose a conservative central ball.
    val factor = when {
        sphere -> 0.25
        fn != null && (fn == 0.0 || fn >= 5.0) && ends.any { it.lower >= 0.001 } -> 0.8
        else -> 0.5
    }
    val inner = number(minRadius) * number(factor)
    val outer = number(maxRadius)
    val radial = RealInterval(-maxRadius, maxRadius)
    val z = height?.let { span(it, centered) }
    // Only a fixed, explicit fragment count identifies the supporting planes.
    // Below the tiny-radius cutoff OpenSCAD may use a triangle regardless of fn.
    val sides = if (ends.size == 1 && minRadius >= .001 && fn != null &&
        fn in 3.0..256.0 && fn == Math.rint(fn)) fn.toInt() else null
    val section = if (chargeFacet != null && sides != null) sections[sides] else null
    val kernel = if (section != null && requireNotNull(fn).toInt() % 2 == 0) {
        val halfHeight = height?.times(half)
        val centre = listOf(zero, zero, if (centered) zero else halfHeight ?: zero)
        RoundKernel(centre, ends.single(), halfHeight, section, (a["r"] as? AffineValue)?.input)
    } else null
    val bounds = listOf(radial, radial, z?.let { RealInterval(it.first.lower, it.second.upper) } ?: radial)
    fun relation(p: VolumeAxes, axial: BoxRelation): BoxRelation {
        val squared = p.take(if (sphere) 3 else 2).fold(zero) { total, x -> total + x * x }
        return if (axial == BoxRelation.OUTSIDE || squared.lower > (outer * outer).upper) BoxRelation.OUTSIDE
        else if (axial != BoxRelation.INSIDE) BoxRelation.UNKNOWN
        else {
            // A cone may have zero radius at either end. Only interpolate
            // inside both cap planes, in bottom-to-top order even for named arguments.
            val inscribed = if (ends.size != 2) inner.lower else {
                val t = (p[2] - requireNotNull(z).first) / requireNotNull(height)
                val radius = (one - t) * ends[0] + t * ends[1]
                maxOf(inner.lower, (radius * number(factor)).lower)
            }
            if (inscribed > 0.0 && squared.upper < (number(inscribed) * number(inscribed)).lower)
                BoxRelation.INSIDE
            else if (sphere || section == null) BoxRelation.UNKNOWN
            else section.value.classify(p, ends.single(), requireNotNull(chargeFacet))
        }
    }
    val cap = if (chargeFacet != null && !sphere && ends.size == 1 && a["h"] is AffineValue)
        IdealCylinderHeight.of(a["h"], centered) else null
    val moving = cap?.let {
        { p: VolumeAxes, probe: IdealCapProbe, _: Boolean -> probe.classify(it) { axial -> relation(p, axial) } }
    }
    val facet = if (section != null && height != null && height.lower > minGuardedCylinderHeight &&
        requireNotNull(fn).toInt() % 4 == 0 && (radii == setOf("r") || radii == setOf("d"))) {
        val raw = a[radii.single()]
        IdealFacetMotion(fn.toInt(), number(raw), "d" in radii, (raw as? AffineValue)?.motion,
            requireNotNull(z).first, z.second, requireNotNull(chargeFacet))
    } else null
    val column = if (sides != null && height != null && height.lower > minGuardedCylinderHeight &&
        height.lower == height.upper && (radii == setOf("r") || radii == setOf("d"))) {
        RegularColumn(sides, ends.single(), number(a[radii.single()]), "d" in radii, height.lower, centered)
    } else null
    return VolumePrimitive(bounds, kernel, axis = z, movingCap = moving, facet = facet, column = column) { p ->
        relation(p, if (z == null) BoxRelation.INSIDE else slab(p[2], z.first, z.second, 0.0))
    }
}
