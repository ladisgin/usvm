package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.io.StringReader
import java.math.BigDecimal
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException
import javax.xml.stream.XMLStreamReader

/** One shape in millimetres, before reflecting Y. A line has two points,
 * a cubic four. An arc has its entire bounding box between its endpoints.
 * Each end is an exclusive index in the segment list. */
internal class IdealSvgPath(
    val height: RealInterval, val segments: List<List<VolumeAxes>>, val ends: List<Int>,
)

private const val SVG = "http://www.w3.org/2000/svg"
private const val SODIPODI = "http://sodipodi.sourceforge.net/DTD/sodipodi-0.dtd"
private const val INKSCAPE = "http://www.inkscape.org/namespaces/inkscape"
private val decimal = Regex("""[-+]?(?:[0-9]{1,12}(?:\.[0-9]{0,16})?|\.[0-9]{1,16})(?:[eE][-+]?[0-9]{1,2})?""")

private fun number(text: String): RealInterval? {
    if (!decimal.matches(text)) return null
    val x = text.toDouble()
    if (x !in -4096.0..4096.0) return null
    val rounding = BigDecimal(x).compareTo(BigDecimal(text))
    return RealInterval(if (rounding > 0) Math.nextDown(x) else x, if (rounding < 0) Math.nextUp(x) else x)
}

private class SvgViewport(val height: RealInterval, val scale: RealInterval?)
private val mmPerInch = requireNotNull(number("25.4"))

// In 2021.01 a unitless viewport uses the default import DPI (72).
// Explicit px uses 96. Without a viewBox retain the original mm profile.
private fun XMLStreamReader.viewport(): SvgViewport? {
    val width = getAttributeValue(null, "width") ?: return null
    val height = getAttributeValue(null, "height") ?: return null
    val unit = when {
        width.endsWith("mm") && height.endsWith("mm") -> "mm"
        width.endsWith("px") && height.endsWith("px") -> "px"
        else -> ""
    }
    val w = width.removeSuffix(unit)
    val h = height.removeSuffix(unit)
    val x = number(w) ?: return null
    val y = number(h) ?: return null
    if (x.lower <= 0 || y.lower <= 0) return null
    val box = getAttributeValue(null, "viewBox")
        ?: return if (unit == "mm") SvgViewport(y, null) else null
    val fields = box.trim().split(Regex("""\s+"""), limit = 5)
    if (fields.size != 4) return null
    val v = fields.map { number(it) ?: return null }
    if (v[0].lower != 0.0 || v[1].lower != 0.0 || v[2].lower <= 0 || v[3].lower <= 0) return null
    // Equal aspect ratios leave neither a letterbox shift nor a choice
    // of alignment. Compare the source decimals before rounding.
    if ((BigDecimal(w) * BigDecimal(fields[3])).compareTo(BigDecimal(h) * BigDecimal(fields[2])) != 0) return null
    val mm = when (unit) {
        "mm" -> y
        "px" -> y * mmPerInch / RealInterval(96.0, 96.0)
        else -> y * mmPerInch / RealInterval(72.0, 72.0)
    }
    return SvgViewport(mm, mm / v[3])
}

private class SvgArc(val rx: RealInterval, val ry: RealInterval, val large: Boolean) {
    fun enclosure(a: VolumeAxes, b: VolumeAxes): VolumeAxes? {
        val delta = List(2) { i -> b[i] - a[i] }
        // In 2021.01 nearly equal endpoint directions can round to the
        // same angle and turn a short arc into a complete revolution.
        // Decline ill-conditioned chords below a relative length guard.
        val guard = maxOf(rx.upper, ry.upper) * 1e-6
        if (delta.all { it.lower <= guard && it.upper >= -guard }) return null
        fun magnitude(x: RealInterval) = RealInterval(0.0, maxOf(-x.lower, x.upper))
        val chord = magnitude(delta[0]) + magnitude(delta[1])
        val radius = RealInterval(minOf(rx.lower, ry.lower), maxOf(rx.upper, ry.upper))
        // Map the ellipse to a unit circle. A minor arc lies in the disk
        // with its chord as diameter. Mapping back costs at most rMax/rMin,
        // independent of rotation, sweep and SVG's uniform radius correction.
        val diameter = (chord * radius / radius).upper
        if (!large) {
            val half = RealInterval(.5, .5)
            return List(2) { i -> (a[i] + b[i] + RealInterval(-diameter, diameter)) * half }
        }
        // A major arc is within a full ellipse diameter of its start.
        // If the supplied radii were too small, SVG enlarges them until
        // the normalized chord is a diameter, bounded as above.
        val reach = maxOf(2 * radius.upper, diameter)
        return List(2) { i -> a[i] + RealInterval(-reach, reach) }
    }
}

