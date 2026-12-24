package org.usvm.openscad

import io.ksmt.KContext
import io.ksmt.expr.KExpr
import io.ksmt.solver.mathsat.KMathSatTrig
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KRealSort
import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import java.math.BigInteger

// Import the binary64 value itself, including subnormals, without a
// round trip through the shortest printable decimal.
internal fun KContext.idealSmtNumber(value: Double): KExpr<KRealSort> {
    val exact = BigDecimal(value)
    val numerator = exact.unscaledValue()
    val denominator = BigInteger.TEN.pow(exact.scale())
    val common = numerator.gcd(denominator)
    return mkRealNum(mkIntNum(numerator / common), mkIntNum(denominator / common))
}

private fun BoundsNode.smtArguments(vararg names: String): Map<String, Any?>? {
    if (labels.size != values.size || labels.any { it != null && it !is String }) return null
    return try {
        geometryArguments(labels, values, names.toList())
    } catch (_: UnsupportedOperationException) {
        null
    }
}

internal typealias IdealWave = (sine: Boolean, degrees: KExpr<KRealSort>) -> KExpr<KRealSort>?

private fun KContext.scalarStep(x: KExpr<KRealSort>, op: String, value: Double): KExpr<KRealSort> {
    val k = idealSmtNumber(value)
    return when (op) {
        "+" -> x + k
        "-" -> x - k
        "reverseMinus" -> k - x
        "*" -> x * k
        "/" -> x / k
        else -> error("Unknown scalar transformation")
    }
}

private fun KContext.recordedTerm(
    origin: IdealTrigOrigin, input: RealInput, variable: KExpr<KRealSort>, trig: IdealWave?, wavesOnly: Boolean,
): KExpr<KRealSort>? {
    return when (origin) {
        is IdealTrigOrigin.Motion -> {
            if (wavesOnly || origin.value.input != input) return null
            origin.value.fold(variable, this::scalarStep)
        }
        is IdealTrigOrigin.Wave -> {
            if (trig == null || origin.angle.input != input) return null
            val degrees = origin.angle.fold(variable, this::scalarStep)
            trig(origin.sine, degrees)
        }
        is IdealTrigOrigin.Transform ->
            scalarStep(recordedTerm(origin.source, input, variable, trig, wavesOnly) ?: return null, origin.op, origin.k)
        is IdealTrigOrigin.Sum -> {
            val left = recordedTerm(origin.left, input, variable, trig, wavesOnly) ?: return null
            val right = recordedTerm(origin.right, input, variable, trig, wavesOnly) ?: return null
            if (origin.subtract) left - right else left + right
        }
    }
}

internal fun idealSmtViolation(
    ctx: KContext, variable: KExpr<KRealSort>, name: String, domain: RealInterval,
    roots: List<BoundsNode>, contract: IdealSpatialContract, trig: KMathSatTrig,
): KExpr<KBoolSort>? = idealSmtViolation(ctx, variable, name, domain, roots, contract) { sine, degrees ->
    if (sine) trig.sinDegrees(degrees) else trig.cosDegrees(degrees)
}

private typealias RealTerm = KExpr<KRealSort>
private typealias Predicate = KExpr<KBoolSort>

// Bounds of the actual real formula, never of the rounded SCAD evaluation.
// No pruning on a coordinate whose exact enclosure is unavailable.
private data class SmtRange(val lo: BigDecimal, val hi: BigDecimal = lo) {
    operator fun plus(b: SmtRange) = SmtRange(lo + b.lo, hi + b.hi)
    operator fun minus(b: SmtRange) = SmtRange(lo - b.hi, hi - b.lo)
    fun half() = SmtRange(lo * HALF, hi * HALF)

    companion object {
        private val HALF = BigDecimal("0.5")
    }
}

private class SmtCoordinate(val term: RealTerm, val range: SmtRange?)
private class SmtFace(val axis: Int, val lower: Boolean, val at: SmtCoordinate)

private sealed interface SmtShape
private class SmtBox(val faces: List<SmtFace>) : SmtShape
private class SmtGroup(val op: String, val parts: List<SmtShape>) : SmtShape

private typealias Region = List<SmtFace>
private typealias Regions = List<Region>
private val wholeProbe: Regions = listOf(emptyList())

// A region is an intersection of axis-aligned half-spaces within the probe.
// A shape is a bounded disjunction of regions. Complementing a single box
// gives at most 2*dim half-spaces. Never keep a truncated disjunction.
private class RegionCompiler(private val probe: List<SmtRange>) {
    private var work = 8192

    private fun leaf(box: SmtBox, invert: Boolean): Regions {
        val active = mutableListOf<SmtFace>()
        for (face in box.faces) {
            val bounds = face.at.range
            if (bounds != null) {
                val p = probe[face.axis]
                if (if (face.lower) bounds.lo >= p.hi else bounds.hi <= p.lo) {
                    return if (invert) wholeProbe else emptyList()
                }
                if (if (face.lower) bounds.hi <= p.lo else bounds.lo >= p.hi) continue
            }
            active.add(face)
        }
        if (!invert) return listOf(active)
        return active.map { listOf(SmtFace(it.axis, !it.lower, it.at)) }
    }

