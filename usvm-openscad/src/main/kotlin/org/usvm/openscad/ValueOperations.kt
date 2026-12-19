package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round
import kotlin.math.sqrt

/** Scalar and finite aggregate operations shared by the paths of the OpenSCAD machine.
 * Numbers follow OpenSCAD's binary64 semantics. Kotlin null represents undef.
 */
object ValueOperations {
    // A range is a first-class [start : step : end] triple. It expands only during iteration.
    private data class Range(val start: Double, val step: Double, val end: Double) {
        fun elementCount(): Double {
            if (step == 0.0 || step.isNaN() || start.isNaN() || end.isNaN()) return 0.0
            if ((step > 0 && start > end) || (step < 0 && start < end)) return 0.0
            if (start == end || step.isInfinite()) return 1.0
            // Preserve endpoints lost to binary64 rounding, e.g. [0:0.1:0.3].
            return floor(Math.nextUp((end - start) / step)) + 1.0
        }

        // OpenSCAD compares range lengths as saturating uint32 counts, even when
        // a zero step prevents iteration. Keep the original end in the value key.
        fun comparisonCount(): Double {
            val limit = 4_294_967_295.0
            return when {
                start.isNaN() || step.isNaN() || end.isNaN() -> 0.0
                step != 0.0 -> minOf(limit, elementCount())
                start > end -> 0.0
                start == end -> 1.0
                else -> limit
            }
        }

        fun element(index: Int): Double {
            if (index == 0) return start
            val separate = start + index * step
            val fused = Math.fma(index.toDouble(), step, start)
            if (separate.toRawBits() == fused.toRawBits()) return separate
            return when (fusedRangeStep) {
                true -> fused
                false -> separate
                null -> throw UnsupportedOperationException("Cannot determine native range rounding")
            }
        }
    }

    // Range elements use the installed C++ build's multiply-add rounding.
    private val fusedRangeStep by lazy {
        probeFusedRounding("n=len(chr([0.1:0.3:1.1])); echo(n==0,n==1);")
    }

    fun truth(value: Any?): Boolean = when (value) {
        null -> false
        is Boolean -> value
        is RealInterval -> intervalTruth(value)
        is AffineValue -> intervalTruth(value.bounds)
        is IntervalExtremum -> intervalTruth(value.bounds)
        is Number -> value.toDouble() != 0.0
        is String -> value.isNotEmpty()
        is ScadObject -> value.isNotEmpty()
        is List<*> -> value.isNotEmpty()
        else -> true
    }

    fun iterate(value: Any?): List<Any?> = when (value) {
        null -> emptyList()
        is List<*> -> value
        is String -> codePoints(value)
        is ScadObject -> value.keys.toList()
        is Range -> {
            val count = value.elementCount()
            if (count > 100_000) throw UnsupportedOperationException("Range exceeds 100000 elements")
            List(count.toInt(), value::element)
        }
        else -> listOf(value)
    }

