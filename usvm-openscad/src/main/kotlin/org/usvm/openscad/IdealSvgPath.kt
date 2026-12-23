package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.io.StringReader
import java.math.BigDecimal
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException
import javax.xml.stream.XMLStreamReader

/** One closed contour in SVG user coordinates. A line has two points, a
 * cubic four, including the start and end in both cases. */
internal class IdealSvgPath(val height: RealInterval, val segments: List<List<VolumeAxes>>)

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

private fun millimetres(text: String?): RealInterval? {
    if (text == null || !text.endsWith("mm")) return null
    return number(text.dropLast(2))?.takeIf { it.lower > 0.0 }
}

private fun contour(text: String, height: RealInterval, charge: () -> Unit): IdealSvgPath? {
    var index = 0
    fun space() {
        while (index < text.length && text[index].isWhitespace()) index++
    }
    fun coordinate(afterCommand: Boolean): RealInterval? {
        val start = index
        space()
        if (!afterCommand) {
            if (text.getOrNull(index) == ',') {
                index++
                space()
            } else if (index == start) return null
        }
        val token = decimal.matchAt(text, index) ?: return null
        index += token.value.length
        return number(token.value)
    }

    val segments = mutableListOf<List<VolumeAxes>>()
    var current: VolumeAxes = emptyList()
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
        val count = when (command) {
            'M', 'm' -> if (current.isEmpty()) 1 else return null
            'L', 'l' -> if (current.isNotEmpty()) 1 else return null
            'C', 'c' -> if (current.isNotEmpty()) 3 else return null
            'Z', 'z' -> {
                space()
                if (index != text.length || segments.size < 2) return null
                charge()
                segments.add(listOf(current, segments.first().first()))
                return IdealSvgPath(height, segments)
            }
            else -> return null
        }
        val points = mutableListOf(current)
        for (p in 0 until count) {
            charge()
            // All relative control points refer to the previous endpoint.
            val point = List(2) { axis ->
                val x = coordinate(explicit && p == 0 && axis == 0) ?: return null
                if (current.isEmpty() || command.isUpperCase()) x else current[axis] + x
            }
            if (point.any { it.lower < -4096 || it.upper > 4096 }) return null
            points.add(point)
        }
        if (current.isNotEmpty()) segments.add(points)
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
    name == "id" -> true
    tag == "svg" -> name in setOf("width", "height") || name == "version" && value == "1.1"
    tag in setOf("path", "stop") && name == "style" -> style(tag, value)
    tag == "path" -> name == "d" || paint(tag, name, value)
    tag == "namedview" -> name in setOf("pagecolor", "bordercolor", "borderopacity", "showgrid")
    tag == "stop" -> name == "offset" && number(value)?.let { it.lower >= 0 && it.upper <= 1 } == true ||
        paint(tag, name, value)
    else -> false
}

private fun XMLStreamReader.readContour(charge: () -> Unit): IdealSvgPath? {
    if (version != null && version != "1.0" ||
        characterEncodingScheme?.equals("UTF-8", ignoreCase = true) == false) return null
    var height: RealInterval? = null
    var path: String? = null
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
                    if (tag != "svg" || millimetres(getAttributeValue(null, "width")) == null) return null
                    height = millimetres(getAttributeValue(null, "height")) ?: return null
                }
                "svg" -> when (tag) {
                    "path" -> {
                        if (path != null) return null
                        path = getAttributeValue(null, "d") ?: return null
                    }
                    "defs", "namedview" -> Unit
                    else -> return null
                }
                "defs" -> if (tag != "linearGradient") return null
                "linearGradient" -> if (tag != "stop") return null
                else -> return null
            }
            stack.add(tag)
        }
        XMLStreamConstants.END_ELEMENT -> stack.removeAt(stack.lastIndex)
        XMLStreamConstants.CHARACTERS -> if (!isWhiteSpace) return null
        XMLStreamConstants.END_DOCUMENT -> break
        else -> return null
    }
    return contour(path ?: return null, height ?: return null, charge)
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