    private fun combine(a: Regions, b: Regions, intersect: Boolean): Regions? {
        if (a.isEmpty() || b.isEmpty()) return when {
            intersect -> emptyList()
            a.isEmpty() -> b
            else -> a
        }
        if (a == wholeProbe) return if (intersect) b else wholeProbe
        if (b == wholeProbe) return if (intersect) a else wholeProbe
        if (intersect) {
            if (a.size * b.size > 512) return null
            work -= a.sumOf { it.size } * b.size + b.sumOf { it.size } * a.size
            if (work < 0) return null
            return a.flatMap { left -> b.map { right -> left + right } }
        }
        if (a.size + b.size > 512) return null
        return a + b
    }

    fun compile(shape: SmtShape, invert: Boolean): Regions? {
        if (shape is SmtBox) return leaf(shape, invert)
        shape as SmtGroup
        // A difference is the intersection of its first operand and the
        // complements of the cutters. Push negation to leaves by De Morgan.
        val intersect = (shape.op != "union") != invert
        var result = if (intersect) wholeProbe else emptyList()
        for ((i, part) in shape.parts.withIndex()) {
            if (if (intersect) result.isEmpty() else result == wholeProbe) break
            val negative = invert != (shape.op == "difference" && i > 0)
            val child = compile(part, negative) ?: return null
            result = combine(result, child, intersect) ?: return null
        }
        return result
    }
}

/**
 * For every axis the greatest lower face must be strictly below the least
 * upper face. This eliminates the spatial coordinates without introducing
 * SMT variables, including for a gap between several union operands.
 * Half-open cells ignore boundary-only differences of regularized solids.
 */
private fun KContext.hasInterior(regions: Regions, probe: List<RealInterval>): Predicate? {
    var remaining = 2048
    val alternatives = regions.map { region ->
        val terms = mutableListOf<Predicate>()
        for ((i, axis) in probe.withIndex()) {
            val low = region.filter { it.axis == i && it.lower }
            val high = region.filter { it.axis == i && !it.lower }
            remaining -= low.size + high.size + low.size * high.size
            if (remaining < 0) return null
            val left = idealSmtNumber(axis.lower)
            val right = idealSmtNumber(axis.upper)
            for (l in low) {
                terms.add(l.at.term lt right)
                for (h in high) terms.add(l.at.term lt h.at.term)
            }
            for (h in high) terms.add(left lt h.at.term)
        }
        mkAnd(terms)
    }
    return mkOr(alternatives)
}

// Keep the compact single-box formula, including for transformed waves.
private fun KContext.singleBox(box: SmtBox, probe: List<RealInterval>, kind: String): Predicate {
    val terms = probe.mapIndexed { i, axis ->
        val lo = box.faces[2 * i].at.term
        val hi = box.faces[2 * i + 1].at.term
        val left = idealSmtNumber(axis.lower)
        val right = idealSmtNumber(axis.upper)
        // A positive binary64 length can be zero in the real formula
        // when the original sequence of rounding steps is omitted.
        when (kind) {
            "disjoint_box" -> (lo lt right) and (left lt hi) and (lo lt hi)
            "intersects_box" -> (hi le left) or (right le lo) or (hi le lo)
            else -> (left lt lo) or (hi lt right)
        }
    }
    return if (kind == "disjoint_box") mkAnd(terms) else mkOr(terms)
}

/**
 * Look for a violating placement of a rectangular CSG tree over the reals.
 * The caller bounds the input. Real operations omit SCAD's intermediate
 * rounding, so every candidate needs re-execution and UNSAT does not
 * certify any binary64 input.
 */
