package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals

class IdealStlAxesTest {
    private val box = listOf(RealInterval(.5, 2.5), RealInterval(.25, .75), RealInterval(.75, 1.25))

    // Extrude the XZ section by one unit along Y. The plane z=x crosses
    // the probe, but its roof triangles are confined to x >= 2 and z >= 2.
    private fun roof(): List<List<StlPoint>> {
        val front = listOf(
            StlPoint(0.0, 0.0, 0.0), StlPoint(3.0, 0.0, 0.0), StlPoint(3.0, 0.0, 3.0),
            StlPoint(2.0, 0.0, 2.0), StlPoint(0.0, 0.0, 2.0),
        )
        val back = front.map { it.copy(y = 1.0) }
        return buildList {
            for (face in listOf("013", "123", "034")) {
                add(face.map { front[it.digitToInt()] })
                add(face.reversed().map { back[it.digitToInt()] })
            }
            for (i in front.indices) {
                val j = (i + 1) % front.size
                add(listOf(front[j], front[i], back[i]))
                add(listOf(front[j], back[i], back[j]))
            }
        }
    }

    @Test
    fun aNewProjectionCanSeparateTheRoofWithoutLosingTheInterior() {
        val mesh = IdealStl(roof(), {})
        assertEquals(BoxRelation.UNKNOWN, mesh.classify(box))
        assertEquals(1, mesh.columns)
        mesh.computed = true
        assertEquals(BoxRelation.INSIDE, mesh.classify(box))
        assertEquals(3, mesh.columns)
    }

    @Test
    fun twoDifferentPlanesCanObstructTheFirstTwoDirections() {
        // This second component lies entirely beyond y=2. Its face y=x
        // overlaps the XZ projection, so only the YZ projection succeeds.
        val a = StlPoint(2.0, 2.0, 0.0)
        val b = StlPoint(3.0, 3.0, 2.0)
        val c = StlPoint(3.0, 3.0, 0.0)
        val d = StlPoint(2.0, 3.0, 0.0)
        val wall = listOf(listOf(a, c, b), listOf(a, b, d), listOf(a, d, c), listOf(b, c, d))
        val mesh = IdealStl(roof() + wall, {}).apply { computed = true }
        assertEquals(BoxRelation.INSIDE, mesh.classify(box))
        assertEquals(3, mesh.columns)
    }

    @Test
    fun noDirectionCanIgnoreAContactOnTheFlatPartOfTheRoof() {
        val mesh = IdealStl(roof(), {}).apply { computed = true }
        val touching = box.take(2) + RealInterval(.75, 2.0)
        assertEquals(BoxRelation.UNKNOWN, mesh.classify(touching))
        assertEquals(3, mesh.columns)
    }
}