private fun contour(text: String, viewport: SvgViewport, polygon: Boolean, charge: () -> Unit): IdealSvgPath? {
    var index = 0
    var canFollowWithDot = false
    fun space() {
        while (index < text.length && text[index].isWhitespace()) index++
    }
    fun coordinate(afterCommand: Boolean, flag: Boolean = false): RealInterval? {
        val start = index
        space()
        if (!afterCommand) {
            if (text.getOrNull(index) == ',') {
                index++
                space()
            } else if (index == start) {
                // The 2021.01 path reader splits "35.97.2" and "9-1",
                // but not "9+1", "9..1" or "9e0.1" as two coordinates.
                if (polygon) return null
                when (text.getOrNull(index)) {
                    '-' -> Unit
                    '.' -> if (!canFollowWithDot) return null
                    else -> return null
                }
            }
        }
        val token = decimal.matchAt(text, index)?.value ?: return null
        if (flag && token != "0" && token != "1") return null
        // In a path the native importer treats the minus after uppercase
        // E as the start of another coordinate.
        if (!polygon && "E-" in token) return null
        canFollowWithDot = '.' in token && token.last() != '.' && !token.contains('e', ignoreCase = true)
        index += token.length
        return number(token)
    }

    val segments = mutableListOf<List<VolumeAxes>>()
    val ends = mutableListOf<Int>()
    var current: VolumeAxes = emptyList()
    var start: VolumeAxes? = null
    var previousControl: VolumeAxes? = null
    var command = ' '
    while (segments.size < 512) {
        val before = index
        space()
        val token = text.getOrNull(index) ?: return null
        val explicit = token.isLetter()
        if (explicit) {
            command = token
            index++
        } else index = before
        val move = command == 'M' || command == 'm'
        val count = when (command) {
            'M', 'm' -> if (start == null) 1 else return null
            'L', 'l', 'A', 'a' -> if (start != null) 1 else return null
            'S', 's' -> if (start != null) 2 else return null
            'C', 'c' -> if (start != null) 3 else return null
            'Z', 'z' -> {
                val origin = start ?: return null
                if (segments.size - (ends.lastOrNull() ?: 0) < 2) return null
                charge()
                segments.add(listOf(current, origin))
                ends.add(segments.size)
                space()
                if (index == text.length) {
                    val k = viewport.scale
                    val mapped = if (k == null) segments else segments.map { edge ->
                        edge.map { point -> point.map { it * k } }
                    }
                    return IdealSvgPath(viewport.height, mapped, ends)
                }
                // A relative moveto after Z starts at the previous
                // subpath's origin, without a connecting edge.
                current = origin
                start = null
                previousControl = null
                command = ' '
                continue
            }
            else -> return null
        }
        val points = mutableListOf(current)
        if (command == 'S' || command == 's') {
            charge()
            val previous = previousControl
            points.add(if (previous == null) current else List(2) { i -> current[i] + (current[i] - previous[i]) })
        }
        val arc = if (command == 'A' || command == 'a') {
            repeat(3) { charge() }
            val rx = coordinate(explicit) ?: return null
            val ry = coordinate(false) ?: return null
            if (rx.lower <= 0 || ry.lower <= 0) return null
            coordinate(false) ?: return null // x-axis rotation
            val large = coordinate(false, flag = true) ?: return null
            coordinate(false, flag = true) ?: return null // sweep
            SvgArc(rx, ry, large.lower == 1.0)
        } else null
        for (p in 0 until count) {
            charge()
            // All relative control points refer to the previous endpoint.
            val point = List(2) { axis ->
                val x = coordinate(arc == null && explicit && p == 0 && axis == 0) ?: return null
                if (current.isEmpty() || command.isUpperCase()) x else current[axis] + x
            }
            points.add(point)
        }
        if (arc != null) points.add(1, arc.enclosure(current, points.last()) ?: return null)
        if (points.any { point -> point.any { it.lower < -4096 || it.upper > 4096 } }) return null
        previousControl = if (points.size == 4) points[2] else null
        if (move) start = points.last() else segments.add(points)
        current = points.last()
        if (command == 'M') command = 'L'
        if (command == 'm') command = 'l'
    }
    return null
}

private val colour = Regex("none|black|white|#[0-9a-fA-F]{3}(?:[0-9a-fA-F]{3})?")

private fun paint(tag: String, name: String, value: String): Boolean = if (tag == "stop") {
    when (name) {
        "stop-color" -> colour.matches(value)
        "stop-opacity" -> number(value)?.let { it.lower >= 0 && it.upper <= 1 } == true
        else -> false
    }
} else {
    when (name) {
        "fill", "stroke" -> colour.matches(value)
        "fill-opacity", "stroke-opacity" -> number(value) == RealInterval(1.0, 1.0)
        "stroke-width" -> number(value)?.lower?.let { it > 0 } == true
        "stroke-linecap" -> value in setOf("butt", "round", "square")
        "stroke-linejoin" -> value in setOf("miter", "round", "bevel")
        else -> false
    }
}

