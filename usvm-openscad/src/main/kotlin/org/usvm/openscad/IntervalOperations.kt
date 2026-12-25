package org.usvm.openscad

import org.usvm.approximation.AngleUnit
import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import org.usvm.approximation.RealTheoryBackend
import org.usvm.approximation.TrigonometricFunction
import kotlin.math.abs

internal class IntervalRefinement(
    message: String,
    val split: IntervalSplitHint? = null,
    val upperEndpoints: Map<RealInput, Boolean> = emptyMap(),
    val probe: Pair<RealInput, Double>? = null,
) : RuntimeException(message)

// Keep a bounded tree of already evaluated scalars. Its enclosure suffices
// for a range test or a CSG dimension. A dependency-sensitive consumer can
// still recover the very same choice under the current path's order facts.
internal class IntervalExtremum(
    val bounds: RealInterval,
    val cost: Int,
    val boundsAt: (OrderFacts) -> RealInterval,
    val select: (OrderFacts) -> Any,
)

private fun deferredBounds(op: String, args: List<*>, facts: OrderFacts): RealInterval? {
    val a = intervalNumber(args[0], facts)
    val b = intervalNumber(args[1], facts)
    // Standalone binary64 instructions round once. Use the corners of
    // the Cartesian product as an enclosure, even for correlated inputs.
    val (lo, hi) = when (op) {
        "min" -> minOf(a.lower, b.lower) to minOf(a.upper, b.upper)
        "max" -> maxOf(a.lower, b.lower) to maxOf(a.upper, b.upper)
        "+" -> a.lower + b.lower to a.upper + b.upper
        "-" -> a.lower - b.upper to a.upper - b.lower
        else -> {
            val corners = doubleArrayOf(a.lower * b.lower, a.lower * b.upper, a.upper * b.lower, a.upper * b.upper)
            corners.min() to corners.max()
        }
    }
    if (!lo.isFinite() || !hi.isFinite()) return null
    return RealInterval(lo, hi)
}

private fun deferredScalar(op: String, args: List<*>, facts: OrderFacts): IntervalExtremum? {
    if (args.size != 2 || op !in listOf("min", "max", "+", "-", "*") ||
        args.any { intervalBoundsOrNull(it) == null && (it !is Number || !it.toDouble().isFinite()) }) return null
    val cost = 1 + args.sumOf { (it as? IntervalExtremum)?.cost ?: 0 }
    // Count repeated subexpressions twice: they may share storage, but not
    // resolution work. Beyond the limit use the ordinary eager path.
    if (cost > 64) return null
    val range = deferredBounds(op, args, facts) ?: return null
    return IntervalExtremum(range, cost, { path -> deferredBounds(op, args, path) ?: range }) { path ->
        val selected = args.map { if (it is IntervalExtremum) it.select(path) else it }
        // Only the five scalar instructions above can be deferred, none
        // invokes a trigonometric backend or re-evaluates source expressions.
        val result = intervalOperation(op, selected, IntervalRealTheory, path, unroundedProduct = false)
        if (result is IntervalExtremum) result.select(path) else requireNotNull(result)
    }
}

internal fun containsInterval(value: Any?): Boolean = when (value) {
    is RealInterval, is AffineValue, is IntervalExtremum -> true
    is List<*> -> value.any(::containsInterval)
    is ScadObject -> value.values.any(::containsInterval)
    else -> false
}

internal fun intervalTruth(value: RealInterval): Boolean = when {
    value.lower > 0 || value.upper < 0 -> true
    value.lower == 0.0 && value.upper == 0.0 -> false
    else -> throw IntervalRefinement("Interval truth depends on whether its value is zero")
}

internal fun intervalNumber(value: Any?, facts: OrderFacts): RealInterval = when {
    value is IntervalExtremum -> value.boundsAt(facts)
    value is AffineValue -> value.enclose(facts, value.bounds)
    value is RealInterval -> value
    value is Number && value.toDouble().isFinite() -> RealInterval(value.toDouble(), value.toDouble())
    else -> throw UnsupportedOperationException("Expected finite scalar arguments for interval arithmetic")
}