    fun apply(name: String, args: List<Any?>): Any? {
        val a = args.getOrNull(0)
        val b = args.getOrNull(1)
        return when (name) {
            "==" -> equal(a, b)
            "!=" -> !equal(a, b)
            "<", ">", "<=", ">=" -> relation(name, a, b)
            "!" -> !truth(a)
            "&&" -> truth(a) && truth(b)
            "||" -> truth(a) || truth(b)
            "+" -> if (args.size == 1) a else add(a, b, subtract = false)
            "-" -> if (args.size == 1) scale(a, -1.0) else add(a, b, subtract = true)
            "*" -> multiply(a, b)
            "/" -> divide(a, b)
            "%" -> if (a is Number && b is Number) a.toDouble() % b.toDouble() else null
            "^", "pow" -> if (a is Number && b is Number) {
                val x = a.toDouble()
                val y = b.toDouble()
                // C pow returns one for 1^NaN and (+/-1)^(+/-infinity).
                if (x == 1.0 || (x == -1.0 && y.isInfinite())) 1.0 else ScalarMath.power(x, y)
            } else null
            "~", "&", "|", "<<", ">>" -> bitwise(name, a, b)
            "fragments" -> circularFragments(args)
            "object" -> ScadObject.create(args)
            "is_object" -> a is ScadObject
            "has_key" -> if (a is ScadObject && b is String) b in a else null
            // Unlike for(), each treats an object as a single value.
            "each" -> if (a is ScadObject) listOf(a) else iterate(a)
            "index" -> index(a, b)
            "member", "swizzle" -> when (a) {
                is ScadObject -> if (b is String) a[b] else null
                is List<*> -> vectorMember(a, b, name == "swizzle")
                is Range -> when (b) { "begin" -> a.start; "step" -> a.step; "end" -> a.end; else -> null }
                else -> null
            }
            "translate_point" -> translatePoint(a, b)
            "len" -> when (a) {
                is String -> a.codePointCount(0, a.length).toDouble()
                is List<*> -> a.size.toDouble()
                is ScadObject -> a.size.toDouble()
                else -> null
            }
            "ord" -> ordinal(args.singleOrNull() as? String)
            "chr" -> buildString { args.forEach { appendCharacters(it) } }
            "range" -> makeRange(args)
            // An identity list comprehension emits nothing when the native
            // range count reaches MAX_LIST_COMPREHENSION_STEPS. Keep the
            // separate materialization limit for actual iteration.
            "range_length" -> (a as? Range)?.elementCount()?.takeIf { it < 1_000_000 } ?: 0.0
            "concat" -> args.flatMap { if (it is List<*>) it else listOf(it) }
            "flatten1" -> (a as? List<*>)?.flatMap { if (it is List<*>) it else listOf(it) }
            "str" -> args.joinToString("") { render(it) }
            "is_undef" -> a == null
            "is_num" -> a is Number && !a.toDouble().isNaN()
            "is_string" -> a is String
            "is_bool" -> a is Boolean
            "is_function" -> a is FunctionValue
            "is_list" -> a is List<*>
            "min", "max" -> extremum(name, args)
            "abs" -> (a as? Number)?.toDouble()?.let(::abs)
            "floor" -> (a as? Number)?.toDouble()?.let(::floor)
            "ceil" -> (a as? Number)?.toDouble()?.let(::ceil)
            "round" -> (a as? Number)?.toDouble()?.let { x ->
                // OpenSCAD rounds exact half-integers away from zero.
                val magnitude = abs(x)
                val integral = floor(magnitude)
                Math.copySign(if (magnitude - integral >= 0.5) integral + 1 else integral, x)
            }
            "sqrt" -> (a as? Number)?.toDouble()?.let(::sqrt)
            "ln" -> (a as? Number)?.toDouble()?.let(ScalarMath::logarithm)
            "log" -> when {
                args.size == 1 && a is Number -> ScalarMath.logarithm(a.toDouble()) / ScalarMath.logarithm(10.0)
                a is Number && b is Number -> ScalarMath.logarithm(b.toDouble()) / ScalarMath.logarithm(a.toDouble())
                else -> null
            }
            "exp" -> (a as? Number)?.toDouble()?.let(ScalarMath::exponential)
            "sin", "cos", "tan" -> (a as? Number)?.toDouble()?.let { trigDegrees(name, it) }
            "asin", "acos", "atan" -> (args.singleOrNull() as? Number)?.toDouble()?.let { inverseDegrees(name, it) }
            "atan2" -> if (a is Number && b is Number) {
                val angle = Math.toDegrees(ScalarMath.arcTangent2(a.toDouble(), b.toDouble()))
                val whole = round(angle)
                if (abs(angle - whole) < 3e-14) whole else angle
            } else null
            "cross" -> cross(a, b)
            "norm" -> (a as? List<*>)?.let { dot(it, it, DotKernel.NORM) }?.let(::sqrt)
            "sign" -> (a as? Number)?.toDouble()?.let { if (it > 0) 1.0 else if (it < 0) -1.0 else 0.0 }
            "version_num" -> versionNumber(a)
            "lookup" -> lookup(a, b)
            "search" -> search(args)
            "child_selector" -> if (a is List<*>) a.map(::childSelector) else childSelector(a)
            "parent_selector" -> parentSelector(a)
            "rands", "rands_dev" -> scadRandom(args, name == "rands_dev")
            "rands_length", "rands_dev_length" -> randomLength(args, name == "rands_dev_length")
            else -> throw UnsupportedOperationException("Unknown OpenSCAD primitive '$name'")
        }
    }

    // Use cancellation to distinguish separate products from contraction of the first product.
    private val fusedVersionNumber by lazy {
        probeFusedRounding(
            "a=version_num([0.2345,-23.45]); b=version_num([0.2345,-23.45,0]); " +
                "echo(a==0 && b==0, a==-1.376676550535194e-13 && b==a);"
        )
    }

