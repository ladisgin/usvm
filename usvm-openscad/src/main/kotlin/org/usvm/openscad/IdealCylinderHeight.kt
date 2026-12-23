package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal

internal class IdealCapHints {
    var split: IntervalSplitHint? = null
        private set

    fun propose(make: () -> IntervalSplitHint?) {
        if (split == null) split = make()
    }
}

/** Preserve the original Z coordinates across fixed translations and
 * at most one known monotone motion. Never infer a constant translation
 * just from cancelled coefficients, which can still carry roundoff. */
internal class IdealCapProbe(
    private val reference: RealInterval,
    private val shift: BigDecimal = BigDecimal.ZERO,
    private val hints: IdealCapHints? = null,
    val motion: RoundedMotion? = null,
) {
    fun through(delta: AffineValue?, allowMotion: Boolean): IdealCapProbe? {
        if (delta == null) return null
        if (delta === unchangedZ) return this
        if (delta.bounds.lower == delta.bounds.upper)
            return IdealCapProbe(reference, shift + BigDecimal(delta.bounds.lower), hints, motion)
        if (!allowMotion || motion != null) return null
        val path = delta.motion ?: return null
        if (!path.at(path.input.domain.lower).isFinite() || !path.at(path.input.domain.upper).isFinite()) return null
        return IdealCapProbe(reference, shift, hints, path)
    }

    // -1 below, +1 above, 0 undecided. Only exclusion from the open
    // probe permits equality. Hull support points must clear it strictly.
    fun side(span: RealInterval, allowContact: Boolean = false): Int {
        val first = motion?.let { BigDecimal(it.at(it.input.domain.lower)) } ?: BigDecimal.ZERO
        val last = motion?.let { BigDecimal(it.at(it.input.domain.upper)) } ?: BigDecimal.ZERO
        val lower = shift + minOf(first, last) + BigDecimal(span.lower)
        val upper = shift + maxOf(first, last) + BigDecimal(span.upper)
        fun below(a: BigDecimal, b: BigDecimal) = if (allowContact) a <= b else a < b
        if (below(BigDecimal(reference.upper), lower)) return 1
        if (below(upper, BigDecimal(reference.lower))) return -1
        if (motion != null && span.lower == span.upper) hints?.propose {
            val offset = shift + BigDecimal(span.lower)
            val targets = listOf(reference.lower, reference.upper).map { BigDecimal(it) - offset }
            motionHint(motion.input, { BigDecimal(motion.at(it)) }, targets)
        }
        return 0
    }

    fun classify(
        height: IdealCylinderHeight, openInterior: Boolean = false, section: (BoxRelation) -> BoxRelation,
    ): BoxRelation {
        val axial = height.relation(reference, shift, openInterior)
        val result = section(axial)
        if (result == BoxRelation.UNKNOWN && axial == BoxRelation.UNKNOWN) hints?.propose { height.hint(reference, shift) }
        return result
    }
}

/** A positive axial extent with at most one binary64 rounding. The
 * subsequent centering and translations belong to ideal CSG and are exact. */
internal class IdealCylinderHeight private constructor(
    private val centered: Boolean,
    private val input: RealInput?,
    private val heightAt: (Double) -> Double,
    private val minimum: BigDecimal,
    private val maximum: BigDecimal,
) {
    companion object {
        private fun BigDecimal.exactDouble() = toDouble().takeIf { it.isFinite() && BigDecimal(it).compareTo(this) == 0 }

        fun of(height: Any?, centered: Boolean): IdealCylinderHeight? {
            val form = AffineValue.of(height) ?: return null
            if (form.coefficients.size > 1 || form.bounds.lower <= 0.0) return null
            if (!form.roundedOnce && form.error.signum() != 0) return null
            val term = form.coefficients.entries.singleOrNull()
            val input = term?.key
            val slope = (term?.value ?: BigDecimal.ZERO).exactDouble() ?: return null
            val offset = form.offset.exactDouble() ?: return null
            // FMA rounds the exact affine form once. Both coefficients must
            // be representable, and we must not fuse across an earlier rounding.
            val at = { x: Double -> Math.fma(slope, x, offset) }
            val first = at(input?.domain?.lower ?: 0.0)
            val last = at(input?.domain?.upper ?: 0.0)
            if (!first.isFinite() || !last.isFinite() || minOf(first, last) <= 0.0) return null
            // Rounding to nearest preserves monotonicity for either slope.
            return IdealCylinderHeight(centered, input, at, BigDecimal(minOf(first, last)), BigDecimal(maxOf(first, last)))
        }
    }

    fun relation(reference: RealInterval, shift: BigDecimal, openInterior: Boolean = false): BoxRelation {
        val lo = BigDecimal(reference.lower) - shift
        val hi = BigDecimal(reference.upper) - shift
        val minTop = if (centered) minimum.divide(BigDecimal(2)) else minimum
        val maxTop = if (centered) maximum.divide(BigDecimal(2)) else maximum
        val minBottom = if (centered) -maxTop else BigDecimal.ZERO
        val maxBottom = if (centered) -minTop else BigDecimal.ZERO
        fun below(a: BigDecimal, b: BigDecimal) = if (openInterior) a <= b else a < b
        return when {
            below(maxBottom, lo) && below(hi, minTop) -> BoxRelation.INSIDE
            below(hi, minBottom) || below(maxTop, lo) -> BoxRelation.OUTSIDE
            else -> BoxRelation.UNKNOWN
        }
    }

    /** Locate both ends of a possible contact plateau. Hints only partition
     * the input domain. Every child must be evaluated independently. */
    fun hint(reference: RealInterval, shift: BigDecimal): IntervalSplitHint? {
        val axis = input ?: return null
        val targets = listOf(reference.lower, reference.upper).map { edge ->
            val local = BigDecimal(edge) - shift
            if (centered) local.abs() * BigDecimal(2) else local
        }
        return motionHint(axis, { BigDecimal(heightAt(it)) }, targets)
    }
}

// One monotone binary64 function, possibly decreasing or constant on a
// plateau. The two strict predicates bracket an entire contact plateau.
internal fun motionHint(axis: RealInput, at: (Double) -> BigDecimal, targets: List<BigDecimal>): IntervalSplitHint? =
    monotoneSignHint(axis, targets.distinct().map { target -> { x -> at(x).compareTo(target) } })

internal fun monotoneSignHint(axis: RealInput, signs: List<(Double) -> Int>): IntervalSplitHint? {
    val domain = axis.domain
    fun transition(test: (Double) -> Boolean): Double? {
        val first = test(domain.lower)
        if (first == test(domain.upper)) return null
        // Ordered signed bits give a bounded search even across zero and
        // subnormals. This transform is its own inverse.
        fun ordered(bits: Long) = if (bits < 0) bits xor Long.MAX_VALUE else bits
        var lower = ordered(domain.lower.toRawBits())
        var upper = ordered(domain.upper.toRawBits())
        while (lower + 1 < upper) {
            val middle = (lower and upper) + ((lower xor upper) shr 1)
            if (test(Double.fromBits(ordered(middle))) == first) lower = middle else upper = middle
        }
        val cut = Double.fromBits(ordered(lower))
        return cut.takeIf { it >= domain.lower && it < domain.upper && test(Math.nextUp(it)) != first }
    }
    val cuts = sortedSetOf<Double>()
    for (sign in signs) {
        transition { sign(it) < 0 }?.let(cuts::add)
        transition { sign(it) > 0 }?.let(cuts::add)
    }
    return if (cuts.isEmpty()) null else IntervalSplitHint(axis.name, cuts.first(), cuts.drop(1))
}
