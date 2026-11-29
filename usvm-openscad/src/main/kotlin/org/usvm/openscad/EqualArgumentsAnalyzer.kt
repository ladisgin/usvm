package org.usvm.openscad

import io.ksmt.KContext
import io.ksmt.expr.KExpr
import io.ksmt.expr.KInt32NumExpr
import io.ksmt.expr.KInt64NumExpr
import io.ksmt.expr.KIntBigNumExpr
import io.ksmt.solver.KModel
import io.ksmt.solver.KSolverStatus
import io.ksmt.solver.z3.KZ3Solver
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KIntSort
import kotlin.time.Duration.Companion.milliseconds

sealed interface EqualArgumentsResult {
    data class Candidate(
        val first: Long,
        val second: Long,
        val result: Long,
        val position: SourcePosition,
    ) : EqualArgumentsResult

    object NoViolation : EqualArgumentsResult
    data class Unsupported(val reason: String, val position: SourcePosition?) : EqualArgumentsResult
    data class Unknown(val reason: String) : EqualArgumentsResult
}

private const val EXACT_INT_LIMIT = 1L shl 53
private val exactIntegers = -EXACT_INT_LIMIT..EXACT_INT_LIMIT

/** Checks first == second implies f(first, second) == second in the given integer domains. */
object EqualArgumentsAnalyzer {
    const val SOLVER_TIMEOUT_MS = 5_000L

    fun analyze(
        program: ScadProgram,
        functionName: String,
        first: LongRange,
        second: LongRange,
    ): EqualArgumentsResult {
        val function = program.statements.singleOrNull() as? ScadStatement.Function
            ?: return EqualArgumentsResult.Unsupported(
                "Expected one isolated function declaration", program.statements.firstOrNull()?.position,
            )
        if (function.name.name != functionName || function.parameters.size != 2) {
            return EqualArgumentsResult.Unsupported(
                "Expected a two-parameter function named $functionName", function.position,
            )
        }
        if (function.parameters[0].name == function.parameters[1].name) {
            return EqualArgumentsResult.Unsupported("Duplicate function parameter", function.position)
        }
        if (listOf(first, second).any { it.isEmpty() || it.first !in exactIntegers || it.last !in exactIntegers }) {
            return EqualArgumentsResult.Unsupported("Expected nonempty domains in the exact integer profile", null)
        }

        return KContext().use { ctx ->
            val a = IntTerm(ctx.mkConst("first", ctx.intSort), first)
            val b = IntTerm(ctx.mkConst("second", ctx.intSort), second)
            val bindings = mapOf(function.parameters[0].name to a, function.parameters[1].name to b)
            val result = try {
                FunctionBody(ctx, bindings).integer(function.body).expression
            } catch (error: UnsupportedBody) {
                return@use error.outcome
            }

            KZ3Solver(ctx).use { solver ->
                for (arg in listOf(a, b)) {
                    solver.assert(ctx.mkArithGe(arg.expression, ctx.mkIntNum(arg.range.first)))
                    solver.assert(ctx.mkArithLe(arg.expression, ctx.mkIntNum(arg.range.last)))
                }
                solver.assert(ctx.mkEq(a.expression, b.expression))
                solver.assert(ctx.mkNot(ctx.mkEq(result, b.expression)))
                when (solver.check(timeout = SOLVER_TIMEOUT_MS.milliseconds)) {
                    KSolverStatus.UNSAT -> EqualArgumentsResult.NoViolation
                    KSolverStatus.UNKNOWN -> EqualArgumentsResult.Unknown(solver.reasonOfUnknown())
                    KSolverStatus.SAT -> solver.model().use { model ->
                        EqualArgumentsResult.Candidate(
                            model.valueOf(a.expression), model.valueOf(b.expression),
                            model.valueOf(result), function.body.position,
                        )
                    }
                }
            }
        }
    }
}

private fun KModel.valueOf(expression: KExpr<KIntSort>): Long = when (val n = eval(expression, isComplete = true)) {
    is KInt32NumExpr -> n.value.toLong()
    is KInt64NumExpr -> n.value
    is KIntBigNumExpr -> n.value.longValueExact()
    else -> error("Expected an integer numeral in the Z3 model, got $n")
}

private data class IntTerm(val expression: KExpr<KIntSort>, val range: LongRange)

private class UnsupportedBody(val outcome: EqualArgumentsResult.Unsupported) : Exception()

private class FunctionBody(private val ctx: KContext, private val bindings: Map<String, IntTerm>) {
    fun integer(node: ScadExpression): IntTerm = when (node) {
        is ScadExpression.IntegerLiteral -> {
            if (node.value !in exactIntegers) unsupported(node, "Literal outside the exact integer profile")
            IntTerm(ctx.mkIntNum(node.value), node.value..node.value)
        }
        is ScadExpression.Identifier -> bindings[node.name] ?: unsupported(node, "Unbound name ${node.name}")
        is ScadExpression.Subtract -> {
            val left = integer(node.left)
            val right = integer(node.right)
            // Both operands are within ±2^53, so the interval endpoints also fit in Long.
            val range = (left.range.first - right.range.last)..(left.range.last - right.range.first)
            if (range.first !in exactIntegers || range.last !in exactIntegers) {
                unsupported(node, "Subtraction can leave the exact integer profile")
            }
            IntTerm(ctx.mkArithSub(left.expression, right.expression), range)
        }
        is ScadExpression.Conditional -> {
            val condition = boolean(node.condition)
            val left = integer(node.thenBranch)
            val right = integer(node.elseBranch)
            val range = minOf(left.range.first, right.range.first)..maxOf(left.range.last, right.range.last)
            IntTerm(ctx.mkIte(condition, left.expression, right.expression), range)
        }
        else -> unsupported(node, "Expected an integer expression")
    }

    private fun boolean(node: ScadExpression): KExpr<KBoolSort> = when (node) {
        is ScadExpression.Equal -> ctx.mkEq(integer(node.left).expression, integer(node.right).expression)
        is ScadExpression.LessThan -> ctx.mkArithLt(integer(node.left).expression, integer(node.right).expression)
        else -> unsupported(node, "Expected an integer comparison")
    }

    private fun unsupported(node: ScadExpression, reason: String): Nothing {
        val detail = if (node is ScadExpression.Unsupported) "${node.pegType}: ${node.reason}" else reason
        throw UnsupportedBody(EqualArgumentsResult.Unsupported(detail, node.position))
    }
}