    private fun versionNumber(value: Any?): Double? {
        if (value !is List<*> || value.size !in 2..3) return null
        if (value.any { it !is Number }) {
            // For invalid pairs OpenSCAD 2021.01 can return different numbers on repeated calls.
            if (value.size == 2 && System.getenv("USVM_OPENSCAD_STANDARD") != "2026-dev") {
                throw UnsupportedOperationException("Non-numeric version_num pair")
            }
            return null
        }
        val major = (value[0] as Number).toDouble()
        val minor = (value[1] as Number).toDouble()
        val patch = (value.getOrNull(2) as? Number)?.toDouble() ?: 0.0
        val separate = major * 10000.0 + minor * 100.0 + patch
        val fused = Math.fma(major, 10000.0, minor * 100.0) + patch
        if (separate.toBits() == fused.toBits() &&
            separate.toBits() == (Math.fma(minor, 100.0, major * 10000.0) + patch).toBits()) return separate
        return when (fusedVersionNumber) {
            true -> fused
            false -> separate
            null -> throw UnsupportedOperationException("Cannot determine native version_num rounding")
        }
    }

    /** OpenSCAD angles are in degrees. Exact special angles affect comparisons in CAD libraries. */
    private fun trigDegrees(name: String, x: Double): Double {
        if (!x.isFinite() || abs(x) >= Math.scalb(360.0, 52)) return Double.NaN
        if (name == "tan") {
            val turns = floor(x / 180.0)
            if (abs(turns) > Int.MAX_VALUE) throw UnsupportedOperationException("Tangent argument outside native range")
            val phase = x - turns * 180.0
            val acute = minOf(phase, 180.0 - phase)
            val odd = turns.toLong() % 2 != 0L
            val magnitude = when (acute) {
                0.0 -> if (odd) -0.0 else 0.0
                30.0 -> sqrt(1.0 / 3.0)
                45.0 -> 1.0
                60.0 -> sqrt(3.0)
                90.0 -> if (odd) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
                else -> ScalarMath.tangent(Math.toRadians(acute))
            }
            return if (phase > 90.0) -magnitude else magnitude
        }
        val phase = if (x >= 0.0 && x < 360.0) x else x - floor(x / 360.0) * 360.0
        val half = if (phase >= 180.0) phase - 180.0 else phase
        val acute = minOf(half, 180.0 - half)
        val sine = name == "sin"
        val magnitude = when (acute) {
            30.0 -> if (sine) 0.5 else sqrt(0.75)
            45.0 -> sqrt(0.5)
            60.0 -> if (sine) sqrt(0.75) else 0.5
            else -> ScalarMath.reduced(
                sine == (acute < 45.0),
                Math.toRadians(if (acute < 45.0) acute else 90.0 - acute)
            )
        }
        val negative = (phase >= 180.0) xor (!sine && half > 90.0)
        return if (negative) -magnitude else magnitude
    }

    private fun inverseDegrees(name: String, x: Double): Double {
        val radians = when (name) {
            "acos" -> ScalarMath.arcCosine(x)
            "asin" -> ScalarMath.arcSine(x)
            else -> ScalarMath.arcTangent(x)
        }
        val degrees = radians * (180.0 / Math.PI)
        if (!degrees.isFinite()) return degrees
        val whole = round(degrees)
        return if (trigDegrees(name.drop(1), whole) == x) whole else degrees
    }

    // A native build can contract the first product of x*y - z*w. Probe both
    // orientations and all four minors, so other contraction patterns stay unknown.
    private val fusedCross by lazy {
        probeFusedRounding(
            """
            u=1+2^-27; v=1-2^-27; e=-(2^-54); zero=[0,0,0,0];
            a=[cross([u,1],[1,v]), cross([0,u,1],[0,1,v]).x,
               cross([1,0,u],[v,0,1]).y, cross([u,1,0],[1,v,0]).z];
            b=[cross([1,u],[v,1]), cross([0,1,u],[0,v,1]).x,
               cross([u,0,1],[1,0,v]).y, cross([1,u,0],[v,1,0]).z];
            echo(a==zero && b==zero, a==[e,e,e,e] && b==zero);
            """.trimIndent()
        )
    }

