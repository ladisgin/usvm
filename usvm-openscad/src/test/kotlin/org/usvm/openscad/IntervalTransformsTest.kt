package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IntervalTransformsTest {
    private val engine = GeometryExecution(1024, 4) { _, _ -> error("unexpected native evaluation") }
    private fun node(name: String, vararg args: Pair<String?, Any?>, children: List<Any> = emptyList()) =
        engine.node(listOf(name, args.map { it.first }, args.map { it.second }, children))

    private val cube = node("cube", "size" to RealInterval(1.0, 2.0))
    private fun transform(name: String, value: Any, child: List<Any> = cube) =
        node(name, null to value, children = child)

    private fun check(kind: String, shape: List<Any>, x: Double, y: Double, z: Double) {
        val center = listOf(x, y, z)
        val lo = center.map { it - 0.05 }
        val hi = center.map { it + 0.05 }
        assertTrue(engine.check(listOf("""{"kind":"$kind","min":$lo,"max":$hi}""", shape)))
    }

    @Test
    fun remoteProbesAndUncertainBoundaryForEachOperator() {
        val x = RealInterval(1.0, 2.0)
        val matrix = listOf(listOf(1, 0, 0, x), listOf(0, 1, 0, 0), listOf(0, 0, 1, 0), listOf(0, 0, 0, 1))
        val unit = node("cube")
        for (shape in listOf(transform("scale", x, unit), transform("mirror", listOf(1, 0, 0)),
                transform("color", "red"), transform("rotate", x, unit),
                node("rotate", "a" to 90, "v" to listOf(0, 0, 1), children = cube))) {
            check("disjoint_box", shape, 20.5, 20.5, 20.5)
            assertFailsWith<IntervalRefinement> { check("disjoint_box", shape, 0.0, 0.0, 0.0) }
        }
        val shifted = transform("multmatrix", matrix, unit)
        check("disjoint_box", shifted, 20.5, 20.5, 20.5)
        assertFailsWith<IntervalRefinement> { check("contains_box", shifted, 2.0, 0.5, 0.5) }
        assertEquals(0, engine.evaluations)
    }

    @Test
    fun negativeScaleAndTwoComponentScale() {
        check("contains_box", transform("scale", RealInterval(-2.0, -1.0)), -0.5, -0.5, -0.5)
        check("contains_box", transform("scale", listOf(-2, 3)), -1.5, 2.5, 0.5)
        check("disjoint_box", transform("scale", listOf(-2, 3)), -1.5, 2.5, 2.5)
        for (v in listOf(RealInterval(-1.0, 2.0), listOf(1, 2, 0), 1e-30)) {
            assertFailsWith<UnsupportedOperationException> { check("disjoint_box", transform("scale", v), 20.0, 20.0, 20.0) }
        }
        val nested = transform("scale", 3, transform("translate", listOf(0, 0, 1), transform("scale", 3)))
        assertFailsWith<UnsupportedOperationException> { check("disjoint_box", nested, 20.0, 20.0, 20.0) }
    }

    @Test
    fun obliqueMirrorAndDoubleReflection() {
        val body = transform("mirror", listOf(1, 1))
        check("contains_box", body, -0.5, -0.5, 0.5)
        check("contains_box", transform("mirror", listOf(-2, -2, 0), body), 0.5, 0.5, 0.5)
        assertFailsWith<UnsupportedOperationException> {
            check("disjoint_box", transform("mirror", listOf(0, 0, 0)), 10.0, 10.0, 10.0)
        }
    }

    @Test
    fun rotationsCrossingCriticalAnglesAndAxisOrientation() {
        check("contains_box", transform("rotate", RealInterval(89.0, 91.0)), -0.5, 0.5, 0.5)
        check("contains_box", transform("rotate", RealInterval(359.0, 361.0)), 0.5, 0.5, 0.5)
        val axis = node("rotate", "v" to listOf(0, 0, -1), "a" to 90, children = cube)
        check("contains_box", axis, 0.5, -0.5, 0.5)
        check("disjoint_box", axis, -0.5, 0.5, 0.5)
        val diagonal = node("rotate", null to 180, null to listOf(1, 1, 0), children = cube)
        check("contains_box", diagonal, 0.5, 0.5, -0.5)
    }

    @Test
    fun nonsymmetricAffineMatrixAndSingularityChecks() {
        val rows = listOf(listOf(1, 1, 0, RealInterval(2.0, 2.1)), listOf(0, 1, 0, 0), listOf(0, 0, -1, 0))
        check("contains_box", transform("multmatrix", rows), 3.0, 0.5, -0.5)
        check("disjoint_box", transform("multmatrix", rows), 2.0, 0.5, -0.5)
        val singular = listOf(rows[0], rows[0], rows[2])
        val uncertain = rows.take(2) + listOf(listOf(0, 0, RealInterval(-1.0, 1.0), 0))
        for (bad in listOf(singular, uncertain, rows + listOf(listOf(1, 0, 0, 1)))) {
            assertFailsWith<UnsupportedOperationException> {
                check("disjoint_box", transform("multmatrix", bad), 10.0, 10.0, 10.0)
            }
        }
    }

    @Test
    fun colorKeepsAllChildrenEvenAtZeroAlpha() {
        val second = transform("translate", listOf(3, 0, 0))
        for (c in listOf("Red", "#08f0", listOf(RealInterval(0.1, 0.7), 1, 0))) {
            val colored = node("color", "c" to c, "alpha" to 0, children = cube + second)
            check("contains_box", colored, 0.5, 0.5, 0.5)
            check("contains_box", colored, 3.5, 0.5, 0.5)
        }
        assertFailsWith<UnsupportedOperationException> {
            check("disjoint_box", transform("color", "invalid"), 10.0, 10.0, 10.0)
        }
    }
}
