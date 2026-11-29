package org.usvm.openscad

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path

class PegAstException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/** Reads the positional node array emitted by BelfrySCAD's ast_to_json with process_includes=False. */
object PegAstReader {
    const val PARSER_REVISION = "086f3463b7a870f6a7d53bee79a5f4eef119b374"
    private val gson = GsonBuilder().setStrictness(Strictness.STRICT).create()

    /** Reads a UTF-8 export, reporting I/O and encoding errors to the caller. */
    fun read(path: Path, parserRevision: String): ScadProgram =
        Files.newBufferedReader(path).use { read(it.readText(), parserRevision) }

    /** The caller supplies the revision of the producer because the JSON contains no version field. */
    fun read(json: String, parserRevision: String): ScadProgram {
        if (parserRevision != PARSER_REVISION) {
            throw PegAstException("Unsupported PEG parser revision: $parserRevision")
        }
        val document = try {
            gson.fromJson(json, JsonElement::class.java)
        } catch (error: JsonParseException) {
            throw PegAstException("Invalid PEG JSON: ${error.message}", error)
        }
        if (document is JsonNull) throw PegAstException("PEG parser returned null instead of an AST")
        val statements = document as? JsonArray ?: throw PegAstException("Expected an array of PEG statements")
        return ScadProgram(statements.mapIndexed { i, node -> PegNode(node, "statements[$i]").statement() })
    }
}

private const val SIGNIFICAND_BITS = 53
private val exactIntegerLimit = BigDecimal.valueOf(1L shl SIGNIFICAND_BITS)

private class PegNode(element: JsonElement, private val path: String) {
    private val fields = element as? JsonObject ?: throw PegAstException("$path: expected an object")
    private val type = fields.string("_type", path).ifBlank { throw PegAstException("$path: missing node type") }
    private val position = fields.position(path)

    fun statement(): ScadStatement = when (type) {
        "Assignment" -> ScadStatement.Assignment(child("name").identifier(), child("expr").expression(), position)
        "FunctionDeclaration" -> function()
        "ModularAssert" -> assertion()
        "IncludeStatement" -> ScadStatement.Include(child("filepath").stringLiteral(), position)
        "UseStatement" -> ScadStatement.Use(child("filepath").stringLiteral(), position)
        else -> ScadStatement.Unsupported(type, position)
    }

    private fun function(): ScadStatement {
        val name = child("name").identifier()
        val body = child("expr").expression()
        val parameters = children("parameters").map { parameter ->
            if (parameter.type != "ParameterDeclaration") {
                return ScadStatement.Unsupported(type, position, "Unsupported parameter type: ${parameter.type}")
            }
            val identifier = parameter.child("name").identifier()
            val default = parameter.fields["default"] ?: throw PegAstException("${parameter.path}.default: missing field")
            if (default !is JsonNull) {
                parameter.child("default").expression()
                return ScadStatement.Unsupported(type, position, "Default value for parameter ${identifier.name}")
            }
            identifier
        }
        if (parameters.distinctBy { it.name }.size != parameters.size) {
            return ScadStatement.Unsupported(type, position, "Repeated parameter name")
        }
        return ScadStatement.Function(name, parameters, body, position)
    }

    private fun assertion(): ScadStatement {
        val arguments = children("arguments")
        val body = children("children").map { it.statement() }
        if (arguments.size !in 1..2 || arguments.any { it.type != "PositionalArgument" }) {
            return ScadStatement.Unsupported(type, position, "Expected a positional condition and optional message")
        }
        return ScadStatement.Assert(
            condition = arguments.first().child("expr").expression(),
            message = arguments.getOrNull(1)?.child("expr")?.expression(),
            children = body,
            position = position,
        )
    }

    private fun expression(): ScadExpression = when (type) {
        "NumberLiteral" -> numberLiteral()
        "StringLiteral" -> stringLiteral()
        "Identifier" -> identifier()
        "LessThanOp" -> ScadExpression.LessThan(child("left").expression(), child("right").expression(), position)
        "EqualityOp" -> ScadExpression.Equal(child("left").expression(), child("right").expression(), position)
        "SubtractionOp" -> ScadExpression.Subtract(child("left").expression(), child("right").expression(), position)
        "TernaryOp" -> ScadExpression.Conditional(
            child("condition").expression(),
            child("true_expr").expression(),
            child("false_expr").expression(),
            position,
        )
        "LogicalAndOp" -> ScadExpression.LogicalAnd(child("left").expression(), child("right").expression(), position)
        else -> ScadExpression.Unsupported(type, position)
    }

    private fun numberLiteral(): ScadExpression {
        val token = fields["val"] as? JsonPrimitive
        if (token == null || !token.isNumber) {
            throw PegAstException("$path.val: expected a JSON number")
        }
        val decimal = token.asString.toBigDecimalOrNull()
        if (decimal == null || decimal.abs() > exactIntegerLimit || decimal.stripTrailingZeros().scale() > 0) {
            val reason = "Number outside the exact integer profile: ${token.asString}"
            return ScadExpression.Unsupported(type, position, reason)
        }
        return ScadExpression.IntegerLiteral(decimal.longValueExact(), position)
    }

    private fun identifier(): ScadExpression.Identifier {
        if (type != "Identifier") throw PegAstException("$path: expected Identifier, found $type")
        val name = fields.string("name", path)
        if (name.isBlank()) throw PegAstException("$path.name: expected a non-empty identifier")
        return ScadExpression.Identifier(name, position)
    }

    private fun stringLiteral(): ScadExpression.StringLiteral {
        if (type != "StringLiteral") throw PegAstException("$path: expected StringLiteral, found $type")
        return ScadExpression.StringLiteral(fields.string("val", path), position)
    }

    private fun child(key: String): PegNode {
        val value = fields[key] ?: throw PegAstException("$path.$key: missing node")
        return PegNode(value, "$path.$key")
    }

    private fun children(key: String): List<PegNode> {
        val array = fields[key] as? JsonArray ?: throw PegAstException("$path.$key: expected an array")
        return array.mapIndexed { i, value -> PegNode(value, "$path.$key[$i]") }
    }
}

private fun JsonObject.string(key: String, path: String): String {
    val token = this[key] as? JsonPrimitive
    if (token == null || !token.isString) throw PegAstException("$path.$key: expected a string")
    return token.asString
}

private fun JsonObject.position(nodePath: String): SourcePosition {
    val path = "$nodePath._position"
    val fields = this["_position"] as? JsonObject ?: throw PegAstException("$path: expected a source position")
    fun coordinate(key: String, minimum: Int): Int {
        val token = fields[key] as? JsonPrimitive
        val value = token?.takeIf { it.isNumber }?.asString?.toIntOrNull()
        if (value == null || value < minimum) throw PegAstException("$path.$key: expected an integer >= $minimum")
        return value
    }
    val origin = fields.string("origin", path)
    if (origin.isBlank()) throw PegAstException("$path.origin: expected a source name")
    val start = coordinate("start_offset", 0)
    return SourcePosition(
        origin = origin,
        line = coordinate("line", 1),
        column = coordinate("column", 1),
        startOffset = start,
        endOffset = coordinate("end_offset", start),
    )
}