    private fun cross(a: Any?, b: Any?): Any? {
        if (a !is List<*> || b !is List<*> || a.size != b.size || a.size !in 2..3) return null
        // The 2D overload uses Value::toDouble (zero for non-numbers).
        // The 3D overload requires all six components to be finite numbers.
        if (a.size == 3 && (a + b).any { it !is Number || !it.toDouble().isFinite() }) return null
        val left = a.map { (it as? Number)?.toDouble() ?: 0.0 }
        val right = b.map { (it as? Number)?.toDouble() ?: 0.0 }
        fun minor(i: Int, j: Int): Double {
            val first = left[i] * right[j]
            val second = left[j] * right[i]
            val separate = first - second
            val fused = Math.fma(left[i], right[j], -second)
            if (separate.toBits() == fused.toBits() &&
                separate.toBits() == Math.fma(-left[j], right[i], first).toBits()) return separate
            return when (fusedCross) {
                true -> fused
                false -> separate
                null -> throw UnsupportedOperationException("Cannot determine native cross product rounding")
            }
        }
        return if (a.size == 2) minor(0, 1) else listOf(minor(1, 2), minor(2, 0), minor(0, 1))
    }

    /** Position of an observed 3D child in the supported translation-only geometry profile. */
    private fun translatePoint(offset: Any?, point: Any?): List<Double> {
        fun finiteVector(value: Any?, length: IntRange): List<Double> {
            if (value !is List<*> || value.size !in length) {
                throw UnsupportedOperationException("translate requires a finite vector of length $length")
            }
            return value.map {
                (it as? Number)?.toDouble()?.takeIf(Double::isFinite)
                    ?: throw UnsupportedOperationException("Non-numeric or non-finite translation")
            }
        }
        val delta = finiteVector(offset, 2..3)
        val child = finiteVector(point, 3..3)
        return child.mapIndexed { axis, coordinate ->
            (coordinate + (delta.getOrNull(axis) ?: 0.0)).takeIf(Double::isFinite)
                ?: throw UnsupportedOperationException("Non-finite child position")
        }
    }

    private fun makeRange(args: List<Any?>): Any? {
        if (args.size !in 2..3 || args.any { it !is Number }) return null
        val start = (args.first() as Number).toDouble()
        val end = (args.last() as Number).toDouble()
        if (args.size == 2) return Range(minOf(start, end), 1.0, maxOf(start, end))
        return Range(start, (args[1] as Number).toDouble(), end)
    }

    private fun ordinal(value: String?): Double? {
        if (value.isNullOrEmpty() || value[0] == '\u0000') return null
        // Native ord validates UTF-8 up to the first NUL. Raw JSON IR can contain lone surrogates.
        var offset = 0
        while (offset < value.length && value[offset] != '\u0000') {
            val point = value.codePointAt(offset)
            if (point in 0xD800..0xDFFF) return null
            offset += Character.charCount(point)
        }
        return value.codePointAt(0).toDouble()
    }

    private fun StringBuilder.appendCharacters(value: Any?) {
        when (value) {
            is Number -> {
                val point = value.toDouble().toInt()
                if (point in 1..Character.MAX_CODE_POINT && point !in 0xD800..0xDFFF) appendCodePoint(point)
            }
            is List<*> -> value.forEach { appendCharacters(it) }
            is Range -> {
                val count = value.elementCount()
                // chr skips a whole range when its native element count reaches 10,000.
                if (count < 10_000) repeat(count.toInt()) { appendCharacters(value.element(it)) }
            }
        }
    }

    private fun codePoints(s: String): List<String> = s.codePoints().toArray().map { String(Character.toChars(it)) }

    private fun index(value: Any?, key: Any?): Any? {
        if (value is ScadObject && key is String) return value[key]
        val number = (key as? Number)?.toDouble() ?: return null
        if (!number.isFinite()) return null
        val i = number.toInt()
        return when (value) {
            is List<*> -> value.getOrNull(i)
            is Range -> listOf(value.start, value.step, value.end).getOrNull(i)
            is String -> codePoints(value).getOrNull(i)
            else -> null
        }
    }

