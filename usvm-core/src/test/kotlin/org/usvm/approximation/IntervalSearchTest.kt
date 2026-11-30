package org.usvm.approximation

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IntervalSearchTest {
    @Test
    fun `a proof covers both closed children and rotates through input dimensions`() {
        val certified = mutableListOf<Map<String, RealInterval>>()
        val result = IntervalSearch.search<Unit>(
            domain = mapOf("x" to RealInterval(0.0, 1.0), "y" to RealInterval(-1.0, 1.0)),
            maxBoxes = 7,
            assess = { box ->
                val x = box.getValue("x")
                val y = box.getValue("y")
                if (x.upper - x.lower <= 0.5 && y.upper - y.lower <= 1.0) {
                    certified += box
                    IntervalDecision.SATISFIED
                } else {
                    IntervalDecision.REFINE
                }
            },
            witnessAt = { null },
        )
        val expected = listOf(RealInterval(0.0, 0.5), RealInterval(0.5, 1.0)).flatMap { x ->
            listOf(RealInterval(-1.0, 0.0), RealInterval(0.0, 1.0)).map { y -> mapOf("x" to x, "y" to y) }
        }
        assertEquals(expected, certified)
        assertEquals(IntervalSearchStatus.SATISFIED, result.status)
        assertEquals(7, result.boxesChecked)
    }

    @Test
    fun `subdivision supplies an interior witness for a narrow violating region`() {
        val result = IntervalSearch.search(
            domain = mapOf("angle" to RealInterval(0.0, 90.0)),
            maxBoxes = 7,
            assess = { box ->
                val angle = box.getValue("angle")
                if (angle.upper < 22.4 || angle.lower > 22.6) IntervalDecision.SATISFIED else IntervalDecision.REFINE
            },
            witnessAt = { point -> point["angle"]?.takeIf { it in 22.4..22.6 } },
        )
        assertEquals(IntervalSearchStatus.WITNESS, result.status)
        assertEquals(22.5, result.witness)
        assertEquals(2, result.boxesChecked)
    }

    @Test
    fun `one unknown box prevents certification and another box can still produce a witness`() {
        val domain = mapOf("x" to RealInterval(0.0, 2.0))
        fun run(shouldFind: Boolean) = IntervalSearch.search(domain, maxBoxes = 3, assess = { box ->
            val x = box.getValue("x")
            when {
                x.upper == 1.0 -> IntervalDecision.UNKNOWN
                x.lower == 1.0 && !shouldFind -> IntervalDecision.SATISFIED
                else -> IntervalDecision.REFINE
            }
        }, witnessAt = { point -> point["x"]?.takeIf { shouldFind && it == 1.5 } })
        assertEquals(IntervalSearchStatus.INCONCLUSIVE, run(false).status)
        assertEquals(1.5, run(true).witness)
    }

    @Test
    fun `adjacent doubles leave a real interval and failed point probes never certify it`() {
        for (hi in listOf(1.0, Math.nextUp(1.0))) {
            val probes = mutableListOf<Double>()
            val result = IntervalSearch.search<Unit>(
                mapOf("x" to RealInterval(1.0, hi)), maxBoxes = 8,
                assess = { IntervalDecision.REFINE },
                witnessAt = { probes += it.getValue("x"); null },
            )
            assertEquals(IntervalSearchStatus.INCONCLUSIVE, result.status)
            assertEquals(1, result.boxesChecked)
            assertEquals(setOf(1.0, hi), probes.toSet())
            assertEquals(probes.size.toLong(), result.pointsChecked)
        }
    }

    @Test
    fun `root proofs need no sampling and unfinished work reports the box budget`() {
        val domain = mapOf("x" to RealInterval(-Double.MAX_VALUE, Double.MAX_VALUE))
        val proof = IntervalSearch.search<Unit>(domain, 1, { IntervalDecision.SATISFIED }, { error("unexpected sample") })
        assertEquals(IntervalSearchStatus.SATISFIED, proof.status)
        assertEquals(0L, proof.pointsChecked)

        val checked = mutableListOf<Double>()
        val incomplete = IntervalSearch.search<Unit>(domain, 1, { IntervalDecision.REFINE }, {
            checked += it.getValue("x")
            null
        })
        assertEquals(IntervalSearchStatus.BUDGET_EXHAUSTED, incomplete.status)
        assertEquals(listOf(0.0, -Double.MAX_VALUE, Double.MAX_VALUE), checked)
        assertTrue(checked.all { it.isFinite() })
        assertFailsWith<IllegalArgumentException> {
            IntervalSearch.search<Unit>(domain, 0, { IntervalDecision.SATISFIED }, { null })
        }
    }
}
