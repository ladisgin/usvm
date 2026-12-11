package org.usvm.openscad

import kotlin.math.abs
import kotlin.math.ceil

/** Strict AC1015 subset of OpenSCAD 2021.01 DxfData. Only default layer,
 * origin and scale. The caller certifies every resulting snapped cycle. */
internal object Ac1015Dxf {
    private val number = Regex("-?[0-9]{1,3}(?:[.][0-9]{1,16})?")
    private val metadata = Regex("-?[0-9]{1,16}(?:[.][0-9]{1,18})?(?:[Ee][+-]?[0-9]{1,2})?")
    private val sections = linkedMapOf(
        "HEADER" to emptySet<String>(),
        "CLASSES" to setOf("CLASS"),
        "TABLES" to setOf("TABLE", "ENDTAB", "VPORT", "LTYPE", "LAYER", "STYLE", "APPID", "DIMSTYLE", "BLOCK_RECORD"),
        "BLOCKS" to setOf("BLOCK", "ENDBLK"),
        "ENTITIES" to setOf("LINE", "ARC", "CIRCLE"),
        "OBJECTS" to setOf("DICTIONARY", "ACDBDICTIONARYWDFLT", "LAYOUT", "MLINESTYLE", "ACDBPLACEHOLDER")
    )
    private val prefix = listOf(5, 330, 100, 8, 6, 62, 370, 100, 10, 20, 30)
    private val tags = mapOf(
        "LINE" to prefix + listOf(11, 21, 31),
        "ARC" to prefix + listOf(40, 100, 50, 51),
        "CIRCLE" to prefix + listOf(40)
    )

    // DxfData also parses numeric groups outside ENTITIES. Reject syntax
    // that could cause an ignored conversion, or introduce geometry in BLOCKS.
    private fun validField(code: Int, value: String): Boolean = when (code) {
        in 10..16, in 20..26, 40, 41, 42, 50, 51 -> metadata.matches(value)
        70 -> value.toIntOrNull() != null
        else -> true
    }

    fun parse(lines: List<String>, fn: Int): List<LineDxf.Edge>? {
        if (fn != 0 && fn !in 3..256) return null
        if (lines.size % 2 != 0 || lines.size > 12320 || lines.any { it.length > 128 }) return null
        if (lines.take(8) != listOf("0", "SECTION", "2", "HEADER", "9", "\$ACADVER", "1", "AC1015")) return null
        val edges = mutableListOf<LineDxf.Edge>()
        var i = 0
        fun take(code: String, value: String): Boolean {
            if (lines.getOrNull(i) != code || lines.getOrNull(i+1) != value) return false
            i += 2
            return true
        }
        for ((section, allowed) in sections) {
            if (!take("0", "SECTION") || !take("2", section)) return null
            if (section != "HEADER" && lines.getOrNull(i) != "0") return null
            while (!take("0", "ENDSEC")) {
                if (i >= lines.size) return null
                if (section == "ENTITIES") {
                    if (lines[i] != "0") return null
                    val kind = lines[i+1]
                    val keys = tags[kind] ?: return null
                    i += 2
                    val values = keys.map { key ->
                        if (lines.getOrNull(i) != key.toString()) return null
                        i += 2
                        lines[i-1]
                    }
                    if (!append(kind, values, fn, edges)) return null
                } else {
                    val code = lines[i].toIntOrNull() ?: return null
                    val value = lines[i+1]
                    if (code !in 0..1071 || code.toString() != lines[i] || !validField(code, value)) return null
                    if (code == 0 && value !in allowed) return null
                    if (section == "HEADER" && code == 2 && value in setOf("ENTITIES", "BLOCKS")) return null
                    i += 2
                }
            }
        }
        if (!take("0", "EOF") || i != lines.size) return null
        return edges
    }

    private fun snap(x: Double): Long? {
        if (!x.isFinite() || abs(x) > 512.0) return null
        val units = x * 1024.0
        // Leave 1e-6 mm around half cells for decimal, degree_trig and
        // product rounding on the pinned binary64 implementation.
        if (abs(units - Math.rint(units)) >= 0.498) return null
        return Math.round(units)
    }

    private fun point(x: Double, y: Double): LineDxf.Point? {
        val a = snap(x) ?: return null
        val b = snap(y) ?: return null
        return LineDxf.Point(a, b)
    }

    private fun append(kind: String, v: List<String>, fn: Int, edges: MutableList<LineDxf.Edge>): Boolean {
        fun read(index: Int) = v[index].takeIf(number::matches)?.toDoubleOrNull()
        if (v[2] != "AcDbEntity" || v[3] != "0" || read(10) != 0.0) return false
        val x = read(8) ?: return false
        val y = read(9) ?: return false
        if (abs(x) > 512.0 || abs(y) > 512.0) return false
        if (kind == "LINE") {
            if (edges.size >= 1024 || v[7] != "AcDbLine" || read(13) != 0.0) return false
            val start = point(x, y) ?: return false
            val end = point(read(11) ?: return false, read(12) ?: return false) ?: return false
            edges.add(LineDxf.Edge(start, end))
            return true
        }
        if (v[7] != "AcDbCircle") return false
        val radius = read(11) ?: return false
        if (radius !in 0.01..512.0) return false
        // With default fa=12 and fs=2, r <= 1.5 implies pi*r < 5.
        val fragments = if (fn > 0) fn else if (radius <= 1.5) 5 else return false
        var start = 0.0
        var span = 360.0
        var n = fragments
        if (kind == "ARC") {
            if (v[12] != "AcDbArc") return false
            start = read(13) ?: return false
            var end = read(14) ?: return false
            if (start !in 0.0..360.0 || end !in 0.0..360.0) return false
            if (end < start) end += 360.0
            span = end - start
            if (span !in 0.01..359.99) return false
            val count = fragments * span / 360.0
            // Exact integer degree inputs keep the product integral. For
            // other angles avoid any ambiguity in the native ceil operation.
            if ((start != Math.rint(start) || end != Math.rint(end)) &&
                abs(count - Math.rint(count)) < 1e-8) return false
            n = ceil(count).toInt()
        }
        if (edges.size + n > 1024) return false
        var previous: LineDxf.Point? = null
        for (j in 0..n) {
            val theta = (start + span * j / n) * (Math.PI / 180.0)
            val current = point(x + radius * StrictMath.cos(theta), y + radius * StrictMath.sin(theta)) ?: return false
            if (previous != null) edges.add(LineDxf.Edge(previous, current))
            previous = current
        }
        return true
    }
}
