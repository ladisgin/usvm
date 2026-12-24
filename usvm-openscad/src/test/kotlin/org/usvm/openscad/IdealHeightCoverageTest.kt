package org.usvm.openscad

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Exercise the single height axis through the same partitioner as spatial queries.
internal fun coverIdealHeight(
    input: String, domain: RealInterval, maxBoxes: Int, hasSteps: () -> Boolean,
    evaluate: (RealInterval) -> JsonObject,
): JsonObject = coverIdealDomain(mapOf(input to domain), maxBoxes, hasSteps, false, null) {
    evaluate(it.getValue(input))
}

class IdealHeightCoverageTest {
    private fun observation(relation: String) = JsonObject().apply {
        addProperty("status", "ideal_observed")
        addProperty("reason", "observed")
        add("idealCsgZ", JsonObject().apply { addProperty("relation", relation) })
    }

    @Test
    fun idealToleranceComparisonDoesNotRoundAwayAnExcess() {
        val unit = BoundsNode("cube", listOf("size"), listOf(1), emptyList())
        // Binary64 rounds 1 - (-2^-53) to 1, although the true distance exceeds 1.
        val target = -Math.scalb(1.0, -53)
        assertEquals(1.0, 1.0 - target)
        val check = IntervalGeometryCheck.AxisBounds(2, null, target, 1.0)
        assertEquals("violated", idealCsgZObservation(listOf(unit), check)!!["relation"].asString)
    }

    @Test
    fun splitIsDisjointExhaustiveAndProgressesEvenAtOverflowOrAdjacentEndpoints() {
        for ((lo, hi) in listOf(-Double.MAX_VALUE to Double.MAX_VALUE, Math.nextDown(2.0) to 2.0,
            -Double.MIN_VALUE to 0.0, 0.0 to Double.MIN_VALUE)) {
            val whole = RealInterval(lo, hi)
            val visits = mutableListOf<RealInterval>()
            val report = coverIdealHeight("x", whole, 3, { true }) { box ->
                visits.add(box)
                observation(if (box == whole) "undetermined" else if (box.lower == lo) "satisfied" else "violated")
            }
            assertEquals("ideal_mixed", report["status"].asString)
            assertEquals(3, visits.size)
            assertEquals(lo, visits[1].lower)
            assertEquals(hi, visits[2].upper)
            assertTrue(Math.nextUp(visits[1].upper) == visits[2].lower)
            assertTrue(visits[1].upper < visits[2].lower)
            assertTrue(report.getAsJsonObject("idealCoverage")["complete"].asBoolean)
        }
    }

    @Test
    fun stepBudgetPreservesExactlyTheUnassessedRegion() {
        var count = 0
        val report = coverIdealHeight("r", RealInterval(1.0, 3.0), 10, { count < 2 }) {
            observation(if (++count == 1) "undetermined" else "violated")
        }
        assertEquals("budget_exhausted", report["status"].asString)
        val coverage = report.getAsJsonObject("idealCoverage")
        assertFalse(coverage["complete"].asBoolean)
        assertEquals(1, coverage.getAsJsonArray("leaves").size())
        val residual = coverage.getAsJsonArray("unresolved").single().asJsonObject.getAsJsonArray("r")
        assertEquals(Math.nextUp(2.0), residual[0].asDouble)
        assertEquals(3.0, residual[1].asDouble)
    }

    @Test
    fun rawIrWithMissingDomainOrEmbeddedNativeChecksIsRejected() {
        val p = JsonParser.parseString("""{"inputs":{"x":[1]},"idealZContract":{"kind":"bounds",
            "min":[null,null,null],"max":[null,null,1]},"goal":["lit",[]]}""").asJsonObject
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(p) }
        p.add("continuousInputs", JsonParser.parseString("""{"x":[1,2]}"""))
        p.add("goal", JsonParser.parseString("""["op","geom_check",["lit","{}"],["lit",[]]]"""))
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(p) }
    }

    @Test
    fun singletonWithAnUndecidedObservationRetainsItsBox() {
        val report = coverIdealHeight("r", RealInterval(1.0, 1.0), 10, { true }) { observation("undetermined") }
        assertEquals("inconclusive", report["status"].asString)
        val coverage = report.getAsJsonObject("idealCoverage")
        assertFalse(coverage["complete"].asBoolean)
        assertEquals(0, coverage.getAsJsonArray("leaves").size())
        assertEquals(1, coverage.getAsJsonArray("unresolved").size())
    }
}