    private fun equal(a: Any?, b: Any?): Boolean = when {
        a is FunctionValue && b is FunctionValue -> a === b
        a is ScadObject && b is ScadObject ->
            a === b || a.keys == b.keys && a.keys.all { equal(a[it], b[it]) }
        a is Number && b is Number -> a.toDouble() == b.toDouble()
        a is Range && b is Range -> {
            val count = a.comparisonCount()
            count == b.comparisonCount() && (count == 0.0 || (a.start == b.start && a.step == b.step))
        }
        a is List<*> && b is List<*> -> a.size == b.size && a.indices.all { equal(a[it], b[it]) }
        else -> a == b
    }

    private fun relation(op: String, a: Any?, b: Any?): Boolean? {
        if (a is Number && b is Number) {
            val x = a.toDouble()
            val y = b.toDouble()
            return when (op) {
                "<" -> x < y
                ">" -> x > y
                "<=" -> x <= y
                else -> x >= y
            }
        }
        val order = when {
            a is Boolean && b is Boolean -> a.compareTo(b)
            a is String && b is String -> compareCodePoints(a, b)
            a is List<*> && b is List<*> -> {
                for (i in 0 until minOf(a.size, b.size)) {
                    val less = relation("<", a[i], b[i]) ?: return null
                    val greater = relation("<", b[i], a[i]) ?: return null
                    if (less || greater) return if (op == "<" || op == "<=") less else greater
                }
                a.size.compareTo(b.size)
            }
            else -> return null
        }
        return when (op) {
            "<" -> order < 0
            ">" -> order > 0
            "<=" -> order <= 0
            else -> order >= 0
        }
    }

    private fun compareCodePoints(a: String, b: String): Int {
        val x = a.codePoints().iterator()
        val y = b.codePoints().iterator()
        while (x.hasNext() && y.hasNext()) {
            val comparison = x.nextInt().compareTo(y.nextInt())
            if (comparison != 0) return comparison
        }
        return x.hasNext().compareTo(y.hasNext())
    }

    // OpenSCAD 2021.01 truncates vector sums and differences at the shorter
    // operand at each nesting level. A scalar/vector pair yields undef.
    fun addComponents(a: Any?, b: Any?, scalar: (Any?, Any?) -> Any?): Any? = when {
        a is List<*> && b is List<*> -> a.zip(b) { x, y -> addComponents(x, y, scalar) }
        a is List<*> || b is List<*> -> null
        else -> scalar(a, b)
    }

    private fun add(a: Any?, b: Any?, subtract: Boolean): Any? = addComponents(a, b) { x, y ->
        if (x !is Number || y !is Number) null
        else if (subtract) x.toDouble() - y.toDouble() else x.toDouble() + y.toDouble()
    }

    private fun scale(value: Any?, scalar: Double): Any? = when (value) {
        is Number -> value.toDouble() * scalar
        is List<*> -> value.map { scale(it, scalar) }
        else -> null
    }

    private fun divide(a: Any?, b: Any?): Any? = when {
        a is Number && b is Number -> a.toDouble() / b.toDouble()
        a is List<*> && b is Number -> a.map { divide(it, b) }
        a is Number && b is List<*> -> b.map { divide(a, it) }
        else -> null
    }

    // The native evaluator accumulates in different C++ loops for these
    // products. Only query the installed binary if contraction changes a term.
    private enum class DotKernel(val expression: String) {
        VECTOR_VECTOR("a*b"), MATRIX_VECTOR("([a]*b)[0]"),
        VECTOR_MATRIX("(a*[[b[0]],[b[1]]])[0]"), MATRIX_MATRIX("([a]*[[b[0]],[b[1]]])[0][0]"),
        NORM("norm([0.1,2.1])");

        val fused: Boolean? by lazy {
            if (this == NORM) probeFusedRounding("n=$expression; echo(n==2.1023796041628637,n==2.102379604162864);")
            else probeFusedRounding("a=[-1,1+2^-27]; b=[1,1-2^-27]; n=$expression; echo(n==0,n==-(2^-54));")
        }
    }

    private fun dot(a: List<*>, b: List<*>, kernel: DotKernel): Double? {
        if (a.size != b.size) return null
        var sum = 0.0
        for (i in a.indices) {
            val x = a[i] as? Number ?: return null
            val y = b[i] as? Number ?: return null
            val split = sum + x.toDouble() * y.toDouble()
            val fused = Math.fma(x.toDouble(), y.toDouble(), sum)
            sum = if (split.toBits() == fused.toBits()) split else when (kernel.fused) {
                true -> fused
                false -> split
                null -> throw UnsupportedOperationException("Cannot determine native dot product rounding for $kernel")
            }
        }
        return sum
    }

