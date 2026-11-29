package org.usvm.openscad

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.MalformedInputException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PegAstReaderTest {
    // ast_to_json(getASTfromFile(..., process_includes=False)), with a portable origin.
    private val bushing = resource("bushing.peg.json")
    private val revision = "086f3463b7a870f6a7d53bee79a5f4eef119b374"

    @Test
    fun readsBushingDefaultsAndContractInSourceOrder() {
        val statements = PegAstReader.read(bushing, revision).statements
        assertEquals(4, statements.size)
        val defaults = statements.take(3).map {
            val assignment = assertIs<ScadStatement.Assignment>(it)
            assignment.name.name to assertIs<ScadExpression.IntegerLiteral>(assignment.value).value
        }
        assertEquals(listOf("outer" to 30L, "hole" to 12L, "height" to 10L), defaults)

        val assertion = assertIs<ScadStatement.Assert>(statements.last())
        val condition = assertIs<ScadExpression.LogicalAnd>(assertion.condition)
        val lower = assertIs<ScadExpression.LessThan>(condition.left)
        val upper = assertIs<ScadExpression.LessThan>(condition.right)
        assertEquals(0L, assertIs<ScadExpression.IntegerLiteral>(lower.left).value)
        assertEquals("hole", assertIs<ScadExpression.Identifier>(lower.right).name)
        assertEquals("hole", assertIs<ScadExpression.Identifier>(upper.left).name)
        assertEquals("outer", assertIs<ScadExpression.Identifier>(upper.right).name)
        assertEquals("THESIS_BUSHING_CONTRACT", assertIs<ScadExpression.StringLiteral>(assertion.message).value)
    }

    @Test
    fun mapsGuardAndUnsupportedGeometryToOriginalSource() {
        val assertion = assertIs<ScadStatement.Assert>(PegAstReader.read(bushing, revision).statements.last())
        assertEquals(SourcePosition("cases/bushing.scad", 4, 1, 36, 217), assertion.position)
        val source = resource(assertion.position.origin)
        val guard = assertion.condition.position
        assertEquals(SourcePosition("cases/bushing.scad", 4, 8, 43, 67), guard)
        assertEquals("0 < hole && hole < outer", source.substring(guard.startOffset, guard.endOffset))

        val geometry = assertIs<ScadStatement.Unsupported>(assertion.children.single())
        assertEquals("ModularCall", geometry.pegType)
        assertEquals(SourcePosition("cases/bushing.scad", 5, 5, 100, 217), geometry.position)
        val text = source.substring(geometry.position.startOffset, geometry.position.endOffset)
        assertTrue(text.startsWith("difference()"))
        assertTrue(text.endsWith("}"))
    }

    @Test
    fun preservesUnknownExpressionAtItsUseSite() {
        val json = bushing.replaceFirst("\"LessThanOp\"", "\"FutureOperator\"")
        val assertion = assertIs<ScadStatement.Assert>(PegAstReader.read(json, revision).statements.last())
        val guard = assertIs<ScadExpression.LogicalAnd>(assertion.condition)
        val unknown = assertIs<ScadExpression.Unsupported>(guard.left)
        assertEquals("FutureOperator", unknown.pegType)
        assertEquals(SourcePosition("cases/bushing.scad", 4, 8, 43, 51), unknown.position)
        assertIs<ScadExpression.LessThan>(guard.right)
    }

    @Test
    fun keepsIncludeAndUsePathsAndPositions() {
        val statements = PegAstReader.read(resource("libraries.peg.json"), revision).statements
        assertEquals(2, statements.size)
        val include = assertIs<ScadStatement.Include>(statements[0])
        val use = assertIs<ScadStatement.Use>(statements[1])
        assertEquals("lib/util.scad", include.path.value)
        assertEquals("lib/math.scad", use.path.value)
        assertEquals(SourcePosition("entry.scad", 1, 1, 0, 23), include.path.position)
        assertEquals(SourcePosition("entry.scad", 2, 1, 24, 43), use.path.position)
    }

    @Test
    fun readsBothHistoricalGetMinRadDeclarations() {
        // Each fixture is the PEG export of the single declaration extracted from the corresponding YAPP revision.
        for (variant in listOf("buggy", "fixed")) {
            val json = resource("getMinRad.$variant.peg.json")
            val function = assertIs<ScadStatement.Function>(PegAstReader.read(json, revision).statements.single())
            assertEquals("getMinRad", function.name.name)
            assertEquals(listOf("p1", "wall"), function.parameters.map { it.name })
            assertEquals("getMinRad.$variant.scad", function.position.origin)

            val body = assertIs<ScadExpression.Conditional>(function.body)
            val below = assertIs<ScadExpression.LessThan>(body.condition)
            assertEquals("p1", assertIs<ScadExpression.Identifier>(below.left).name)
            assertEquals("wall", assertIs<ScadExpression.Identifier>(below.right).name)
            assertEquals(1L, assertIs<ScadExpression.IntegerLiteral>(body.thenBranch).value)
            val fallback = if (variant == "fixed") {
                val boundary = assertIs<ScadExpression.Conditional>(body.elseBranch)
                val equal = assertIs<ScadExpression.Equal>(boundary.condition)
                assertEquals("p1", assertIs<ScadExpression.Identifier>(equal.left).name)
                assertEquals("wall", assertIs<ScadExpression.Identifier>(equal.right).name)
                assertEquals("p1", assertIs<ScadExpression.Identifier>(boundary.thenBranch).name)
                boundary.elseBranch
            } else {
                body.elseBranch
            }
            val subtraction = assertIs<ScadExpression.Subtract>(fallback)
            assertEquals("p1", assertIs<ScadExpression.Identifier>(subtraction.left).name)
            assertEquals("wall", assertIs<ScadExpression.Identifier>(subtraction.right).name)
        }
    }

    @Test
    fun distinguishesDefaultedAndMalformedParameters() {
        val json = resource("getMinRad.buggy.peg.json")
        val position = """{"origin":"f.scad","line":1,"column":1,"start_offset":0,"end_offset":1}"""
        val withDefault = json.replaceFirst(
            "\"default\": null",
            """"default": {"_type":"NumberLiteral","_position":$position,"val":0}""",
        )
        val statement = PegAstReader.read(withDefault, revision).statements.single()
        assertIs<ScadStatement.Unsupported>(statement)
        assertTrue(statement.reason.contains("p1"))
        val malformed = json.replaceFirst("\"default\": null,", "")
        assertFailsWith<PegAstException> { PegAstReader.read(malformed, revision) }
    }

    @Test
    fun enforcesExactIntegerProfileForPegNumbers() {
        fun value(literal: String): ScadExpression {
            val json = bushing.replaceFirst("30.0", literal)
            val assignment = assertIs<ScadStatement.Assignment>(PegAstReader.read(json, revision).statements.first())
            return assignment.value
        }

        for (limit in listOf(-9007199254740992L, 9007199254740992L)) {
            assertEquals(limit, assertIs<ScadExpression.IntegerLiteral>(value("$limit.0")).value)
        }
        for (outsideProfile in listOf("0.5", "9007199254740993", "-9007199254740993")) {
            assertIs<ScadExpression.Unsupported>(value(outsideProfile))
        }
    }

    @Test
    fun rejectsUnknownRevision() {
        assertFailsWith<PegAstException> { PegAstReader.read(bushing, "unrecognized") }
    }

    @Test
    fun rejectsMalformedJsonEvenInUnreadFields() {
        for (invalid in listOf(
            bushing.replaceFirst("\"line\": 1", "\"line\": +1"),
            bushing.replaceFirst("cases/bushing.scad", "cases/\nbushing.scad"),
            bushing.replaceFirst("\"_type\":", "\"extra\": bare, \"_type\":"),
            bushing + " []",
        )) {
            assertFailsWith<PegAstException> { PegAstReader.read(invalid, revision) }
        }
    }

    @Test
    fun rejectsMalformedUtf8InSourcePath(@TempDir directory: Path) {
        val bytes = bushing.toByteArray()
        bytes[bushing.indexOf("cases/bushing.scad")] = 0xff.toByte()
        val file = Files.write(directory.resolve("bad.peg.json"), bytes)
        assertFailsWith<MalformedInputException> { PegAstReader.read(file, revision) }
    }

    @Test
    fun rejectsMissingParserResultMalformedJsonAndInvalidKnownNodes() {
        for (invalid in listOf(
            "null",
            "[",
            "{}",
            bushing.replaceFirst("\"start_offset\": 0", "\"start_offset\": -1"),
            bushing.replaceFirst("\"val\": 30.0", "\"val\": \"30.0\""),
            bushing.replaceFirst("\"left\":", "\"missing_operand\":"),
        )) {
            assertFailsWith<PegAstException> { PegAstReader.read(invalid, revision) }
        }
    }

    private fun resource(path: String): String =
        requireNotNull(javaClass.getResource("/$path")).readText()
}
