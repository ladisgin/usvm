package org.usvm.approximation

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IntervalSearchTest {
    @Test
    fun `guidance never changes the sign of a fixed zero`() {
        for (zero in listOf(0.0, -0.0)) {
            val domain = mapOf("x" to RealInterval(zero, zero))
            val hint = mapOf("x" to RealInterval(-zero, -zero))
            val result = IntervalSearch.searchGuided(domain, 1, {
                IntervalAssessment(IntervalDecision.REFINE, hint)
            }, { point -> point.takeIf { it.getValue("x").toRawBits() != zero.toRawBits() } })
            assertEquals(IntervalSearchStatus.INCONCLUSIVE, result.status)
            assertEquals(1L, result.pointsChecked)
        }
    }

    @Test
    fun `guidance tries one additional point and cannot discard any part of the box`() {
        val domain = listOf("h", "x", "y").associateWith { RealInterval(0.0, 4.0) }
        val visits = mutableListOf<Map<String, RealInterval>>()
        val probes = mutableListOf<Map<String, Double>>()
        val result = IntervalSearch.searchGuided<Unit>(domain, 7, assess = { box ->
            visits += box
            if (box.getValue("h").upper - box.getValue("h").lower <= 2.0) {
                IntervalAssessment(IntervalDecision.SATISFIED)
            } else {
                val lo = box.getValue("x").lower
                IntervalAssessment(IntervalDecision.REFINE, mapOf("x" to RealInterval(lo, lo)))
            }
        }, witnessAt = { probes += it; null })
        assertEquals(mapOf("h" to 2.0, "x" to 0.0, "y" to 2.0), probes[3])
        assertEquals(IntervalSearchStatus.SATISFIED, result.status)
        assertEquals(7, result.boxesChecked)
        val halves = listOf(RealInterval(0.0, 2.0), RealInterval(2.0, 4.0))
        assertEquals(halves.flatMap { x -> halves.map { h -> domain + mapOf("x" to x, "h" to h) } }, visits.drop(3))
    }

    @Test
    fun `bad hints fail early and duplicate probes do not count twice`() {
        val domain = mapOf("x" to RealInterval(1.0, 3.0))
        fun run(hint: Map<String, RealInterval>) = IntervalSearch.searchGuided<Unit>(domain, 1,
            { IntervalAssessment(IntervalDecision.REFINE, hint) }, { null })
        assertFailsWith<IllegalArgumentException> { run(mapOf("z" to RealInterval(1.0, 1.0))) }
        assertFailsWith<IllegalArgumentException> { run(mapOf("x" to RealInterval(0.0, 3.0))) }
        val result = run(mapOf("x" to RealInterval(1.0, 1.0)))
        assertEquals(3L, result.pointsChecked)
        assertEquals(IntervalSearchStatus.BUDGET_EXHAUSTED, result.status)
    }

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
        assertEquals(7L, result.pointsChecked) // Five root probes and two child centers.
    }

    @Test
    fun `both mixed corners are checked before subdivision even with a fixed axis`() {
        val domain = mapOf(
            "x" to RealInterval(1.0, 3.0),
            "fixed" to RealInterval(7.0, 7.0),
            "y" to RealInterval(3.0, 5.0),
        )
        fun point(x: Double, y: Double) = mapOf("x" to x, "fixed" to 7.0, "y" to y)
        val expected = listOf(point(2.0, 4.0), point(1.0, 3.0), point(3.0, 5.0), point(3.0, 3.0), point(1.0, 5.0))
        for (target in expected.takeLast(2)) {
            val checked = mutableListOf<Map<String, Double>>()
            val result = IntervalSearch.search(domain, 1, { IntervalDecision.REFINE }, { probe ->
                checked += probe
                probe.takeIf { it == target }
            })
            assertEquals(IntervalSearchStatus.WITNESS, result.status)
            assertEquals(target, result.witness)
            assertEquals(expected.take(expected.indexOf(target) + 1), checked)
            assertEquals(checked.size.toLong(), result.pointsChecked)
        }
    }

    @Test
    fun `mixed probes are unique and cannot certify an indivisible rectangle`() {
        val adjacent = RealInterval(1.0, Math.nextUp(1.0))
        val checked = mutableSetOf<Map<String, Double>>()
        val result = IntervalSearch.search<Unit>(
            mapOf("x" to adjacent, "y" to adjacent), 1,
            assess = { IntervalDecision.REFINE },
            witnessAt = { checked.add(it); null },
        )
        assertEquals(IntervalSearchStatus.INCONCLUSIVE, result.status)
        assertEquals(4, checked.size)
        assertEquals(4L, result.pointsChecked)
    }

    @Test
    fun `a negative zero singleton produces one signed probe`() {
        val result = IntervalSearch.search<Unit>(
            mapOf("x" to RealInterval(-0.0, -0.0)), 1,
            assess = { IntervalDecision.REFINE },
            witnessAt = { assertEquals((-0.0).toRawBits(), it.getValue("x").toRawBits()); null },
        )
        assertEquals(1L, result.pointsChecked)
        assertEquals(IntervalSearchStatus.INCONCLUSIVE, result.status)
    }

    @Test
    fun `higher dimensions retain the center and diagonal probe budget`() {
        val domain = listOf("a", "b", "c").associateWith { RealInterval(1.0, 3.0) }
        val result = IntervalSearch.search<Unit>(domain, 1, { IntervalDecision.REFINE }, { null })
        assertEquals(IntervalSearchStatus.BUDGET_EXHAUSTED, result.status)
        assertEquals(3L, result.pointsChecked)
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
