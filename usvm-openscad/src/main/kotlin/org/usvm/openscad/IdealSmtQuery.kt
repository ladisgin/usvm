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

private fun KContext.trigTerm(
    origin: IdealTrigOrigin, input: RealInput, variable: KExpr<KRealSort>, trig: IdealWave,
): KExpr<KRealSort>? {
    fun step(x: KExpr<KRealSort>, op: String, value: Double): KExpr<KRealSort> {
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
    return when (origin) {
        is IdealTrigOrigin.Wave -> {
            if (origin.angle.input != input) return null
            val degrees = origin.angle.fold(variable, ::step)
            trig(origin.sine, degrees)
        }
        is IdealTrigOrigin.Transform ->
            step(trigTerm(origin.source, input, variable, trig) ?: return null, origin.op, origin.k)
        is IdealTrigOrigin.Sum -> {
            val left = trigTerm(origin.left, input, variable, trig) ?: return null
            val right = trigTerm(origin.right, input, variable, trig) ?: return null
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

/**
 * Look for a violating placement of one axis-aligned box over the reals.
 * The caller bounds the input. Real multiplication and affine operations
 * omit SCAD's intermediate rounding, so every candidate needs re-execution
 * and UNSAT does not certify any binary64 input.
 */
internal fun idealSmtViolation(
    ctx: KContext, variable: KExpr<KRealSort>, name: String, domain: RealInterval,
    roots: List<BoundsNode>, contract: IdealSpatialContract, wavesOnly: Boolean = false, trig: IdealWave? = null,
): KExpr<KBoolSort>? = with(ctx) {
    val dim = contract.dimension
    val probe = contract.probe?.box?.axes ?: return null
    if (dim !in 2..3 || probe.size != dim || probe.any { it.lower >= it.upper }) return null
    val input = RealInput(name, domain)
    var dependsOnInput = false

    fun scalar(value: Any?): KExpr<KRealSort>? {
        if (value is Number) return value.toDouble().takeIf { it.isFinite() }?.let { idealSmtNumber(it) }
        if (value !is AffineValue) return null
        // A parameter in radians cannot also stand for a length or offset in degrees.
        if (wavesOnly && value.origin !is IdealTrigOrigin) return null
        // Intervals without provenance (including nonlinear approximations)
        // cannot be turned back into a function by using their midpoint.
        val expression = when {
            value.input == input -> variable
            value.origin == ScalarOrigin.Square(input) -> variable * variable
            value.origin is IdealTrigOrigin ->
                trigTerm(value.origin, input, variable, trig ?: return null) ?: return null
            value.roundedOnce || value.error.signum() == 0 -> {
                val slope = value.coefficients[input]?.takeIf { value.coefficients.size == 1 } ?: return null
                fun exactDouble(n: BigDecimal) =
                    n.toDouble().takeIf { it.isFinite() && BigDecimal(it).compareTo(n) == 0 }
                val a = exactDouble(slope)?.takeIf { it != 0.0 } ?: return null
                val b = exactDouble(value.offset) ?: return null
                idealSmtNumber(a) * variable + idealSmtNumber(b)
            }
            else -> return null
        }
        dependsOnInput = true
        return expression
    }

    var body = roots.singleOrNull() ?: return null
    val shift = MutableList<KExpr<KRealSort>>(dim) { mkRealNum(0) }
    while (body.operator == "union" || body.operator == "translate") {
        if (body.operator == "union") {
            if (body.labels.isNotEmpty() || body.values.isNotEmpty()) return null
        } else {
            val raw = body.smtArguments("v")?.get("v") as? List<*> ?: return null
            if (raw.size !in 2..3) return null
            if (dim == 2 && raw.size == 3 && (raw[2] as? Number)?.toDouble() != 0.0) return null
            for (i in 0 until minOf(raw.size, dim)) {
                shift[i] = shift[i] + (scalar(raw[i]) ?: return null)
            }
        }
        body = body.children.singleOrNull() ?: return null
    }
    if (body.children.isNotEmpty() || body.operator != (if (dim == 2) "square" else "cube")) return null
    val args = body.smtArguments("size", "center") ?: return null
    val centered = args.getOrDefault("center", false) as? Boolean ?: return null
    val raw = args.getOrDefault("size", 1)
    val sizes = if (raw is List<*>) raw else List(dim) { raw }
    if (sizes.size != dim) return null
    val terms = probe.mapIndexed { i, axis ->
        val size = sizes[i]
        val minimum = (size as? Number)?.toDouble() ?: (size as? AffineValue)?.bounds?.lower ?: return null
        if (minimum <= 0.0) return null
        val length = scalar(size) ?: return null
        val extent = if (centered) length * mkRealNum(1, 2) else length
        val lo = if (centered) shift[i] - extent else shift[i]
        val hi = shift[i] + extent
        val left = idealSmtNumber(axis.lower)
        val right = idealSmtNumber(axis.upper)
        // A shared face alone has zero volume. Containment allows equality.
        when (contract.kind) {
            "disjoint_box" -> (lo lt right) and (left lt hi)
            "intersects_box" -> (hi le left) or (right le lo)
            "contains_box" -> (left lt lo) or (hi lt right)
            else -> return null
        }
    }
    if (!dependsOnInput) return null
    if (contract.kind == "disjoint_box") mkAnd(terms) else mkOr(terms)
}