    private fun multiply(a: Any?, b: Any?): Any? {
        if (a is Number) return scale(b, a.toDouble())
        if (b is Number) return scale(a, b.toDouble())
        if (a !is List<*> || b !is List<*>) return null
        val kernel = when {
            a.firstOrNull() is List<*> && b.firstOrNull() is List<*> -> DotKernel.MATRIX_MATRIX
            a.firstOrNull() is List<*> -> DotKernel.MATRIX_VECTOR
            b.firstOrNull() is List<*> -> DotKernel.VECTOR_MATRIX
            else -> DotKernel.VECTOR_VECTOR
        }
        return vectorProduct(a, b) { row, column -> dot(row, column, kernel) }
    }

    fun vectorProduct(a: List<*>, b: List<*>, dot: (List<*>, List<*>) -> Any?): Any? {
        if (a.isEmpty() || b.isEmpty()) return null
        val left = a.first()
        val right = b.first()
        fun numeric(v: Any?) = v is Number || intervalBoundsOrNull(v) != null
        if (left !is List<*> && !numeric(left) || right !is List<*> && !numeric(right)) return null
        val rows = if (left is List<*>) a.map { it as? List<*> ?: return null } else listOf(a)
        if (rows.any { it.size != b.size }) return null
        // Native multvecmat visits matrix elements column by column. With
        // zero output columns only the count of input rows is checked.
        val columns = if (right is List<*> && right.isEmpty()) emptyList() else if (right is List<*>) {
            val matrix = b.map { it as? List<*> ?: return null }
            if (matrix.any { it.size != right.size }) return null
            right.indices.map { j -> matrix.map { it[j] } }
        } else listOf(b)
        val product = rows.map { row -> columns.map { col -> dot(row, col) ?: return null } }
        return when {
            left !is List<*> && right !is List<*> -> product.first().first()
            left !is List<*> -> product.first()
            right !is List<*> -> product.map { it.first() }
            else -> product
        }
    }

    // OpenSCAD 2021 compares list elements as values. Newer min_max_arguments
    // validates every element before selecting a number, even for a singleton.
    internal val numericExtrema = (System.getenv("USVM_OPENSCAD_STANDARD") ?: "2021.01") != "2021.01"

    private fun extremum(name: String, args: List<Any?>): Any? {
        val values = if (args.size == 1 && args[0] is List<*>) args[0] as List<*>
        else if (args.all { it is Number }) args else return null
        if (numericExtrema && values.any { it !is Number }) return null
        var best = values.firstOrNull()
        val op = if (name == "min") "<" else ">"
        for (i in 1 until values.size) if (relation(op, values[i], best) == true) best = values[i]
        return best
    }

    // Interpolate in both orientations. A different contraction order must
    // not be mistaken for the non-fused result.
    private val fusedLookup by lazy {
        probeFusedRounding(
            "a=lookup(5,[[0,1],[7,3]]); b=lookup(2,[[0,3],[7,1]]); " +
                "x=2.4285714285714284; y=2.428571428571429; echo(a==x && b==x,a==y && b==x);"
        )
    }

    private fun lookup(key: Any?, table: Any?): Double? {
        val x = (key as? Number)?.toDouble()?.takeIf(Double::isFinite) ?: return null
        val rows = table as? List<*> ?: return null
        if (rows.isEmpty()) return null
        var lower: Pair<Double, Double>? = null
        var upper: Pair<Double, Double>? = null
        for ((index, raw) in rows.withIndex()) {
            val row = raw as? List<*>
            val k = (row?.getOrNull(0) as? Number)?.toDouble()
            val v = (row?.getOrNull(1) as? Number)?.toDouble()
            if (row?.size != 2 || k == null || v == null) {
                // OpenSCAD requires a valid initial pair and ignores malformed subsequent rows.
                if (index == 0) return null
                continue
            }
            // A NaN in the initial key prevents the native evaluator from bracketing any input.
            if (index == 0 && k.isNaN()) return Double.NaN
            if (k == x) return v
            if (k < x && (lower == null || k > lower.first)) lower = k to v
            if (k > x && (upper == null || k < upper.first)) upper = k to v
        }
        val left = lower ?: return upper?.second
        val right = upper ?: return left.second
        val fraction = (x - left.first) / (right.first - left.first)
        val high = right.second * fraction
        val low = left.second * (1.0 - fraction)
        val separate = high + low
        val fused = Math.fma(right.second, fraction, low)
        if (separate.toBits() == fused.toBits() &&
            separate.toBits() == Math.fma(left.second, 1.0 - fraction, high).toBits()) return separate
        return when (fusedLookup) {
            true -> fused
            false -> separate
            null -> throw UnsupportedOperationException("Cannot determine native lookup rounding")
        }
    }

