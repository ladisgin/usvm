package org.usvm.openscad

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModernValuesTest {
    private fun op(name: String, vararg args: Any?) = ValueOperations.apply(name, args.toList())

    private fun analyze(goal: String, inputs: String = "{}", functions: String = "{}") =
        CorpusMachine.analyze(JsonParser.parseString(
            """{"inputs":$inputs,"goal":$goal,"functions":$functions}"""
        ).asJsonObject)

    @Test
    fun bitwiseUsesTruncatedSignedOperandsAndDoesNotMaskInvalidShifts() {
        assertEquals(-2.0, op("~", 1.75))
        assertEquals(4.0, op("&", 12.5, 5.75))
        assertEquals(13.0, op("|", 12, 5))
        assertEquals(-2.0, op(">>", -3.5, 1.75))
        assertEquals(-1.0, op(">>", -2, 63))
        assertEquals(Long.MIN_VALUE.toDouble(), op("<<", 1, 63))
        assertEquals(0.0, op("<<", -2, 63))
        assertEquals(-2.0, op("<<", -2, -0.5))
        for (name in listOf("<<", ">>")) {
            assertNull(op(name, 2, -1))
            assertNull(op(name, 2, 64))
        }
        assertNull(op("~", true))
        assertNull(op("&", 1, "a"))
        assertFailsWith<UnsupportedOperationException> { op("~", -Long.MIN_VALUE.toDouble()) }
        assertFailsWith<UnsupportedOperationException> { op("~", Double.NaN) }
        assertEquals("candidate", analyze("""["op","==",["op","&",["var","x"],["lit",1]],["lit",0]]""",
            """{"x":[0,1,2]}""")["status"].asString)
    }

    @Test
    fun experimentalSwizzlesKeepObjectsAndRangesAsOrdinaryMembers() {
        val v = listOf(1, 2, 3, 4)
        assertNull(op("member", v, "w"))
        assertNull(op("member", v, "rg"))
        assertEquals(4, op("swizzle", v, "w"))
        assertEquals(listOf(2, 1, 1, 3), op("swizzle", v, "grrb"))
        assertEquals(listOf(1, null), op("swizzle", listOf(1), "xw"))
        for (bad in listOf("", "xa", "xyzwx", "RGBA", "bad")) assertNull(op("swizzle", v, bad))
        assertEquals(9, op("swizzle", op("object", "xy", 9), "xy"))
        assertEquals(2.0, op("swizzle", op("range", 1, 2, 3), "step"))
    }

    @Test
    fun optionalErrorToleranceRoundsUpToMultiplesOfFourUnlessFnWins() {
        assertEquals(30.0, op("fragments", 10, 0, 12, 2))
        assertEquals(30.0, op("fragments", 10, 0, 12, 2, null))
        assertEquals(30.0, op("fragments", 10, 0, 12, 2, -1))
        assertEquals(24.0, op("fragments", 10, 0, 12, 2, 0.1))
        assertEquals(8.0, op("fragments", 10, 0, 12, 2, 100))
        assertEquals(7.0, op("fragments", 10, 7, 12, 2, 0.1))
    }

    @Test
    fun randomLengthDoesNotDrawSamplesAndUsesTheSelectedLimit() {
        assertEquals(2.0, op("rands_length", 0, 1, -2.9))
        assertEquals(1.0, op("rands_length", 0, 1, Double.NaN))
        assertNull(op("rands_length", true, 1, 2))
        assertEquals(999999.0, op("rands_dev_length", 0, 1, 999999.5, 42))
        assertEquals(1000000.0, op("rands_length", 0, 1, 1000000, 42))
        assertNull(op("rands_dev_length", 0, 1, -1000000))
        assertNull(op("rands_dev", 0, 1, 1000000, 42))
        assertFailsWith<UnsupportedOperationException> { op("rands_dev", 0, 1, 999999, 42) }
        assertFailsWith<UnsupportedOperationException> { op("rands_dev", 0, 1, 2) }
    }

    @Test
    fun objectMembersPreserveOrderAndUndefinedFields() {
        val x = op("object", "a", 1, "b", null)
        val y = op("object", "b", null, "a", 1)
        assertEquals(true, op("==", x, y))
        assertEquals(true, op("is_object", x))
        assertEquals(false, op("is_list", x))
        assertEquals(true, op("has_key", x, "b"))
        assertEquals(false, op("has_key", x, "c"))
        assertEquals(1, op("member", x, "a"))
        assertEquals(1, op("index", x, "a"))
        assertNull(op("index", x, 0))
        assertNull(op("has_key", x, true))
        assertFalse(ValueOperations.truth(op("object")))
        assertTrue(ValueOperations.truth(x))
        assertEquals(listOf("a", "b"), ValueOperations.iterate(x))
        assertEquals(listOf("b", "a"), ValueOperations.iterate(y))
        assertEquals(listOf(x), op("each", x))
        val d = DecisionDiagrams(listOf(2), 10)
        assertTrue(d.constant(x) != d.constant(y))
        assertEquals("{ a : 1, b : undef }", op("str", x))
        assertEquals("{ }", op("str", op("object")))
        assertEquals(JsonParser.parseString("""{"object":{"a":1,"b":null}}"""), ValueOperations.echoValue(x))
        val updated = op("object", null, x, null, listOf(listOf("a"), listOf("x-y", "z")), "a", 3)
        assertEquals("{ b : undef, \"x-y\" : \"z\", a : 3 }", op("str", updated))
        assertEquals(3.0, op("len", updated))
        assertEquals(2.0, op("len", x))
        assertNull(op("object", null, listOf(listOf(1, 2))))
        assertNull(op("object", null, listOf(listOf("x", 2, 3))))
    }

    @Test
    fun echoPreservesObjectOrderAcrossEqualValues() {
        val ir = JsonParser.parseString("""{"inputs":{"x":[[["a",1],["b",null]],[["b",null],["a",1]]]},
            "observeEcho":true,"goal":["echo",{},[[null,["op","object",["lit",null],["var","x"]]]],["lit",true]]}""")
        val events = CorpusMachine.analyze(ir.asJsonObject).getAsJsonArray("echoEvents")
        val orders = events.map {
            it.asJsonObject.getAsJsonArray("arguments")[0].asJsonObject.getAsJsonObject("value")
                .getAsJsonObject("object").keySet().toList()
        }
        assertEquals(listOf(listOf("a", "b"), listOf("b", "a")), orders)
    }

    @Test
    fun invalidSourceStopsConstructorOnlyOnFailingPaths() {
        val goal = """["op","is_undef",["op","object",["lit",null],["var","x"],
            ["lit","y"],["assert",["op","is_list",["var","x"]],["lit",1]]]]"""
        val report = analyze(goal, """{"x":[42,[]]}""")
        assertEquals("candidate", report["status"].asString)
        assertEquals("postcondition", report["reason"].asString)
        assertEquals("[]", report["inputs"].asJsonObject["x"].toString())
        assertFailsWith<IllegalArgumentException> { analyze("""["op","object",["lit","label"]]""") }
        assertFailsWith<IllegalArgumentException> { analyze("""["op","object",["lit",1],["lit",0]]""") }
    }

    @Test
    fun copiedMethodsSeeTheirOwnReceiverEvenWhenDetached() {
        val functions = """{"get":{"params":[["this",["assert",["lit",false],["lit",0]]]],
            "body":["op","member",["var","this"],["lit","x"]]}}"""
        val goal = """["let",[
            ["a",["op","object",["lit","x"],["var","x"],["lit","f"],["closure","get"]]],
            ["b",["op","object",["lit",null],["var","a"],["lit","x"],["lit",3]]],
            ["f",["op","member",["var","a"],["lit","f"]]],
            ["g",["op","member",["var","b"],["lit","f"]]]],
            ["op","==",["vec",["invoke",["var","f"],[]],["invoke",["var","g"],[]],
                ["op","==",["var","f"],["var","g"]],["op","==",["var","f"],["var","f"]]],
                ["vec",["var","x"],["lit",3],["lit",false],["lit",true]]]]"""
        val report = analyze(goal, """{"x":[1,2]}""", functions)
        assertEquals("no_violation", report["status"].asString, report.toString())
    }
}
