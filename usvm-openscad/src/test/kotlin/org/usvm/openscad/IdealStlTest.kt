package org.usvm.openscad

import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class IdealStlTest {
    private val node = BoundsNode("import", listOf("file"), listOf("model.stl"), emptyList())
    private val vertices = listOf(
        floatArrayOf(0f, 0f, 0f), floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 1f, 0f), floatArrayOf(0f, 0f, 1f),
    )
    private val tetra = listOf("021", "013", "032", "123")

    private fun data(faces: List<String> = tetra): ByteArray {
        val out = ByteBuffer.allocate(84 + 50 * faces.size).order(ByteOrder.LITTLE_ENDIAN)
        out.position(80)
        out.putInt(faces.size)
        for (face in faces) {
            repeat(3) { out.putFloat(0f) }
            for (v in face) vertices[v.digitToInt()].forEach { out.putFloat(it) }
            out.putShort(0)
        }
        return out.array()
    }

    private fun assets(raw: ByteArray = data()) = mapOf("model.stl" to raw)
    private fun cache(bytes: ByteArray = data()) = IdealStlImports(assets(bytes)) {}

    @Test
    fun slopingPlaneAndStrictGaps() {
        val mesh = cache().read(node)
        fun box(lo: Double, hi: Double) = List(3) { RealInterval(lo, hi) }
        assertEquals(BoxRelation.INSIDE, mesh.classify(box(.1, .3)))
        assertEquals(BoxRelation.OUTSIDE, mesh.classify(box(.35, .4)))
        assertEquals(BoxRelation.UNKNOWN, mesh.classify(box(.2, .4)))
        // The upper corner lies exactly on x + y + z = 1.
        val xy = listOf(RealInterval(.1, .25), RealInterval(.1, .25))
        assertEquals(BoxRelation.UNKNOWN, mesh.classify(xy + RealInterval(.1, .5)))
        assertEquals(BoxRelation.INSIDE, mesh.classify(xy + RealInterval(.1, Math.nextDown(.5))))
        assertEquals(BoxRelation.UNKNOWN, mesh.classify(box(0.0, .1)))
    }

    @Test
    fun anInvalidOperandCannotSupplyEvenAnOuterBound() {
        fun mutate(block: ByteBuffer.() -> Unit) =
            ByteBuffer.wrap(data()).order(ByteOrder.LITTLE_ENDIAN).apply(block).array()
        for (raw in listOf(
            ByteArray(83), data().copyOf(283), data() + byteArrayOf(0), mutate { putInt(80, -1) },
            mutate { putFloat(84, Float.NaN) }, mutate { putFloat(96, 4097f) },
            mutate { putFloat(96, Float.POSITIVE_INFINITY) }, mutate { putShort(132, 1) },
            data(tetra.reversed().map { it.reversed() }), data(tetra.drop(1)), data(tetra + "123"),
        )) {
            assertFailsWith<UnsupportedOperationException> { cache(raw).read(node) }
        }
        val zero = mutate { putFloat(96, -0f) }
        assertEquals(0.0, cache(zero).read(node).bounds.first().lower)
        assertFailsWith<UnsupportedOperationException> { IdealStlImports(emptyMap()) {}.read(node) }
    }

    @Test
    fun countLimitIsCheckedBeforeVisitingAnyFacet() {
        fun decode(count: Int) {
            // Exact byte count in all cases. Only an admitted count reaches
            // the first charge, before even the first vertex is inspected.
            val bytes = ByteBuffer.allocate(84 + 50 * count).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(80, count).array()
            IdealStlImports(assets(bytes)) { throw DiagramBudgetExceeded("first facet") }.read(node)
        }
        for (count in listOf(3, 16385)) assertFailsWith<UnsupportedOperationException> { decode(count) }
        for (count in listOf(4, 16384)) assertFailsWith<DiagramBudgetExceeded> { decode(count) }
    }

    @Test
    fun validationIsSharedButQueriesAndArgumentsAreNot() {
        var visits = 0
        val cache = IdealStlImports(assets()) { visits++ }
        val mesh = cache.read(node)
        val cost = visits
        assertTrue(cost > 12)
        assertSame(mesh, cache.read(node))
        assertEquals(cost, visits)
        assertFailsWith<UnsupportedOperationException> {
            cache.read(node.copy(labels = listOf("file", "scale"), values = listOf("model.stl", 2)))
        }
        val box = List(3) { RealInterval(.1, .2) }
        mesh.classify(box)
        assertTrue(visits > cost)
        val report = JsonObject()
        cache.report(report)
        assertEquals(visits, report["stlVisits"].asInt)
        assertEquals(1, report.getAsJsonArray("stlAssets").single().asJsonObject["columns"].asInt)
        for (limit in listOf(1, cost - 1, cost + 3)) {
            assertFailsWith<DiagramBudgetExceeded> {
                idealSpatialObservation(listOf(node), IdealSpatialContract("nonempty", null), limit, assets())
            }
        }
    }

    @Test
    fun computedShellIsVerifiedBeforeUseAndOnStrongerCacheHits() {
        val selected = node.copy(values = listOf(ComputedStl("model.stl")))
        val inputs = assets() + ("other.stl" to data())
        var visits = 0
        val imports = IdealStlImports(inputs) { visits++ }
        val mesh = imports.read(selected, additive = true)
        assertTrue(!mesh.shellVerified)
        val structural = visits
        assertSame(mesh, imports.read(selected, additive = true))
        assertEquals(structural, visits)
        assertSame(mesh, imports.read(node, additive = true))
        assertTrue(mesh.shellVerified && visits > structural)
        val full = visits
        assertSame(mesh, imports.read(selected))
        assertEquals(full, visits)

        val fresh = IdealStlImports(inputs) {}.read(selected, additive = true)
        assertEquals(BoxRelation.INSIDE, fresh.classify(List(3) { RealInterval(.1, .2) }))
        assertTrue(fresh.shellVerified)
        assertEquals(1, fresh.columns)
        assertTrue(cache().read(selected, additive = true).shellVerified)
        assertFailsWith<UnsupportedOperationException> {
            IdealStlImports(inputs + assets(data(tetra + "123"))) {}.read(selected, additive = true)
        }
    }

    @Test
    fun seedsMustSurviveSubtraction() {
        val enclosing = BoundsNode("cube", listOf("size", "center"), listOf(4, true), emptyList())
        val difference = BoundsNode("difference", emptyList<String>(), emptyList<Any>(), listOf(node, enclosing))
        val observation = idealSpatialObservation(listOf(difference), IdealSpatialContract("nonempty", null),
            50000, assets())
        assertEquals("undetermined", observation["relation"].asString)
        assertTrue(!observation.has("witnessBox"))
    }
}