    // children() tests the value tag, so it converts NaN even though
    // is_num(NaN) is false. Check the nonportable cast on the selected build.
    private val nanSelectsFirst by lazy {
        probeNativeChoice("module m(){children(0/0);} module n(){children([0/0]);} m() n() echo(false,true);")
    }

    private fun childSelector(value: Any?): Any? {
        if (value !is Number || !value.toDouble().isNaN()) return value
        if (nanSelectsFirst != true) throw UnsupportedOperationException("Unknown native children(NaN) conversion")
        return 0.0
    }

    // parent_module casts its argument independently of children and ordinary indexing.
    private val nanSelectsCurrentModule by lazy {
        probeNativeChoice("""module m(){x=parent_module(0/0); echo(is_undef(x),x=="m");} m();""")
    }

    private fun parentSelector(value: Any?): Any? {
        if (value !is Number || !value.toDouble().isNaN()) return value
        return when (nanSelectsCurrentModule) {
            true -> 0.0
            false -> null
            null -> throw UnsupportedOperationException("Unknown native parent_module(NaN) conversion")
        }
    }

    // Both search parameters are cast to unsigned int in OpenSCAD. Outside
    // the C++ conversion range the result depends on the compiler and target.
    private val saturatingSearch by lazy {
        probeNativeChoice("""
            table = [[5,1],[6,5]];
            low = [-1,-1.5,-5e9,-1/0,0/0];
            high = [4294967296,4294967297,1e100,1/0];
            bad = concat([for(i=low) if(search([5],table,1,i)!=[0]) i],
                         [for(i=high) if(search([5],table,1,i)!=[[]]) i]);
            ok = len(bad)==0 && search([5],table,1,1.5)==[1] &&
                 search([5],[5,5],-1)==[[0,1]] && search([5],[5,5],4294967297)==[[0,1]];
            echo(!ok,ok);
        """.trimIndent())
    }

    internal fun searchIndex(value: Double): Int {
        if (!(value > -1.0 && value < 4294967296.0) && saturatingSearch != true) {
            throw UnsupportedOperationException("Cannot determine native unsigned search conversion")
        }
        // All indices and match counts of a JVM list fit in Int.
        return value.toInt().coerceAtLeast(0)
    }

    private val stringifySearchCells = (System.getenv("USVM_OPENSCAD_STANDARD") ?: "2021.01") == "2021.01"

    // Legacy string searches compare the first character of the printed
    // cell. Modern versions skip cells whose value is not a string.
    private fun searchText(value: Any?): String? {
        if (!stringifySearchCells) return value as? String
        // Legacy builds can miss the first character of longer UTF-8 cells.
        // Restrict evaluation to short, predictable native representations.
        val span = intervalBoundsOrNull(value)
        val text = when {
            span != null -> render(span.lower).also {
                if (it != render(span.upper)) throw IntervalRefinement("Search cell formatting varies on the interval")
            }
            value is String -> value
            value == null || value is Boolean || value is Number -> render(value)
            value is List<*> && value.size <= 5 && value.all {
                it is Number && it.toDouble() in -999.0..999.0 && it.toDouble() == Math.rint(it.toDouble())
            } -> render(value)
            else -> throw UnsupportedOperationException("Unverified legacy search cell representation")
        }
        if (text.length > 15 || text.toByteArray(Charsets.UTF_8).size > 15) {
            throw UnsupportedOperationException("Long legacy search cell")
        }
        return text
    }