private fun style(tag: String, value: String): Boolean {
    if (value.length > 512) return false
    val seen = mutableSetOf<String>()
    return value.trim().removeSuffix(";").split(';').all { declaration ->
        val field = declaration.substringBefore(':').trim()
        seen.add(field) && paint(tag, field, declaration.substringAfter(':', "").trim())
    }
}

// Closed paths in the 2021.01 importer are filled even with fill="none".
// Accept inert editor metadata, but no style sheets, references or transforms.
private fun attribute(tag: String, name: String, value: String): Boolean = when {
    name == "id" || name == "data-name" -> true
    tag == "svg" -> name in setOf("width", "height", "viewBox") || name == "version" && value == "1.1"
    tag in setOf("path", "polygon", "stop") && name == "style" -> style(tag, value)
    tag in setOf("path", "polygon") && name == "opacity" ->
        number(value)?.let { it.lower > 0 && it.upper <= 1 } == true
    tag == "path" -> name == "d" || paint(tag, name, value)
    tag == "polygon" -> name == "points" || paint(tag, name, value)
    tag == "namedview" -> name in setOf("pagecolor", "bordercolor", "borderopacity", "showgrid")
    tag == "stop" -> name == "offset" && number(value)?.let { it.lower >= 0 && it.upper <= 1 } == true ||
        paint(tag, name, value)
    else -> false
}

private fun XMLStreamReader.readContour(charge: () -> Unit): IdealSvgPath? {
    if (version != null && version != "1.0" ||
        characterEncodingScheme?.equals("UTF-8", ignoreCase = true) == false) return null
    var frame: SvgViewport? = null
    var path: String? = null
    var polygon = false
    val stack = mutableListOf<String>()
    var elements = 0
    while (hasNext()) when (next()) {
        XMLStreamConstants.START_ELEMENT -> {
            charge()
            if (++elements > 32 || attributeCount > 32 || namespaceCount > 8) return null
            val tag = localName
            if (tag == "namedview") {
                if (namespaceURI != SODIPODI || prefix != "sodipodi") return null
            } else if (namespaceURI != SVG || !prefix.isNullOrEmpty()) return null
            for (i in 0 until attributeCount) {
                val name = getAttributeLocalName(i)
                val valid = when (getAttributeNamespace(i)) {
                    null, "" -> attribute(tag, name, getAttributeValue(i))
                    INKSCAPE -> tag == "namedview" || name in setOf("version", "swatch")
                    SODIPODI -> name in setOf("nodetypes", "docname")
                    else -> false
                }
                if (!valid) return null
            }
            when (stack.lastOrNull()) {
                null -> {
                    if (tag != "svg") return null
                    frame = viewport() ?: return null
                }
                "svg", "g" -> when (tag) {
                    "path", "polygon" -> {
                        if (path != null) return null
                        polygon = tag == "polygon"
                        val raw = getAttributeValue(null, if (polygon) "points" else "d") ?: return null
                        // Polygon points are coordinate pairs, never path commands.
                        if (polygon && raw.any { it.isLetter() && it != 'E' && it != 'e' }) return null
                        path = if (polygon) "M${raw}Z" else raw
                    }
                    "g" -> Unit
                    "title" -> if (stack.last() != "svg" || attributeCount != 0) return null
                    "defs", "namedview" -> if (stack.last() != "svg") return null
                    else -> return null
                }
                "defs" -> if (tag != "linearGradient") return null
                "linearGradient" -> if (tag != "stop") return null
                else -> return null
            }
            stack.add(tag)
        }
        XMLStreamConstants.END_ELEMENT -> stack.removeAt(stack.lastIndex)
        XMLStreamConstants.CHARACTERS -> if (!isWhiteSpace && stack.lastOrNull() != "title") return null
        XMLStreamConstants.END_DOCUMENT -> break
        else -> return null
    }
    return contour(path ?: return null, frame ?: return null, polygon, charge)
}

/** Read embedded data only. Restrict encoding before XML decoding and
 * disallow declarations, entity references and external resource access. */
internal fun readIdealSvg(bytes: ByteArray, charge: () -> Unit): IdealSvgPath? {
    if (bytes.size !in 1..65536) return null
    val text = bytes.toString(Charsets.US_ASCII)
    if ("<!" in text || '&' in text || text.any { it !in ' '..'~' && it !in "\r\n\t" }) return null
    val factory = XMLInputFactory.newFactory()
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false)
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
    return try {
        val reader = factory.createXMLStreamReader(StringReader(text))
        try {
            reader.readContour(charge)
        } finally {
            reader.close()
        }
    } catch (_: XMLStreamException) {
        null
    }
}
