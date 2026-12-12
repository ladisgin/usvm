package org.usvm.openscad

import com.google.gson.JsonParser
import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class BatchSplitsTest {
    private fun op(name: String, vararg args: Any?): Any? =
        intervalOperation(name, args.toList(), IntervalRealTheory, OrderFacts())

    @Test
    fun replayFindsAllFourNestedQuantizationTransitionsAndStopsAtEightCuts() {
        DiscreteRangeHints.withTracking(maxCuts = 100) {
            val r = AffineValue.input("r", RealInterval(4.0, 9.0))
            val arcs = op("/", op("*", op("*", op("abs", r), 2.0), Math.PI), 2.0)
            val sides = op("ceil", op("max", 5.0, op("min", 30.0, arcs)))
            val count = op("*", 4.0, op("ceil", op("/", sides, 4.0)))
            val split = requireNotNull(DiscreteRangeHints.suggest(count))
            val ends = listOf("0x1.45f306dc9c883p+2", "0x1.976fc893c3aa4p+2",
                "0x1.e8ec8a4aeacc4p+2", "0x1.1d34a60108f72p+3").map(java.lang.Double::valueOf)
            assertEquals(ends, listOf(split.leftUpper) + split.additionalLeftUppers)
            val many = op("floor", AffineValue.input("m", RealInterval(1.0, 2000.0)))
            assertEquals(7, requireNotNull(DiscreteRangeHints.suggest(many)).additionalLeftUppers.size)
            val symmetric = AffineValue.input("s", RealInterval(-3.0, 3.0))
            assertNull(DiscreteRangeHints.suggest(op("floor", op("abs", symmetric))))
        }
    }

    @Test
    fun pendingChildrenCoverTheUnassessedSuffixAfterStepExhaustion() {
        val visited = mutableListOf<RealInterval>()
        val result = coverIdealHeight("x", RealInterval(-1.0, 2.0), 10, { visited.size < 3 }) { box ->
            visited.add(box)
            val json = if (visited.size == 1) {
                """{"status":"refine","intervalSplit":{"input":"x","leftUpper":-4.9e-324,
                    "additionalLeftUppers":[0,1]}}"""
            } else {
                """{"status":"ideal_observed","idealCsgZ":{"relation":"satisfied"}}"""
            }
            JsonParser.parseString(json).asJsonObject
        }
        assertEquals("budget_exhausted", result["status"].asString)
        assertEquals(RealInterval(-1.0, -Double.MIN_VALUE), visited[1])
        assertEquals((-0.0).toRawBits(), visited[2].lower.toRawBits())
        assertEquals(0.0.toRawBits(), visited[2].upper.toRawBits())
        val coverage = result.getAsJsonObject("idealCoverage")
        assertFalse(coverage["complete"].asBoolean)
        assertEquals(listOf(listOf(Double.MIN_VALUE, 1.0), listOf(Math.nextUp(1.0), 2.0)),
            coverage.getAsJsonArray("unresolved").map { region ->
                region.asJsonObject.getAsJsonArray("x").map { it.asDouble }
            })
    }

    @Test
    fun machineRequiresBooleanOptInAndIdealContract() {
        val program = JsonParser.parseString("""{"inputs":{"x":[1]},"goal":["lit",true]}""").asJsonObject
        val original = CorpusMachine.analyze(program)
        program.addProperty("batchSplits", false)
        assertEquals(original, CorpusMachine.analyze(program))
        program.addProperty("batchSplits", true)
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(program) }
        program.add("continuousInputs", JsonParser.parseString("""{"x":[1,2]}"""))
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(program) }
        program.add("idealZContract", JsonParser.parseString("""{"kind":"bounds",
            "min":[null,null,0],"max":[null,null,1]}"""))
        program.addProperty("batchSplits", "true")
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(program) }
    }
}
