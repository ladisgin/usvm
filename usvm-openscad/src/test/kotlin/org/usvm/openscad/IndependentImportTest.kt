package org.usvm.openscad

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class IndependentImportTest {
    private val key = "ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb.stl"
    private val assets = JsonObject().apply { addProperty(key, "YQ==") }

    private fun program(goal: String) = JsonParser.parseString(
        """{"inputs":{},"goal":$goal,"idealCsgContract":{"kind":"nonempty","dimension":3}}"""
    ).asJsonObject

    @Test
    fun importInstructionsRequireSpatialAnalysis() {
        for (node in listOf(
            """["missing_import","missing",{}]""",
            """["missing_import","missing",{},"part.stl"]""",
            """["computed_import",["lit","part.svg"],{}]""",
        )) {
            val ir = program(node)
            validateMachineIr(ir)
            ir.remove("idealCsgContract")
            assertFailsWith<IllegalArgumentException> { validateMachineIr(ir) }
        }
    }

    @Test
    fun validateTheExpressionAndSourceEvenBeforeExecution() {
        for (node in listOf(
            """["computed_import",["invalid"],{}]""",
            """["computed_import",["lit","part.stl"],false]""",
            """["computed_import",["lit","part.stl"],{},"other.stl"]""",
            """["missing_import","error",{},false]""",
            """["missing_import","error",{},"x\u0000.stl"]""",
            """["missing_import","error",{},"no.bad"]""",
        )) assertFailsWith<IllegalArgumentException> { validateMachineIr(program(node)) }
    }

    @Test
    fun tableRequiresAnExplicitMatchingProfile() {
        val ir = program("""["computed_import",["lit","part.stl"],{},{"part.stl":"$key"}]""")
        ir.add("dxfAssets", assets)
        assertFailsWith<IllegalArgumentException> { validateMachineIr(ir) }
    }

    @Test
    fun validateTableBoundsNamesAndReferences() {
        val table = JsonObject()
        assertFailsWith<IllegalArgumentException> { validateComputedStlTable(table, assets) }
        repeat(256) {
            table.addProperty("../part $it.STL", key)
            table.addProperty("./../part $it.STL", key)
        }
        validateComputedStlTable(table, assets)
        table.addProperty("extra.stl", key)
        assertFailsWith<IllegalArgumentException> { validateComputedStlTable(table, assets) }
        for (file in listOf("/part.stl", "bad\u0000.stl", "part.svg")) {
            val bad = JsonObject().apply { addProperty(file, key) }
            assertFailsWith<IllegalArgumentException> { validateComputedStlTable(bad, assets) }
        }
        val files = JsonObject().apply { addProperty("part.stl", key) }
        assertFailsWith<IllegalArgumentException> { validateComputedStlTable(files, JsonObject()) }
        for (badKey in listOf("part.stl", key.uppercase(), key.replace(".stl", ".svg"))) {
            files.addProperty("part.stl", badKey)
            val embedded = JsonObject().apply { addProperty(badKey, "YQ==") }
            assertFailsWith<IllegalArgumentException> { validateComputedStlTable(files, embedded) }
        }
        files.addProperty("part.stl", 1)
        assertFailsWith<IllegalArgumentException> { validateComputedStlTable(files, assets) }
    }

    @Test
    fun onlyExplicitSpellingsCanSelectTheAsset() {
        val source = JsonObject()
        val files = JsonObject().apply { addProperty("../part.stl", key) }
        assertEquals(ComputedStl(key), resolveComputedImport("../part.stl", source, files))
        assertIs<MissingImport>(resolveComputedImport("../part.stl", source, null))
        for (file in listOf(key, "part.stl", "./../part.stl", "../Part.stl", "../part.svg")) {
            val missing = assertIs<MissingImport>(resolveComputedImport(file, source, files))
            assertEquals(file, missing.file)
            assertEquals(source, missing.source)
        }
    }

    @Test
    fun preserveComputedMarkerAndSerializeOnlyTheEmbeddedKey() {
        val engine = GeometryExecution(8, 1, mapOf(key to byteArrayOf(97))) { source, _ ->
            assertEquals("import(file=\"$key\");\n", source)
            true
        }
        fun part(value: Any, operator: String = "import") =
            engine.node(listOf(operator, listOf("file"), listOf(value), emptyList<Any>()))
        val computed = part(ComputedStl(key))
        assertNotEquals(part(key), computed)
        assertTrue(engine.check(listOf("nonempty", computed)))
        assertFailsWith<UnsupportedOperationException> { part(ComputedStl("other.stl")) }
        assertFailsWith<UnsupportedOperationException> { part(ComputedStl(key), "surface") }
        assertFailsWith<UnsupportedOperationException> {
            engine.node(listOf("import", listOf("file", "id"), listOf(key, ComputedStl(key)), emptyList<Any>()))
        }
    }

    @Test
    fun rejectInvalidComputedNamesAtTheirOwnSourceLocation() {
        for (value in listOf("null", "1", "\"\"", "\"x\\u0000.stl\"")) {
            val report = CorpusMachine.analyze(program("""["computed_import",["lit",$value],{"line":12}]"""))
            assertEquals("inconclusive", report["status"].asString)
            assertEquals("Expected an import filename", report["reason"].asString)
            assertEquals(12, report["source"].asJsonObject["line"].asInt)
        }
    }
}
