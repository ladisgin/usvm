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