internal fun compare(op: String, a: RealInterval, b: RealInterval): Boolean? = when (op) {
    ">" -> compare("<", b, a)
    ">=" -> compare("<=", b, a)
    "!=" -> compare("==", a, b)?.not()
    "<" -> when {
        a.upper < b.lower -> true
        a.lower >= b.upper -> false
        else -> null
    }
    "<=" -> when {
        a.upper <= b.lower -> true
        a.lower > b.upper -> false
        else -> null
    }
    else -> when {
        a.upper < b.lower || a.lower > b.upper -> false
        a.lower == a.upper && b.lower == b.upper && a.lower == b.lower -> true
        else -> null
    }
}

// Every interval and affine value represents finite operands. A zero product is
// exact even under FMA. Adding it leaves a finite accumulator bit-for-bit
// unchanged except when the accumulator may be negative zero.
private fun zeroProduct(x: Any?, y: Any?): Boolean {
    fun zero(v: Any?) = if (v is Number) v.toDouble() == 0.0
        else intervalBoundsOrNull(v)?.let { it.lower == 0.0 && it.upper == 0.0 } == true
    return (zero(x) || zero(y)) && (x !is Number || x.toDouble().isFinite()) &&
        (y !is Number || y.toDouble().isFinite())
}

/** Defer an undecided leaf while looking for a definite mismatch. Traversing
 * nested lists with the same pending comparison preserves short-circuiting
 * across both list boundaries and unsupported comparisons. */
private fun intervalListEqual(left: Any?, right: Any?, backend: RealTheoryBackend, facts: OrderFacts): Boolean {
    var pending: RuntimeException? = null
    fun possiblyEqual(a: Any?, b: Any?): Boolean {
        if (a is ScadObject || b is ScadObject) {
            if (a === b) return true
            return a is ScadObject && b is ScadObject && a.keys == b.keys &&
                a.keys.all { possiblyEqual(a[it], b[it]) }
        }
        if (a is List<*> || b is List<*>) {
            return a is List<*> && b is List<*> && a.size == b.size &&
                a.indices.all { possiblyEqual(a[it], b[it]) }
        }
        val pair = listOf(a, b)
        return try {
            if (containsInterval(a) || containsInterval(b)) intervalOperation("==", pair, backend, facts) == true
            else ValueOperations.apply("==", pair) == true
        } catch (e: RuntimeException) {
            when (e) {
                is IntervalRefinement, is OrderSplit -> {
                    if (pending == null) pending = e
                    true
                }
                // This leaf may never be reached. Resolve the earlier comparison first.
                is UnsupportedOperationException -> throw (pending ?: e)
                else -> throw e
            }
        }
    }
    if (!possiblyEqual(left, right)) return false
    pending?.let { throw it }
    return true
}

/** Bound a *rounded* standalone instruction on an interval and a constant.
 * Binary64 multiplication and division by a finite nonzero constant are monotone.
 * A dot product may instead consume the unrounded product in an FMA. */
private fun scaleBinary64(x: RealInterval, k: Double, divide: Boolean): RealInterval {
    if (!k.isFinite()) throw UnsupportedOperationException("Expected finite scalar arguments for interval arithmetic")
    if (divide && k == 0.0) throw IntervalRefinement("Divisor may be zero")
    val a = if (divide) x.lower / k else x.lower * k
    val b = if (divide) x.upper / k else x.upper * k
    if (!a.isFinite() || !b.isFinite()) throw IntervalRefinement("Scalar scale exceeds finite binary64 range")
    return RealInterval(minOf(a, b), maxOf(a, b))
}

// Outward rounding can make a discrete operation straddle a jump even
// after a loop has split precisely at the last input before the jump.
// RoundedMotion retains only a monotone chain of scalar instructions on
// one input, with the original binary64 rounding at every step. A range
// split suggestion alone is not a certificate of monotonicity.
private fun discreteArgument(value: Any?, facts: OrderFacts): RealInterval {
    val bounds = intervalNumber(value, facts)
    if (value !is AffineValue || value.input != null) return bounds
    val motion = value.motion ?: return bounds
    val domain = facts.domain(motion.input)
    val a = motion.at(domain.lower)
    val b = motion.at(domain.upper)
    val low = maxOf(bounds.lower, minOf(a, b))
    val high = minOf(bounds.upper, maxOf(a, b))
    return if (low <= high) RealInterval(low, high) else bounds
}

/** Squaring is monotone on nonnegative magnitudes. Standalone binary64
 * multiplication rounds once. A fused accumulation can use the exact product. */
