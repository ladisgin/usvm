package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals

class IdealProfileCoverTest {
    private fun node(
        op: String, vararg args: Pair<String, Any>, children: List<BoundsNode> = emptyList(),
    ) = BoundsNode(op, args.map { it.first }, args.map { it.second }, children)

    private fun move(x: Any, vararg parts: BoundsNode) =
        node("translate", "v" to listOf(x, 0), children = parts.toList())

    private val tile = node("square", "size" to 1)
    private val right = move(1, tile)
    private val seam = RealInterval(.75, 1.25)
    private val middle = RealInterval(.25, .75)
    private val bounds = List(3) { RealInterval(-4.0, 4.0) }

    private fun classify(vararg parts: BoundsNode, x: RealInterval = seam): BoxRelation {
        val prism = node("linear_extrude", "height" to 1, children = parts.toList())
        val solid = requireNotNull(idealVolumeExtrusion(prism, bounds) {})
        return solid.classify(listOf(x, middle, middle))
    }

    @Test
    fun implicitAndExplicitUnionsBothCoverTheSeam() {
        assertEquals(BoxRelation.INSIDE, classify(tile, right))
        val joined = node("union", children = listOf(tile, right))
        assertEquals(BoxRelation.INSIDE, classify(joined))
        assertEquals(BoxRelation.INSIDE, classify(move(RealInterval(-.25, .25), joined)))
    }

    @Test
    fun aCommonTranslationMovesBothSidesTogether() {
        // The seam can be anywhere in [.5, 1.5]. Neither translated tile
        // has a guaranteed core that even intersects the probe.
        assertEquals(BoxRelation.INSIDE, classify(move(RealInterval(-.5, .5), tile, right)))
        assertEquals(BoxRelation.UNKNOWN, classify(move(RealInterval(-.875, .875), tile, right)))
    }

    @Test
    fun aSubUlpGapSurvivesTranslationInsideTheProfile() {
        val strip = node("square", "size" to listOf(.1, 1))
        fun at(start: Any) = classify(move(.3, strip), move(start, strip), x = RealInterval(.35, .45))
        // The exact sum of binary64 .3 and .1 is 2^-55 below binary64 .4.
        assertEquals(BoxRelation.UNKNOWN, at(.4))
        assertEquals(BoxRelation.INSIDE, at(Math.nextDown(.4)))
        assertEquals(BoxRelation.UNKNOWN, at(RealInterval(Math.nextDown(.4), .4)))
    }

    @Test
    fun exhaustedCoverStillChecksIndividualMembers() {
        val prism = node("linear_extrude", "height" to 1, children = listOf(tile, right))
        val solid = requireNotNull(idealVolumeExtrusion(prism, bounds, IdealProfileCovers(1)) {})
        assertEquals(BoxRelation.UNKNOWN, solid.classify(listOf(seam, middle, middle)))
        assertEquals(BoxRelation.INSIDE, solid.classify(listOf(middle, middle, middle)))
    }

    @Test
    fun aMaskedUnionMemberCannotDonateItsWholeRectangle() {
        val disk = node("circle", "r" to .125)
        val mask = node("translate", "v" to listOf(1.125, .5), children = listOf(disk))
        for (op in listOf("difference", "intersection")) {
            val masked = node(op, children = listOf(right, mask))
            assertEquals(BoxRelation.UNKNOWN, classify(tile, masked), op)
        }
    }
}