    internal fun search(args: List<Any?>, equal: (Any?, Any?) -> Boolean = ::equal): List<Any?>? {
        val needle = args.getOrNull(0)
        if (needle !is String && needle !is Number && needle !is List<*> && intervalBoundsOrNull(needle) == null) return null
        val haystack = args.getOrNull(1)
        val limit = if (args.size < 3) 1 else searchIndex((args[2] as? Number)?.toDouble() ?: 0.0)
        val column = searchIndex((args.getOrNull(3) as? Number)?.toDouble() ?: 0.0)
        val values = when (haystack) {
            is List<*> -> haystack
            is String -> if (needle is String) codePoints(haystack) else emptyList()
            else -> emptyList()
        }
        val needles = when (needle) {
            is String -> codePoints(needle)
            is List<*> -> needle
            else -> listOf(needle)
        }
        val result = mutableListOf<Any?>()
        for (key in needles) {
            val matches = mutableListOf<Double>()
            for ((i, entry) in values.withIndex()) {
                val found = when {
                    haystack is String && needle is String -> equal(key, entry)
                    needle is String && haystack is List<*> -> {
                        val row = entry as? List<*> ?: return emptyList()
                        if (column !in row.indices) return emptyList()
                        val text = searchText(row[column])
                        text != null && text.isNotEmpty() && key == index(text, 0)
                    }
                    column == 0 && equal(key, entry) -> true
                    entry is List<*> && column in entry.indices -> equal(key, entry[column])
                    else -> false
                }
                if (found) {
                    matches.add(i.toDouble())
                    if (limit > 0 && matches.size >= limit) break
                }
            }
            if (needle !is String && needle !is List<*>) return matches
            if (limit != 1) result.add(matches)
            else if (matches.isNotEmpty()) result.add(matches.first())
            else if (needle is List<*>) result.add(emptyList<Any?>())
        }
        return result
    }

    private fun vectorMember(vector: List<*>, key: Any?, swizzle: Boolean): Any? {
        if (key !is String || key.length !in 1..(if (swizzle) 4 else 1)) return null
        val alphabet = when {
            !swizzle -> "xyz"
            key.first() in "xyzw" -> "xyzw"
            else -> "rgba"
        }
        if (key.any { it !in alphabet }) return null
        if (key.length == 1) return vector.getOrNull(alphabet.indexOf(key.first()))
        return key.map { vector.getOrNull(alphabet.indexOf(it)) }
    }

    internal fun diagnosticType(value: Any?): String = when (value) {
        null -> "undefined"
        is Boolean -> "bool"
        is String -> "string"
        is Number -> "number"
        is List<*> -> "vector"
        is ScadObject -> "object"
        is Range -> "range"
        is FunctionValue -> "function"
        else -> throw UnsupportedOperationException("Cannot diagnose an internal value")
    }

    internal fun echoValue(value: Any?): JsonElement = when (value) {
        null -> JsonNull.INSTANCE
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Number -> if (value.toDouble().isFinite()) JsonPrimitive(value) else JsonObject().apply {
            addProperty("number", render(value))
        }
        is List<*> -> JsonArray().apply { value.forEach { add(echoValue(it)) } }
        is ScadObject -> JsonObject().apply {
            add("object", JsonObject().apply { for ((key, field) in value) add(key, echoValue(field)) })
        }
        is Range -> JsonObject().apply { add("range", echoValue(listOf(value.start, value.step, value.end))) }
        is FunctionValue -> JsonObject().apply { addProperty("function", render(value)) }
        else -> throw UnsupportedOperationException("Echo of an internal value")
    }

    private val displayPrecision = MathContext(6, RoundingMode.HALF_UP)

    fun render(value: Any?): String = when (value) {
        is FunctionValue -> value.display ?: throw UnsupportedOperationException("Closure lacks printable syntax")
        is ScadObject -> value.render()
        null -> "undef"
        is List<*> -> value.joinToString(", ", "[", "]") { if (it is String) "\"$it\"" else render(it) }
        is Range -> "[${render(value.start)} : ${render(value.step)} : ${render(value.end)}]"
        is Number -> {
            val n = value.toDouble()
            when {
                n.isNaN() -> "nan"
                n == Double.POSITIVE_INFINITY -> "inf"
                n == Double.NEGATIVE_INFINITY -> "-inf"
                n == 0.0 -> "0"
                else -> {
                    // Round the exact binary64 value, not its shortest decimal representation.
                    val decimal = BigDecimal(n, displayPrecision).stripTrailingZeros()
                    val exponent = decimal.precision() - decimal.scale() - 1
                    if (exponent in -5..5) decimal.toPlainString()
                    else decimal.scaleByPowerOfTen(-exponent).toPlainString() +
                        (if (exponent > 0) "e+" else "e") + exponent
                }
            }
        }
        else -> value.toString()
    }
}
