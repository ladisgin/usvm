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
        span: RealInterval = domain,
    ) {
        val variable = mkConst("parameter", realSort)
        val violation = assertNotNull(idealSmtViolation(this, variable, "x", span, listOf(node), query))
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

    private fun group(op: String, vararg parts: BoundsNode) =
        BoundsNode(op, emptyList<String>(), emptyList<Any>(), parts.toList())

    private fun translate(v: List<Any>, vararg parts: BoundsNode) =
        BoundsNode("translate", listOf(null), listOf(v), parts.toList())

    @Test
    fun unionCoversAcrossAnInternalFaceButNotAcrossASmallGap() {
        val bottom = cube(x)
        val top = translate(listOf(0, 0, 1.5), cube(2))
        val probe = query("contains_box", unit, unit, RealInterval(1.0, 2.5))
        val seam = arrayOf(Math.nextDown(1.5) to true, 1.5 to false, Math.nextUp(1.5) to false)
        KContext().use { ctx ->
            ctx.check(group("union", bottom, top), probe, *seam)
            ctx.check(translate(listOf(0, 0), bottom, top), probe, *seam)
            val variable = ctx.mkConst("parameter", ctx.realSort)
            val explicit = idealSmtViolation(ctx, variable, "x", domain, listOf(group("union", bottom, top)), probe)
            assertEquals(explicit, idealSmtViolation(ctx, variable, "x", domain, listOf(bottom, top), probe))
        }
    }

    @Test
    fun roundedPositiveLengthMayHaveNoRealInterior() {
        val span = RealInterval(.1, .1)
        val input = AffineValue.input("x", span)
        fun op(name: String, left: Any, right: Any) =
            assertNotNull(intervalOperation(name, listOf(left, right), IntervalRealTheory, OrderFacts()))
        val height = IdealTrigOrigins.withTracking {
            op("-", op("*", op("*", input, 3), 5), op("*", input, 15))
        }
        // In binary64 this is 1.5000000000000002 - 1.5. Over the reals it is zero.
        val thin = cube(height)
        val distant = translate(listOf(10, 0, 0), cube(1))
        val layer = RealInterval(-1.0, 1.0)
        KContext().use { ctx ->
            for (shape in listOf(thin, group("union", thin, distant))) {
                ctx.check(shape, query("disjoint_box", unit, unit, layer), .1 to false, span = span)
                ctx.check(shape, query("intersects_box", unit, unit, layer), .1 to true, span = span)
            }
        }
    }

    @Test
    fun intersectionRequiresCommonVolumeInsideTheProbe() {
        val upper = translate(listOf(0, 0, 1.5), cube(2))
        val layer = RealInterval(1.0, 2.0)
        val part = group("intersection", cube(x), upper)
        KContext().use { ctx ->
            ctx.check(part, query("disjoint_box", unit, unit, layer),
                Math.nextDown(1.5) to false, 1.5 to false, Math.nextUp(1.5) to true)
            ctx.check(part, query("intersects_box", unit, unit, layer), 1.5 to true, Math.nextUp(1.5) to false)
            ctx.check(part, query("contains_box", unit, unit, RealInterval(1.5, 2.0)),
                Math.nextDown(2.0) to true, 2.0 to false)
        }
    }

    @Test
    fun differenceKeepsEveryCutterAndNestedNegation() {
        val upper = translate(listOf(0, 0, 1.5), cube(2))
        val layer = RealInterval(1.0, 2.0)
        val narrow = RealInterval(1.25, 1.5)
        val slot = group("difference", cube(4), cube(x), upper)
        val complement = group("difference", cube(4), slot)
        KContext().use { ctx ->
            ctx.check(slot, query("disjoint_box", unit, unit, layer), Math.nextDown(1.5) to true, 1.5 to false)
            ctx.check(slot, query("intersects_box", unit, unit, layer), 1.25 to false, 1.5 to true)
            ctx.check(slot, query("contains_box", unit, unit, narrow), 1.25 to false, Math.nextUp(1.25) to true)
            ctx.check(complement, query("contains_box", unit, unit, layer), 1.25 to true, 1.5 to false)
            ctx.check(group("intersection", slot, complement), query("disjoint_box", unit, unit, layer),
                1.25 to false, 1.75 to false)
        }
    }

    @Test
    fun centeredPlanarCutterRetainsTheOriginalInstructionSequence() {
        fun op(name: String, left: Any, right: Any) =
            assertNotNull(intervalOperation(name, listOf(left, right), IntervalRealTheory, OrderFacts()))
        val width = op("-", 5.0, op("*", 2.0, x))
        fun centered(size: Any) = BoundsNode("square", listOf(null, "center"), listOf(size, true), emptyList())
        val wall = group("difference", centered(4), centered(listOf(width, 4)))
        val strip = RealInterval(.75, 1.0)
        KContext().use { ctx ->
            ctx.check(wall, query("disjoint_box", strip, unit), 1.5 to false, Math.nextUp(1.5) to true)
            ctx.check(wall, query("contains_box", strip, unit), Math.nextDown(1.75) to true, 1.75 to false)
        }
    }

    @Test
    fun distantAndTouchingBranchesArePrunedBeforeTheRegionLimit() {
        val distant = translate(listOf(x, 0), cube(3))
        val clipped = group("union", *Array(600) { distant }, cube(x))
        val probe = query("disjoint_box", unit, unit, RealInterval(1.5, 2.0))
        KContext().use { ctx ->
            ctx.check(clipped, probe, 1.5 to false, Math.nextUp(1.5) to true)
            ctx.check(group("intersection", distant, cube(x)), probe, 1.5 to false, 2.0 to false)
            ctx.check(group("difference", distant, cube(x)), probe, 1.5 to false, 2.0 to false)
            ctx.check(group("difference", cube(x), distant), probe, 1.5 to false, 2.0 to true)
            // In the real formula 1 + 2^-54 exceeds 1 even when the native sum rounds down.
            val tiny = translate(listOf(0, 0, Math.scalb(1.0, -54)), cube(x))
            ctx.check(group("union", distant, tiny), query("disjoint_box", unit, unit, RealInterval(1.0, 2.0)),
                1.0 to true)
        }
    }

    @Test
    fun budgetLimitsRejectTheWholeFormula() {
        val probe = query("disjoint_box", unit, unit, RealInterval(1.5, 2.0))
        KContext().use { ctx ->
            val variable = ctx.mkConst("parameter", ctx.realSort)
            fun encode(root: BoundsNode) = idealSmtViolation(ctx, variable, "x", domain, listOf(root), probe)
            assertNull(encode(group("union", *Array(513) { cube(x) })))
            val deep = (1..60).fold(cube(x)) { child, _ -> group("union", child) }
            assertNull(encode(deep))
            val branch = group("union", cube(x), cube(x))
            assertNull(encode(group("intersection", *Array(10) { branch })))
        }
    }

    @Test
    fun unknownProvenanceAndOtherCsgNeverYieldAPartialFormula() {
        val contract = query("contains_box", unit, unit, unit)
        val moving = cube(x)
        val unsupported = moving.copy(operator = "sphere")
        KContext().use { ctx ->
            val term: KExpr<KRealSort> = ctx.mkConst("x", ctx.realSort)
            fun encode(vararg roots: BoundsNode) = idealSmtViolation(ctx, term, "x", domain, roots.toList(), contract)
            assertNull(encode(cube(domain)))
            assertNull(encode(cube(AffineValue.input("other", domain))))
            assertNull(encode(cube(AffineValue.input("x", RealInterval(1.0, 1.5)))))
            assertNull(encode(cube(ScalarOrigin.Floor(requireNotNull(x.input)).enclose(domain))))
            assertNull(encode(cube(Double.NaN)))
            assertNull(encode(cube(1)))
            assertNotNull(idealSmtViolation(ctx, term, "x", domain, listOf(cube(1)), contract, allowConstant = true))
            assertNull(encode(moving, unsupported))
            assertNull(encode(group("union", moving, unsupported)))
            assertNull(encode(group("difference", moving, cube(domain))))
            assertNull(encode(group("intersection", moving, cube(0))))
            assertNull(encode(group("hull", moving, moving)))
            assertNull(encode(moving.copy(operator = "square")))
            assertNull(encode(moving.copy(labels = listOf("radius"))))
            assertNull(encode(moving.copy(children = listOf(moving))))
        }
    }
}
