package org.usvm.openscad

import io.ksmt.KContext
import io.ksmt.expr.rewrite.KExprSubstitutor
import io.ksmt.solver.mathsat.KMathSatTrig
import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class IdealTrigOriginTest {
    private val period = RealInterval(-180.0, 180.0)
    private val angle = AffineValue.input("a", period)
    private val unit = RealInterval(.25, .75)

    private fun op(name: String, vararg values: Any) =
        assertNotNull(intervalOperation(name, values.toList(), IntervalRealTheory, OrderFacts()))

    private fun disjoint(vararg axes: RealInterval): IdealSpatialContract {
        val probe = IntervalGeometryCheck.Probe(GeometryBox(axes.toList()), BoxRelation.OUTSIDE, false)
        return IdealSpatialContract("disjoint_box", probe, dimension = axes.size)
    }

    private fun translate(x: Any): BoundsNode {
        val square = BoundsNode("square", listOf(null), listOf(1), emptyList())
        return BoundsNode("translate", listOf(null), listOf(listOf(x, 0)), listOf(square))
    }

    @Test
    fun fullPeriodKeepsDistinctWavesAndRespectsTheTrackingScope() {
        val plain = assertIs<RealInterval>(op("sin", angle))
        val (sine, cosine) = IdealTrigOrigins.withTracking {
            op("sin", angle) to op("cos", angle)
        }
        assertEquals(plain, intervalBoundsOrNull(sine))
        assertEquals(plain, intervalBoundsOrNull(cosine))
        assertNotEquals(sine, cosine)
        assertFailsWith<IllegalStateException> { IdealTrigOrigins.withTracking { error("stop") } }
        assertEquals(plain, op("sin", angle))

        KContext().use { ctx ->
            val variable = ctx.mkConst("a", ctx.realSort)
            val trig = KMathSatTrig(ctx)
            val body = listOf(translate(sine))
            val query = disjoint(RealInterval(1.5, 2.5), unit)
            assertNull(idealSmtViolation(ctx, variable, "a", period, body, query))
            assertNull(idealSmtViolation(ctx, variable, "b", period, body, query, trig))
            assertNull(idealSmtViolation(ctx, variable, "a", unit, body, query, trig))
            val term = assertNotNull(idealSmtViolation(ctx, variable, "a", period, body, query, trig))
            // A shift of 0.5 just touches the probe. The next binary64 overlaps it.
            for (shift in listOf(.5, Math.nextUp(.5))) {
                val sub = KExprSubstitutor(ctx)
                sub.substitute(trig.sinDegrees(variable), ctx.idealSmtNumber(shift))
                assertEquals(if (shift > .5) ctx.trueExpr else ctx.falseExpr, sub.apply(term))
            }
        }
    }

    @Test
    fun shortArcRetainsItsNumericalAffineFormAndOriginalDegreeArgument() {
        val domain = RealInterval(0.0, 20.0)
        val a = AffineValue.input("a", domain)
        val degrees = op("-", 30, op("*", 2, a))
        val plain = assertIs<AffineValue>(op("cos", degrees))
        val cosine = assertIs<AffineValue>(IdealTrigOrigins.withTracking { op("cos", degrees) })
        assertEquals(plain, cosine.copy(origin = null))
        val height = IdealTrigOrigins.withTracking { op("+", 2, cosine) }
        val body = listOf(BoundsNode("cube", listOf(null), listOf(listOf(2, 2, height)), emptyList()))
        val query = disjoint(unit, unit, RealInterval(2.9, 3.0))
        KContext().use { ctx ->
            with(ctx) {
                val variable = mkConst("a", realSort)
                val trig = KMathSatTrig(ctx)
                val term = assertNotNull(idealSmtViolation(ctx, variable, "a", domain, body, query, trig))
                val sub = KExprSubstitutor(ctx)
                sub.substitute(trig.cosDegrees(mkRealNum(30) - variable * mkRealNum(2)), mkRealNum(1))
                assertEquals(trueExpr, sub.apply(term))
            }
        }
    }

    @Test
    fun combinedWavesUseTheOriginalOperationsAndStopAtTheBudget() {
        val value = IdealTrigOrigins.withTracking {
            op("-", 3, op("+", op("*", 2, op("sin", angle)), op("/", op("cos", angle), 2)))
        }
        KContext().use { ctx ->
            val variable = ctx.mkConst("a", ctx.realSort)
            val trig = KMathSatTrig(ctx)
            val query = disjoint(RealInterval(1.5, 2.5), unit)
            fun encode(x: Any) = idealSmtViolation(ctx, variable, "a", period, listOf(translate(x)), query, trig)
            val term = assertNotNull(encode(value))
            val sub = KExprSubstitutor(ctx)
            sub.substitute(trig.sinDegrees(variable), ctx.mkRealNum(1))
            sub.substitute(trig.cosDegrees(variable), ctx.mkRealNum(0))
            assertEquals(ctx.trueExpr, sub.apply(term))

            IdealTrigOrigins.withTracking {
                var growing = op("sin", angle)
                repeat(6) { growing = op("+", growing, growing) }
                assertNull(encode(growing))
                assertNull(encode(op("sin", op("cos", angle))))
                assertNull(encode(op("cos", op("floor", angle))))
            }
        }
    }
}