private fun square(x: RealInterval, unroundedProduct: Boolean): RealInterval {
    val lo = maxOf(0.0, x.lower, -x.upper)
    val hi = maxOf(abs(x.lower), abs(x.upper))
    if (unroundedProduct) {
        val magnitude = RealInterval(lo, hi)
        val product = magnitude * magnitude
        return RealInterval(maxOf(0.0, product.lower), product.upper)
    }
    val upper = hi * hi
    if (!upper.isFinite()) throw IntervalRefinement("Square exceeds finite binary64 range")
    return RealInterval(lo * lo, upper)
}

/** Keep structural operations that are independent of scalar contents. Every other
 * interval-bearing operation must opt in explicitly, including operations on nested lists. */
internal fun intervalOperation(op: String, args: List<Any?>, backend: RealTheoryBackend, facts: OrderFacts): Any? {
    val result = intervalOperation(op, args, backend, facts, unroundedProduct = false)
    val value = if (facts.numericPath == null) result else trackPathTerm(op, args, backend, result)
    DiscreteRangeHints.record(op, args, value)
    return value
}

private fun intervalOperation(
    op: String, args: List<Any?>, backend: RealTheoryBackend, facts: OrderFacts, unroundedProduct: Boolean,
): Any? {
    val first = args.firstOrNull()
    val second = args.getOrNull(1)
    // A list can hide a pending choice. Resolve direct numeric elements
    // with current path facts before an aggregate consumes their values.
    if (first is List<*> && args.size == 1 && op in listOf("min", "max", "norm") &&
        first.any { it is IntervalExtremum }) {
        deferredScalar(op, first, facts)?.let { return it }
        val selected = first.map { if (it is IntervalExtremum) it.select(facts) else it }
        return intervalOperation(op, listOf(selected), backend, facts, unroundedProduct)
    }
    if (args.any { it is IntervalExtremum }) {
        if (!unroundedProduct) deferredScalar(op, args, facts)?.let { return it }
        if (op in listOf("<", "<=", ">", ">=", "==", "!=") && args.size == 2 &&
            args.all { intervalBoundsOrNull(it) != null || (it is Number && it.toDouble().isFinite()) }) {
            compare(op, intervalNumber(first, facts), intervalNumber(second, facts))?.let { return it }
        }
        val selected = args.map { if (it is IntervalExtremum) it.select(facts) else it }
        return intervalOperation(op, selected, backend, facts, unroundedProduct)
    }
    if (op == "-" && args.size == 1 && first is List<*>) {
        fun negate(v: Any?): Any? = when (v) {
            is List<*> -> v.map(::negate)
            is IntervalExtremum -> negate(v.select(facts))
            is AffineValue -> v.negated()
            is RealInterval -> -v
            is Number -> -v.toDouble()
            else -> null
        }
        return negate(first)
    }
    if (op == "*" && first is List<*> && second is List<*>) {
        return ValueOperations.vectorProduct(first, second) { row, column ->
            // With a single nonzero term both the fused and unfused
            // accumulations round exactly once, like scalar multiplication.
            val axis = axialInput(row)
            if (axis != null && row == column) {
                return@vectorProduct intervalOperation("*", listOf(axis, axis), backend, facts)
            }
            var sum: Any = 0.0
            for (i in row.indices) {
                val x = row[i]
                val y = column[i]
                if ((x !is Number && intervalBoundsOrNull(x) == null) ||
                    (y !is Number && intervalBoundsOrNull(y) == null)) return@vectorProduct null
                val previous = sum
                if (previous is Double && previous.toRawBits() != (-0.0).toRawBits() && zeroProduct(x, y)) continue
                if (x is Number && y is Number && previous is Double) {
                    // Native builds may contract sum += x*y into one FMA.
                    val split = previous + x.toDouble() * y.toDouble()
                    val fused = Math.fma(x.toDouble(), y.toDouble(), previous)
                    if (!split.isFinite() || !fused.isFinite()) throw IntervalRefinement("Nonfinite dot product")
                    sum = if (split.toBits() == fused.toBits()) split
                          else RealInterval(minOf(split, fused), maxOf(split, fused))
                } else {
                    // Outward rounding covers the exact product before either
                    // form of accumulation. Keep the affine information when possible.
                    val product = intervalOperation("*", listOf(x, y), backend, facts, unroundedProduct = true)
                    sum = requireNotNull(intervalOperation("+", listOf(previous, product), backend, facts))
                }
            }
            sum
        }
    }
    if (args.size == 2 && (op == "+" || op == "-") && (first is List<*> || second is List<*>)) {
        return ValueOperations.addComponents(first, second) { a, b ->
            when {
                a is Number && b is Number -> ValueOperations.apply(op, listOf(a, b))
                (a is Number || intervalBoundsOrNull(a) != null) && (b is Number || intervalBoundsOrNull(b) != null) ->
                    intervalOperation(op, listOf(a, b), backend, facts)
                else -> null
            }
        }
    }
    // Scalar multiplication and division distribute over vectors (including nested vectors).
    // Keep operand order for division; two vector operands follow different OpenSCAD rules.
    if (op == "*" || op == "/") {
        fun scalar(v: Any?) = v is Number || intervalBoundsOrNull(v) != null
        fun element(a: Any?, b: Any?): Any? {
            if (a is List<*>) return a.map { element(it, b) }
            if (b is List<*>) return b.map { element(a, it) }
            if (!scalar(a) || !scalar(b)) return null
            if (a is Number && b is Number) return ValueOperations.apply(op, listOf(a, b))
            return intervalOperation(op, listOf(a, b), backend, facts)
        }
        if ((first is List<*> && scalar(second)) || (second is List<*> && scalar(first))) {
            return element(first, second)
        }
    }
    when (op) {
        "!" -> return !ValueOperations.truth(first)
        "==", "!=" -> {
            if (first is List<*> || second is List<*> || first is ScadObject || second is ScadObject) {
                val equal = intervalListEqual(first, second, backend, facts)
                return if (op == "==") equal else !equal
            }
            if ((intervalBoundsOrNull(first) != null && second !is Number && intervalBoundsOrNull(second) == null) ||
                (intervalBoundsOrNull(second) != null && first !is Number && intervalBoundsOrNull(first) == null)
            ) return op == "!="
        }
        "is_num" -> return intervalBoundsOrNull(first) != null || ValueOperations.apply(op, args) == true
        "object", "is_object", "has_key", "each", "child_selector", "parent_selector",
        "is_bool", "is_undef", "is_string", "is_function", "is_list", "len", "concat", "flatten1", "member", "swizzle" ->
            return ValueOperations.apply(op, args)
        "range" -> {
            val endpoints = args.map { value ->
                if (value is Number) return@map value
                val span = intervalNumber(value, facts)
                if (span.lower != span.upper || span.lower == 0.0) {
                    throw IntervalRefinement("Range operands need a fixed binary64 value", DiscreteRangeHints.suggest(value))
                }
                span.lower
            }
            return ValueOperations.apply(op, endpoints)
        }
        "min", "max" -> {
            val operands = (args.singleOrNull() as? List<*>) ?: args
            if (ValueOperations.numericExtrema && operands.any { it !is Number && intervalBoundsOrNull(it) == null }) {
                return null
            }
            val ranges = operands.map { intervalNumber(it, facts) }
            fun envelope() = if (op == "min") RealInterval(ranges.minOf { it.lower }, ranges.minOf { it.upper })
                else RealInterval(ranges.maxOf { it.lower }, ranges.maxOf { it.upper })
            // OpenSCAD retains the first argument on a tie.
            if (operands.size == 2 && operands.all { it is AffineValue && it.input != null }) {
                val relation = if (op == "min") "<=" else ">="
                val firstWins = compare(relation, ranges[0], ranges[1])
                    ?: facts.compare(relation, operands[0], operands[1], split = false)
                if (firstWins != null) return operands[if (firstWins) 0 else 1]
                val left = operands[0] as AffineValue
                val right = operands[1] as AffineValue
                val range = envelope()
                return IntervalExtremum(range, 1, { deferredBounds(op, operands, it) ?: range }) { path ->
                    // Later guards can separate inputs through unrelated constants.
                    val known = compare(relation, left.enclose(path, left.bounds), right.enclose(path, right.bounds))
                    if (known ?: requireNotNull(path.compare(relation, left, right))) left else right
                }
            }
            // Preserve the affine operand even when its range touches a
            // constant, e.g. min(2, max(1, x)) for x in [1,2]. A tie at
            // zero can select a different sign, so keep the ordinary bounds.
            val affine = ranges.indices.filter { operands[it] is AffineValue }
            val i = if (op == "min") affine.minByOrNull { ranges[it].upper }
                else affine.maxByOrNull { ranges[it].lower }
            if (i != null && ranges.indices.all { j ->
                    if (i == j) true else {
                        val lo = if (op == "min") ranges[i].upper else ranges[j].upper
                        val hi = if (op == "min") ranges[j].lower else ranges[i].lower
                        lo < hi || (lo == hi && lo != 0.0)
                    }
                }) return operands[i]
            // Both extrema are monotone in every operand, including correlated operands.
            // Evaluation only selects an existing value, so no floating-point padding is needed.
            return envelope()
        }
    }

    // Equal bounds or error terms need not represent the same concrete value.
    fun repeatedInput() = (first as? AffineValue)?.input?.takeIf { it == (second as? AffineValue)?.input }
    fun a() = intervalNumber(first, facts)
    fun b() = intervalNumber(second, facts)
    fun linear(bounds: RealInterval): Any {
        val left = AffineValue.of(first) ?: return bounds
        val right = AffineValue.of(second) ?: return bounds
        val result = left.linear(op, right, bounds, facts)
        if (result !is AffineValue || unroundedProduct) return result
        val origin = when (op) {
            "+" -> repeatedInput()?.let { ScalarOrigin.Doubled(it) }
            "/" -> if (second is Number && second.toDouble() > 0.0)
                left.input?.let { ScalarOrigin.Quotient(it, second.toDouble()) } else null
            "*" -> when {
                second is Number && second.toDouble() == 2.0 && left.input != null ->
                    ScalarOrigin.Doubled(left.input)
                first is Number && first.toDouble() == 2.0 && right.input != null ->
                    ScalarOrigin.Doubled(right.input)
                else -> (left.origin as? ScalarOrigin.Ceiling)?.quotient?.takeIf {
                    second is Number && second.toDouble() == it.step
                }?.let { ScalarOrigin.Multiple(it) }
            }
            else -> null
        }
        // Record only actual scalar instructions, not intermediate linear
        // forms used in geometric enclosures or unrounded dot products.
        val motion = when {
            second is Number -> left.motion?.append(op, second.toDouble())
            first is Number -> right.motion?.append(op, first.toDouble(), constantFirst = true)
            else -> null
        }
        val tracked = origin ?: IdealTrigOrigins.linear(op, first, second)
        return if (tracked == null && motion == null) result else result.copy(origin = tracked, motion = motion)
    }

    return try {
        when (op) {
            "+" -> if (args.size == 1) (first as? AffineValue) ?: a() else linear(a() + b())
            "-" -> when {
                args.size == 1 -> (first as? AffineValue)?.negated() ?: -a()
                // For the very same finite binary64 input x - x is +0,
                // including a negative zero. Identical ranges do not suffice.
                repeatedInput() != null -> 0.0
                else -> linear(a() - b())
            }
            "*" -> when {
                repeatedInput() != null -> {
                    val operand = a()
                    val result = square(operand, unroundedProduct)
                    if (unroundedProduct || operand.lower <= 0.0 || result.lower == 0.0 || result.lower == result.upper) result
                    else ScalarOrigin.Square(requireNotNull(repeatedInput())).enclose(result)
                }
                first is AffineValue && second is Number && second.toDouble() == 1.0 -> first
                second is AffineValue && first is Number && first.toDouble() == 1.0 -> second
                first is AffineValue && second is Number && second.toDouble() == -1.0 -> first.negated()
                second is AffineValue && first is Number && first.toDouble() == -1.0 -> second.negated()
                !unroundedProduct && second is Number && intervalBoundsOrNull(first) != null ->
                    linear(scaleBinary64(a(), second.toDouble(), divide = false))
                !unroundedProduct && first is Number && intervalBoundsOrNull(second) != null ->
                    linear(scaleBinary64(b(), first.toDouble(), divide = false))
                else -> linear(a() * b())
            }
            "/" -> when {
                repeatedInput()?.let(facts::excludesZero) == true -> 1.0
                // x+x and 2*x double exactly, including subnormal inputs.
                // The original operation already checked for overflow.
                first is AffineValue && first.origin is ScalarOrigin.Doubled &&
                        second is Number && second.toDouble() == 2.0 ->
                    first.origin.input.let { AffineValue.input(it.name, it.domain) }
                first is AffineValue && first.origin is ScalarOrigin.Square &&
                        second is AffineValue && second.origin == first.origin -> 1.0
                first is Number && first.toDouble() == 0.0 && (b().lower > 0.0 || b().upper < 0.0) ->
                    a() * b() // A finite nonzero divisor contributes only its sign.
                second is Number && intervalBoundsOrNull(first) != null ->
                    linear(scaleBinary64(a(), second.toDouble(), divide = true))
                else -> linear(a() / b())
            }
            "<", "<=", ">", ">=", "==", "!=" -> {
                compare(op, a(), b())?.let { return it }
                val left = AffineValue.of(first)
                val right = AffineValue.of(second)
                if (left != null && right != null) {
                    if (left.origin is DiscreteInput && left.origin == right.origin)
                        return op == "==" || op == "<=" || op == ">="
                    if (left.origin is DiscreteInput && second is Number)
                        return left.origin.compare(op, second.toDouble(), facts)
                    if (right.origin is DiscreteInput && first is Number) {
                        val reverse = when (op) {
                            "<" -> ">"
                            ">" -> "<"
                            "<=" -> ">="
                            ">=" -> "<="
                            else -> op
                        }
                        return right.origin.compare(reverse, first.toDouble(), facts)
                    }
                    if (left.origin is ScalarOrigin.Floor && left.origin.input == right.input) {
                        if (op == "<=" || op == ">") return op == "<="
                    }
                    if (right.origin is ScalarOrigin.Floor && right.origin.input == left.input) {
                        if (op == ">=" || op == "<") return op == ">="
                    }
                    val multiple = when (op) {
                        ">=", "<" -> (left.origin as? ScalarOrigin.Multiple)?.takeIf { it.quotient.input == right.input }
                        "<=", ">" -> (right.origin as? ScalarOrigin.Multiple)?.takeIf { it.quotient.input == left.input }
                        else -> null
                    }
                    if (multiple != null) {
                        val domain = facts.domain(multiple.quotient.input)
                        if (multiple.roundsUp(domain)) return op == ">=" || op == "<="
                        multiple.probe(domain)?.let {
                            throw IntervalRefinement("Overlapping intervals in $op", probe = it)
                        }
                    }
                    if (left.sameRoundedValue(right)) return op in listOf("==", "<=", ">=")
                    val difference = left.subtractForm(right)
                    val (lo, hi) = difference.exactRange(facts)
                    val signs = RealInterval(lo.signum().toDouble(), hi.signum().toDouble())
                    compare(op, signs, RealInterval(0.0, 0.0))?.let { return it }
                    facts.compare(op, first, second)?.let { return it }
                    // Approach the end of the affine difference nearest zero.
                    // At a tie, prefer the side that can falsify the comparison.
                    // Rounding and surrounding Boolean expressions can change
                    // the result, so this only suggests a concrete probe.
                    val distance = lo.abs().compareTo(hi.abs())
                    val maximize = distance > 0 || (distance == 0 && (op == "<" || op == "<="))
                    val ends = difference.coefficients.filterValues { it.signum() != 0 }
                        .mapValues { (_, coefficient) -> (coefficient.signum() > 0) == maximize }
                    throw IntervalRefinement("Overlapping intervals in $op", upperEndpoints = ends)
                }
                throw IntervalRefinement("Overlapping intervals in $op")
            }
            "sin", "cos", "tan" -> {
                val angle = a()
                val range = backend.enclose(TrigonometricFunction.valueOf(op.uppercase()), AngleUnit.DEGREES, angle)
                if (backend === IntervalRealTheory && first is AffineValue && op != "tan") {
                    val sine = op == "sin"
                    IdealTrigOrigins.wave(first, sine, first.periodic(sine, angle, range, facts))
                } else range
            }
            "exp" -> IntervalFunctions.exponential(a())
            "ln" -> IntervalFunctions.logarithm(a())
            "log" -> if (args.size == 1) IntervalFunctions.logarithm(RealInterval(10.0, 10.0), a())
                     else IntervalFunctions.logarithm(a(), b())
            "pow", "^" -> IntervalFunctions.power(a(), b())
            "%" -> IntervalFunctions.remainder(a(), b())
            "index" -> IntervalCollections(facts).index(first, second)
            "cross" -> IntervalCollections(facts).cross(first, second)
            "lookup" -> IntervalCollections(facts).lookup(first, second)
            "version_num" -> IntervalCollections(facts).versionNumber(first)
            "rands", "rands_dev" -> IntervalCollections(facts).random(args, op == "rands_dev")
            "rands_length", "rands_dev_length" -> IntervalCollections(facts).randomSize(args, op == "rands_dev_length")
            "chr" -> ValueOperations.apply(op, args.map(IntervalCollections(facts)::character))
            "str" -> ValueOperations.apply(op, args.map(IntervalCollections(facts)::printable))
            "~", "&", "|", "<<", ">>" -> ValueOperations.apply(op, args.map(IntervalCollections(facts)::integer))
            "search" -> IntervalCollections(facts).search(args) { left, right ->
                val values = listOf(left, right)
                if (values.any(::containsInterval)) intervalOperation("==", values, backend, facts) == true
                else ValueOperations.apply("==", values) == true
            }
            "sqrt" -> a().sqrt()
            "norm" -> {
                if (args.size != 1 || first !is List<*>) throw UnsupportedOperationException("norm expects one numeric vector")
                axialInput(first)?.let { return it }
                var squares = RealInterval(0.0, 0.0)
                for (component in first) {
                    val x = intervalNumber(component, facts)
                    val high = maxOf(abs(x.lower), abs(x.upper))
                    if (high == 0.0) continue
                    val low = maxOf(0.0, x.lower, -x.upper)
                    val magnitude = RealInterval(low, high)
                    squares += magnitude * magnitude
                }
                // Each actual partial sum is nonnegative even when directed
                // rounding has padded a zero or an underflow below zero.
                RealInterval(maxOf(0.0, squares.lower), squares.upper).sqrt()
            }
            "asin" -> a().asinDegrees()
            "acos" -> a().acosDegrees()
            "atan" -> a().atanDegrees()
            "atan2" -> a().atan2Degrees(b())
            "abs" -> a().let {
                when {
                    first is AffineValue && it.lower > 0 -> first
                    first is AffineValue && it.upper < 0 -> first.negated()
                    it.lower >= 0 -> it
                    it.upper <= 0 -> -it
                    else -> RealInterval(0.0, maxOf(abs(it.lower), it.upper))
                }
            }
            "round", "sign" -> {
                val discrete = (first as? AffineValue)?.input?.let { DiscreteInput(op, it) }
                val v = discrete?.argument(facts) ?: discreteArgument(first, facts)
                val lo = ValueOperations.apply(op, listOf(v.lower)) as Double
                val hi = ValueOperations.apply(op, listOf(v.upper)) as Double
                // sign returns +0 for both zeros. round preserves the sign
                // and cannot be collapsed to a scalar when both are possible.
                if (lo == hi && (op == "sign" || lo != 0.0 || v.lower > 0.0 || v.upper < 0.0)) return lo
                val range = RealInterval(lo, hi)
                discrete?.enclose(range) ?: range
            }
            "floor", "ceil" -> {
                val v = discreteArgument(first, facts)
                val lo = ValueOperations.apply(op, listOf(v.lower)) as Double
                // OrderFacts keeps endpoints closed. A strict upper bound
                // excludes the integer at a floor discontinuity. Only a
                // direct binary64 input can use this predecessor rule.
                val excludeUpper = op == "floor" && first is AffineValue && first.input != null &&
                    v.lower < v.upper && facts.compare("<", first, v.upper, split = false) == true
                val upper = if (excludeUpper) Math.nextDown(v.upper) else v.upper
                val hi = ValueOperations.apply(op, listOf(upper)) as Double
                // A fixed integer can participate directly in loop bounds and
                // facet counts. A strictly one-sided argument also fixes the sign of a zero result.
                if (lo == hi && (lo != 0.0 || v.lower > 0.0 || v.upper < 0.0)) return lo
                val range = RealInterval(lo, hi)
                if (op == "floor" && first is AffineValue && first.input != null)
                    return ScalarOrigin.Floor(first.input).enclose(range)
                if (op == "ceil" && first is AffineValue && first.origin is ScalarOrigin.Quotient)
                    ScalarOrigin.Ceiling(first.origin).enclose(range)
                else range
            }
            else -> throw UnsupportedOperationException("Unsupported operation on a continuous value: $op")
        }
    } catch (error: ArithmeticException) {
        throw IntervalRefinement(error.message ?: "Interval arithmetic requires refinement")
    }
}
