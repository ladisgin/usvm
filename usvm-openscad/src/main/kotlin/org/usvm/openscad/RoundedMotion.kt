package org.usvm.openscad

/** Exact sequence of monotone binary64 instructions on one input. The
 * sequence is part of the leaf key: two equal affine enclosures need not
 * round at the same inputs. Never turn separate instructions into an FMA. */
@ConsistentCopyVisibility
internal data class RoundedMotion private constructor(
    val input: RealInput,
    private val steps: List<Step>,
) {
    constructor(input: RealInput) : this(input, emptyList())

    private data class Step(val op: String, val k: Double) {
        fun apply(x: Double): Double = when (op) {
            "+" -> x + k
            "-" -> x - k
            "reverseMinus" -> k - x
            "*" -> x * k
            "/" -> x / k
            else -> error("Unsupported scalar operation")
        }
    }

    fun at(x: Double): Double = steps.fold(x) { value, step -> step.apply(value) }

    fun append(op: String, k: Double, constantFirst: Boolean = false): RoundedMotion? {
        if (steps.size >= 16 || !k.isFinite()) return null
        val operation = when (op) {
            "+", "*" -> op
            "-" -> if (constantFirst) "reverseMinus" else op
            "/" -> if (constantFirst || k == 0.0) return null else op
            else -> return null
        }
        val result = RoundedMotion(input, steps + Step(operation, k))
        // Facts can narrow the operand. A later search over the entire
        // original domain still requires finite endpoints at every step.
        return result.takeIf { it.at(input.domain.lower).isFinite() && it.at(input.domain.upper).isFinite() }
    }
}
