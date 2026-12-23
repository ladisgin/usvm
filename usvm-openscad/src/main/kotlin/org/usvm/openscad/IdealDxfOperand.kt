package org.usvm.openscad

/**
 * Recognize a bounded ASCII DXF operand without claiming it contains a
 * closed contour. Only the 2021.01 CGAL profile supplies assets here.
 * No drawing coordinate can become a seed or an interior/exterior bound.
 */
internal class IdealDxfOperands(private val assets: Map<String, ByteArray>, private val charge: () -> Unit) {
    private val checked = mutableSetOf<String>()

    fun accepts(node: BoundsNode): Boolean {
        val file = node.values.getOrNull(node.labels.indexOf("file")) as? String ?: return false
        if (!file.endsWith(".dxf") || node.children.isNotEmpty()) return false
        val data = assets[file] ?: return false
        val args = geometryArguments(node.labels, node.values, listOf("file"),
            setOf("convexity", "\$fn", "\$fa", "\$fs"))
        for ((label, value) in args) {
            if (label == "file") continue
            val n = (value as? Number)?.toDouble() ?: return false
            if (n !in 0.0..1e6) return false
            when (label) {
                "convexity" -> if (n < 1 || n != Math.rint(n)) return false
                "\$fn" -> if (n != 0.0 && (n < 3 || n != Math.rint(n))) return false
                else -> if (n < .01) return false
            }
        }
        if (file !in checked) {
            if (!drawing(data)) return false
            checked.add(file)
        }
        return true
    }

    private val decimal = Regex("-?[0-9]{1,6}(?:[.][0-9]{1,16})?")

    // A structural check only. Accept a unit header, layer/linetype tables
    // and a nonempty ENTITIES section of planar lines, arcs and circles.
    private fun drawing(data: ByteArray): Boolean {
        if (data.size !in 1..131072) return false
        val text = data.toString(Charsets.US_ASCII).replace("\r\n", "\n").removeSuffix("\n")
        if (text.any { it != '\n' && it !in ' '..'~' }) return false
        val lines = text.split('\n', limit = 16385).map { it.trim(' ') }
        if (lines.size % 2 != 0 || lines.any { it.length !in 1..128 }) return false
        var i = 0
        fun take(code: String, value: String): Boolean {
            if (lines.getOrNull(i) != code || lines.getOrNull(i + 1) != value) return false
            i += 2
            return true
        }
        if (!take("0", "SECTION")) return false
        if (take("2", "HEADER")) {
            if (!take("9", "\$INSUNITS") || !take("70", "4") ||
                !take("0", "ENDSEC") || !take("0", "SECTION")) return false
        }
        if (take("2", "TABLES")) {
            while (take("0", "TABLE")) {
                if (!take("2", "LTYPE") && !take("2", "LAYER")) return false
                while (!take("0", "ENDTAB")) {
                    charge()
                    val code = lines.getOrNull(i)?.toIntOrNull() ?: return false
                    val value = lines[i + 1]
                    when (code) {
                        0 -> if (value != "LTYPE" && value != "LAYER") return false
                        2, 3, 6 -> Unit
                        40, 49 -> if (!decimal.matches(value)) return false
                        62, 70, 72, 73 -> if (value.toIntOrNull() == null) return false
                        else -> return false
                    }
                    i += 2
                }
            }
            if (!take("0", "ENDSEC") || !take("0", "SECTION")) return false
        }
        if (!take("2", "ENTITIES")) return false
        var count = 0
        while (!take("0", "ENDSEC")) {
            charge()
            if (++count > 1024 || lines.getOrNull(i) != "0") return false
            val kind = lines[i + 1]
            i += 2
            if (!take("8", "0")) return false
            val fields = mutableMapOf<String, Double>()
            while (i < lines.size && lines[i] != "0") {
                val value = lines[i + 1].takeIf(decimal::matches)?.toDoubleOrNull() ?: return false
                if (fields.size >= 5 || fields.put(lines[i], value) != null) return false
                i += 2
            }
            val x = fields["10"] ?: return false
            val y = fields["20"] ?: return false
            when (kind) {
                "LINE" -> if (fields.size != 4 || "11" !in fields || "21" !in fields ||
                    x == fields["11"] && y == fields["21"]) return false
                "CIRCLE", "ARC" -> {
                    if ((fields["40"] ?: return false) <= 0.0) return false
                    if (kind == "CIRCLE" && fields.size != 3) return false
                    if (kind == "ARC" && (fields.size != 5 || "50" !in fields || "51" !in fields ||
                        fields["50"] == fields["51"])) return false
                }
                else -> return false
            }
        }
        return count > 0 && take("0", "EOF") && i == lines.size
    }
}
