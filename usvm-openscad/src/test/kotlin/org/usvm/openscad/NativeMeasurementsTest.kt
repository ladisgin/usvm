package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class NativeMeasurementsTest {
    @Test
    fun nativeWordsRoundTripDoublePrecisionAndUnicode() {
        val x = "[-1,-3,64726,59834,14258,61440]"
        val zero = "[-1,0,0,0,0,0]"
        assertEquals(-0.12345678901234567, decodeMeasurement("dxf_dim", "[$x]"))
        assertEquals(listOf(-0.0, -0.12345678901234567), decodeMeasurement("dxf_cross", "[[$zero,$x]]"))
        assertNull(decodeMeasurement("dxf_dim", "[]"))
        val obj = decodeMeasurement("fontmetrics", "[$x,$x,$x,$x,$x,[[0,233],[0,256],[1,0]],[]]") as ScadObject
        assertEquals("éĀ𐀀", (obj["font"] as ScadObject)["family"])
        assertEquals(-0.12345678901234567, (obj["nominal"] as ScadObject)["ascent"])
        assertFailsWith<UnsupportedOperationException> { decodeMeasurement("dxf_dim", "[[1,0,0,0,0,65536]]") }
    }

    @Test
    fun rejectsUnknownNamesUncapturedFilesAndNonConcreteOperandsBeforeExecution() {
        val key = "a".repeat(64) + ".dxf"
        val engine = GeometryExecution(100, 0, mapOf(key to byteArrayOf(1)))
        fun reject(name: String, vararg args: Pair<String?, Any?>) {
            assertFailsWith<UnsupportedOperationException> {
                engine.measureValue(name, listOf(args.map { it.first }, args.map { it.second }))
            }
        }
        reject("echo")
        reject("textmetrics", "a);cube();//" to "test")
        reject("fontmetrics", "font" to listOf("test"))
        reject("fontmetrics", "size" to RealInterval(1.0, 2.0))
        reject("dxf_cross", "file" to "../part.dxf")
        reject("dxf_dim", "file" to "b".repeat(64) + ".dxf")
        reject("dxf_dim", "file" to key, "file" to "../part.dxf")
        reject("dxf_cross", "file" to key, "origin" to listOf(1.0, Double.NaN))
        assertEquals(0, engine.evaluations)
    }
}
