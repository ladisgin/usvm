package org.usvm.openscad

import io.ksmt.KContext
import io.ksmt.expr.KExpr
import io.ksmt.expr.rewrite.KExprSubstitutor
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KRealSort
import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class IdealSmtQueryTest {
    private val domain = RealInterval(1.0, 2.0)
    private val x = AffineValue.input("x", domain)
    private val unit = RealInterval(.25, 1.0)

    private fun query(kind: String, vararg axes: RealInterval): IdealSpatialContract {
        val expected = if (kind == "disjoint_box") BoxRelation.OUTSIDE else BoxRelation.INSIDE
        val probe = IntervalGeometryCheck.Probe(GeometryBox(axes.toList()), expected, kind == "intersects_box")
        return IdealSpatialContract(kind, probe, dimension = axes.size)
    }

    private fun cube(height: Any) = BoundsNode("cube", listOf(null), listOf(listOf(2, 2, height)), emptyList())

    private fun KContext.check(
        node: BoundsNode, query: IdealSpatialContract, vararg cases: Pair<Double, Boolean>,
    ) {
        val variable = mkConst("parameter", realSort)
        val violation = assertNotNull(idealSmtViolation(this, variable, "x", domain, listOf(node), query))
        for ((input, expected) in cases) {
            val substitution = KExprSubstitutor(this)
            substitution.substitute(variable, idealSmtNumber(input))
            val evaluated: KExpr<KBoolSort> = substitution.apply(violation)
            assertEquals(if (expected) trueExpr else falseExpr, evaluated, "${query.kind} at $input")
        }
    }

    @Test
    fun exactInputLattice() {
        KContext().use { ctx ->
            assertEquals(ctx.mkRealNum(3602879701896397L, 36028797018963968L), ctx.idealSmtNumber(.1))
            assertEquals(ctx.mkRealNum(ctx.mkIntNum(-1), ctx.mkIntNum(BigInteger.ONE.shiftLeft(1074))),
                ctx.idealSmtNumber(-Double.MIN_VALUE))
            assertEquals(ctx.mkRealNum(0), ctx.idealSmtNumber(-0.0))
        }
    }

    @Test
    fun multiplicationRetainsItsInputAndDistinguishesFaceContact() {
        val height = assertNotNull(intervalOperation("*", listOf(x, x), IntervalRealTheory, OrderFacts()))
        val shape = cube(height)
        val layer = RealInterval(2.25, 3.0)
        KContext().use { ctx ->
            ctx.check(shape, query("disjoint_box", unit, unit, layer),
                1.25 to false, 1.5 to false, Math.nextUp(1.5) to true, 2.0 to true)
            ctx.check(shape, query("intersects_box", unit, unit, layer),
                1.5 to true, Math.nextUp(1.5) to false)
            ctx.check(shape, query("contains_box", unit, unit, RealInterval(1.25, 2.25)),
                Math.nextDown(1.5) to true, 1.5 to false)
            ctx.check(shape, query("disjoint_box", unit, RealInterval(2.0, 3.0), layer), 2.0 to false)
        }
    }

    @Test
    fun subtractionKeepsTheSignAndOffsetOfTheMovingFace() {
        val height = assertNotNull(intervalOperation("-", listOf(3.0, x), IntervalRealTheory, OrderFacts()))
        KContext().use { ctx ->
            ctx.check(cube(height), query("contains_box", unit, unit, RealInterval(1.0, 1.5)),
                1.0 to false, 1.5 to false, Math.nextUp(1.5) to true)
        }
    }

    @Test
    fun centeredSquareAfterTranslationsAndUnaryUnion() {
        val shape = BoundsNode("square", listOf("center", "size"), listOf(true, 1), emptyList())
        val shifted = BoundsNode("translate", listOf(null), listOf(listOf(x, 0)), listOf(shape))
        val group = BoundsNode("union", emptyList<String>(), emptyList<Any>(), listOf(shifted))
        val body = BoundsNode("translate", listOf("v"), listOf(listOf(-1, 1, 0)), listOf(group))
        val layer = RealInterval(.25, .5)
        KContext().use { ctx ->
            ctx.check(body, query("contains_box", layer, RealInterval(.5, 1.5)),
                1.0 to false, 1.75 to false, Math.nextUp(1.75) to true)
            ctx.check(body, query("disjoint_box", layer, RealInterval(.5, 1.5)),
                Math.nextDown(2.0) to true, 2.0 to false)
        }
    }

    @Test
    fun unknownProvenanceAndOtherCsgNeverYieldAPartialFormula() {
        val contract = query("contains_box", unit, unit, unit)
        val moving = cube(x)
        val many = BoundsNode("union", emptyList<String>(), emptyList<Any>(), listOf(moving, moving))
        KContext().use { ctx ->
            val term: KExpr<KRealSort> = ctx.mkConst("x", ctx.realSort)
            fun encode(vararg roots: BoundsNode) = idealSmtViolation(ctx, term, "x", domain, roots.toList(), contract)
            assertNull(encode(cube(domain)))
            assertNull(encode(cube(AffineValue.input("other", domain))))
            assertNull(encode(cube(AffineValue.input("x", RealInterval(1.0, 1.5)))))
            assertNull(encode(cube(ScalarOrigin.Floor(requireNotNull(x.input)).enclose(domain))))
            assertNull(encode(cube(Double.NaN)))
            assertNull(encode(cube(1)))
            assertNull(encode(moving, moving))
            assertNull(encode(many))
            assertNull(encode(many.copy(operator = "difference")))
            assertNull(encode(moving.copy(operator = "square")))
            assertNull(encode(moving.copy(labels = listOf("radius"))))
            assertNull(encode(moving.copy(children = listOf(moving))))
        }
    }
}
