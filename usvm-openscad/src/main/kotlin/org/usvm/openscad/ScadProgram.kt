package org.usvm.openscad

/** PEG uses one-based lines and columns and a half-open range of Unicode code point offsets. */
data class SourcePosition(
    val origin: String,
    val line: Int,
    val column: Int,
    val startOffset: Int,
    val endOffset: Int,
)

data class ScadProgram(val statements: List<ScadStatement>)

sealed interface ScadStatement {
    val position: SourcePosition

    data class Assignment(
        val name: ScadExpression.Identifier,
        val value: ScadExpression,
        override val position: SourcePosition,
    ) : ScadStatement

    data class Function(
        val name: ScadExpression.Identifier,
        val parameters: List<ScadExpression.Identifier>,
        val body: ScadExpression,
        override val position: SourcePosition,
    ) : ScadStatement

    data class Assert(
        val condition: ScadExpression,
        val message: ScadExpression?,
        val children: List<ScadStatement>,
        override val position: SourcePosition,
    ) : ScadStatement

    data class Include(val path: ScadExpression.StringLiteral, override val position: SourcePosition) : ScadStatement
    data class Use(val path: ScadExpression.StringLiteral, override val position: SourcePosition) : ScadStatement

    /** Execution reaching this statement requires semantics outside the supported profile. */
    data class Unsupported(
        val pegType: String,
        override val position: SourcePosition,
        val reason: String = "Unsupported statement type",
    ) : ScadStatement
}

sealed interface ScadExpression {
    val position: SourcePosition

    data class IntegerLiteral(val value: Long, override val position: SourcePosition) : ScadExpression
    data class StringLiteral(val value: String, override val position: SourcePosition) : ScadExpression
    data class Identifier(val name: String, override val position: SourcePosition) : ScadExpression

    data class LessThan(
        val left: ScadExpression,
        val right: ScadExpression,
        override val position: SourcePosition,
    ) : ScadExpression

    data class Equal(
        val left: ScadExpression,
        val right: ScadExpression,
        override val position: SourcePosition,
    ) : ScadExpression

    data class Subtract(
        val left: ScadExpression,
        val right: ScadExpression,
        override val position: SourcePosition,
    ) : ScadExpression

    data class Conditional(
        val condition: ScadExpression,
        val thenBranch: ScadExpression,
        val elseBranch: ScadExpression,
        override val position: SourcePosition,
    ) : ScadExpression

    data class LogicalAnd(
        val left: ScadExpression,
        val right: ScadExpression,
        override val position: SourcePosition,
    ) : ScadExpression

    data class Unsupported(
        val pegType: String,
        override val position: SourcePosition,
        val reason: String = "Unsupported expression type",
    ) : ScadExpression
}