internal fun idealSmtViolation(
    ctx: KContext, variable: RealTerm, name: String, domain: RealInterval,
    roots: List<BoundsNode>, contract: IdealSpatialContract, wavesOnly: Boolean = false,
    allowConstant: Boolean = false, onMissingExpression: () -> Unit = {}, trig: IdealWave? = null,
): Predicate? = with(ctx) {
    val dim = contract.dimension
    val probe = contract.probe?.box?.axes ?: return null
    if (dim !in 2..3 || probe.size != dim || probe.any { it.lower >= it.upper }) return null
    if (contract.kind !in setOf("disjoint_box", "intersects_box", "contains_box")) return null
    val input = RealInput(name, domain)
    var dependsOnInput = false

    fun encodeScalar(value: Any?): SmtCoordinate? {
        if (value is Number) return value.toDouble().takeIf { it.isFinite() }?.let {
            SmtCoordinate(idealSmtNumber(it), SmtRange(BigDecimal(it)))
        }
        if (value !is AffineValue) return null
        // A parameter in radians cannot also stand for a length or offset in degrees.
        if (wavesOnly && value.origin !is IdealTrigOrigin) return null
        // Intervals without provenance cannot be turned back into a function
        // by using their midpoint or by dropping accumulated error terms.
        val expression = when {
            value.input == input -> SmtCoordinate(variable, SmtRange(BigDecimal(domain.lower), BigDecimal(domain.upper)))
            value.origin == ScalarOrigin.Square(input) -> SmtCoordinate(variable * variable, null)
            value.origin is IdealTrigOrigin -> SmtCoordinate(
                recordedTerm(value.origin, input, variable, trig, wavesOnly) ?: return null, null)
            value.roundedOnce || value.error.signum() == 0 -> {
                val slope = value.coefficients[input]?.takeIf { value.coefficients.size == 1 } ?: return null
                fun exactDouble(n: BigDecimal) =
                    n.toDouble().takeIf { it.isFinite() && BigDecimal(it).compareTo(n) == 0 }
                val a = exactDouble(slope)?.takeIf { it != 0.0 } ?: return null
                val b = exactDouble(value.offset) ?: return null
                val from = BigDecimal(domain.lower) * slope + value.offset
                val to = BigDecimal(domain.upper) * slope + value.offset
                SmtCoordinate(idealSmtNumber(a) * variable + idealSmtNumber(b), SmtRange(minOf(from, to), maxOf(from, to)))
            }
            value.motion?.input == input -> SmtCoordinate(value.motion.fold(variable, ctx::scalarStep), null)
            else -> return null
        }
        dependsOnInput = true
        return expression
    }

    // Only a lost scalar expression can benefit from another execution
    // with tracking. Structural and expansion failures need no such pass.
    fun scalar(value: Any?): SmtCoordinate? = encodeScalar(value).also {
        if (it == null && (value is RealInterval || value is AffineValue)) onMissingExpression()
    }

    var nodes = 4096
    fun parse(body: BoundsNode, shift: List<SmtCoordinate>, depth: Int): SmtShape? {
        if (depth > 48 || --nodes < 0) return null
        if (body.operator in setOf("union", "intersection", "difference", "translate")) {
            if (body.children.isEmpty() || body.children.size > nodes) return null
            val moved = if (body.operator == "translate") {
                val raw = body.smtArguments("v")?.get("v") as? List<*> ?: return null
                if (raw.size !in 2..3) return null
                if (dim == 2 && raw.size == 3 && (raw[2] as? Number)?.toDouble() != 0.0) return null
                shift.mapIndexed { i, base ->
                    if (i >= raw.size) return@mapIndexed base
                    val delta = scalar(raw[i]) ?: return null
                    val range = if (base.range != null && delta.range != null) base.range + delta.range else null
                    SmtCoordinate(base.term + delta.term, range)
                }
            } else {
                if (body.labels.isNotEmpty() || body.values.isNotEmpty()) return null
                shift
            }
            val parts = body.children.map { parse(it, moved, depth + 1) ?: return null }
            return parts.singleOrNull() ?: SmtGroup(if (body.operator == "translate") "union" else body.operator, parts)
        }
        if (body.children.isNotEmpty() || body.operator != (if (dim == 2) "square" else "cube")) return null
        val args = body.smtArguments("size", "center") ?: return null
        val centered = args.getOrDefault("center", false) as? Boolean ?: return null
        val raw = args.getOrDefault("size", 1)
        val sizes = if (raw is List<*>) raw else List(dim) { raw }
        if (sizes.size != dim) return null
        val faces = mutableListOf<SmtFace>()
        for (i in sizes.indices) {
            val size = sizes[i]
            val minimum = (size as? Number)?.toDouble() ?: intervalBoundsOrNull(size)?.lower ?: return null
            if (minimum <= 0.0) return null
            val length = scalar(size) ?: return null
            val extent = if (centered) length.term * mkRealNum(1, 2) else length.term
            val span = if (centered) length.range?.half() else length.range
            val base = shift[i]
            val lower = if (base.range != null && span != null) base.range - span else null
            val upper = if (base.range != null && span != null) base.range + span else null
            faces.add(SmtFace(i, true, if (centered) SmtCoordinate(base.term - extent, lower) else base))
            faces.add(SmtFace(i, false, SmtCoordinate(base.term + extent, upper)))
        }
        return SmtBox(faces)
    }

    if (roots.isEmpty() || roots.size > nodes) return null
    val origin = List(dim) { SmtCoordinate(mkRealNum(0), SmtRange(BigDecimal.ZERO)) }
    val parts = roots.map { parse(it, origin, 0) ?: return null }
    if (!dependsOnInput && !allowConstant) return null
    val shape = parts.singleOrNull() ?: SmtGroup("union", parts)
    if (shape is SmtBox) return singleBox(shape, probe, contract.kind)
    val compiler = RegionCompiler(probe.map { SmtRange(BigDecimal(it.lower), BigDecimal(it.upper)) })
    val regions = compiler.compile(shape, contract.kind == "contains_box") ?: return null
    val occupied = hasInterior(regions, probe) ?: return null
    if (contract.kind == "intersects_box") mkNot(occupied) else occupied
}
