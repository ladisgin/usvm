package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** One cache per geometry execution. The native profile and asset map are fixed for its lifetime. */
internal class NativeMeasurements(
    private val assets: Map<String, ByteArray>,
    private val literal: (Any?) -> String,
) {
    private val cache = mutableMapOf<String, Any?>()
    private val fonts = assets.filterKeys { Regex("[a-f0-9]{64}\\.(ttf|otf)").matches(it) }

    fun evaluate(name: String, operands: List<Any?>, onHit: () -> Unit, onMiss: () -> Unit): Any? {
        val labels = operands.getOrNull(0) as? List<*> ?: invalid()
        val values = operands.getOrNull(1) as? List<*> ?: invalid()
        if (operands.size != 2 || labels.size != values.size || labels.any { it != null && it !is String }) invalid()
        val args = when (name) {
            "textmetrics" -> geometryArguments(labels, values, listOf("text", "size", "font"),
                setOf("direction", "language", "script", "halign", "valign", "spacing", "em"))
            "fontmetrics" -> geometryArguments(labels, values, listOf("size", "font", "em"))
            "dxf_dim", "dxf_cross" -> geometryArguments(labels, values, emptyList(),
                setOf("file", "layer", "origin", "scale", "name"))
            else -> invalid()
        }
        val file = if (name.startsWith("dxf_")) {
            val key = args["file"] as? String ?: invalid()
            if (!Regex("[a-f0-9]{64}\\.dxf").matches(key) || key !in assets) invalid()
            key
        } else null
        fun numeric(value: Any?) = value is Number && value.toDouble().isFinite()
        val source = args.entries.joinToString(",", "$name(", ")") { (key, value) ->
            val valid = when (key) {
                "size", "spacing", "em", "scale" -> numeric(value)
                "origin" -> value is List<*> && value.size == 2 && value.all(::numeric)
                else -> value is String && value.length <= 65536
            }
            if (!valid) invalid()
            "$key=${literal(value)}"
        }
        if (cache.containsKey(source)) {
            onHit()
            return cache[source]
        }
        onMiss()
        val files = if (file == null) fonts else mapOf(file to assets.getValue(file))
        val result = runMeasurement(measurementSource(name, source), files)
        return decodeMeasurement(name, result).also { cache[source] = it }
    }

    private fun invalid(): Nothing = unsupportedGeometry("Expected finite, correctly typed measurement arguments and embedded DXF assets")
}

// Normal echo rounds to six significant digits. Emit four exact 16-bit chunks after scaling
// by powers of two, including the sign of zero. Encode strings as pairs of 16-bit words.
private fun measurementSource(name: String, call: String): String {
    val fields = when (name) {
        "textmetrics" -> "pair(r.position),pair(r.size),num(r.ascent),num(r.descent),pair(r.offset),pair(r.advance)"
        "fontmetrics" -> "num(r.nominal.ascent),num(r.nominal.descent),num(r.max.ascent),num(r.max.descent)," +
            "num(r.interline),word(r.font.family),word(r.font.style)"
        "dxf_dim" -> "num(r)"
        "dxf_cross" -> "pair(r)"
        else -> error("Invalid measurement")
    }
    return """
        function split(x,e=0)=x>=1 ? split(x/2,e+1) :
            x>0 && x<0.5 ? split(x*2,e-1) : [e,for(i=[1:4]) floor(x*65536^i)%65536];
        function num(x)=assert(is_num(x) && x-x==0) concat([x<0 || (x==0 && 1/x<0)?-1:1],split(abs(x)));
        function pair(v)=assert(is_list(v) && len(v)==2) [for(x=v) num(x)];
        function word(s)=assert(is_string(s)) [for(c=s) let(n=ord(c)) [floor(n/65536),n%65536]];
        r=$call;
        echo(is_undef(r) ? [] : [$fields]);
    """.trimIndent()
}

private fun runMeasurement(source: String, files: Map<String, ByteArray>): String = try {
    val dir = Files.createTempDirectory("usvm-measure-").toFile()
    try {
        val declarations = buildString {
            for ((name, bytes) in files) {
                dir.resolve(name).writeBytes(bytes)
                if (!name.endsWith(".dxf")) appendLine("use <$name>")
            }
        }
        val input = dir.resolve("query.scad")
        val output = dir.resolve("query.echo")
        input.writeText(declarations + source)
        val process = ProcessBuilder(nativeOpenScadCommand() + listOf("-o", output.path, input.path))
            .directory(dir).apply { environment()["OPENSCADPATH"] = "" }
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0 || output.length() !in 1..65536L)
                unsupportedGeometry("Native measurement failed or exceeded its budget")
            val lines = output.readLines()
            if (lines.any { it.startsWith("ERROR:") || it.contains("Ignoring unknown function") })
                unsupportedGeometry("Native measurement unavailable")
            lines.singleOrNull { it.startsWith("ECHO: ") }?.removePrefix("ECHO: ")
                ?: unsupportedGeometry("Expected one native measurement")
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    } finally {
        dir.deleteRecursively()
    }
} catch (_: IOException) {
    unsupportedGeometry("Cannot run native measurement")
} catch (_: InterruptedException) {
    Thread.currentThread().interrupt()
    unsupportedGeometry("Native measurement interrupted")
}

internal fun decodeMeasurement(name: String, text: String): Any? = try {
    fun JsonElement.tuple(n: Int): JsonArray = asJsonArray.also { require(it.size() == n) }
    fun JsonElement.chunk() = asString.toInt().also { require(it in 0..65535) }
    fun number(encoded: JsonElement): Double {
        val words = encoded.tuple(6)
        val sign = words[0].asString.toInt()
        val exponent = words[1].asString.toInt()
        require((sign == -1 || sign == 1) && exponent in -1073..1024)
        var mantissa = 0.0
        for (i in 2..5) mantissa = mantissa * 65536 + words[i].chunk()
        return Math.scalb(sign * mantissa, exponent - 64).also { require(it.isFinite()) }
    }
    fun pair(encoded: JsonElement) = encoded.tuple(2).map(::number)
    fun word(encoded: JsonElement) = buildString {
        for (pair in encoded.asJsonArray) {
            val code = pair.tuple(2)
            appendCodePoint(code[0].chunk() * 65536 + code[1].chunk())
        }
    }
    fun fields(vararg pairs: Any?) = requireNotNull(ScadObject.create(pairs.toList()))
    val result = JsonParser.parseString(text).asJsonArray
    when {
        result.isEmpty -> null
        name == "dxf_dim" -> number(result.single())
        name == "dxf_cross" -> pair(result.single())
        name == "textmetrics" && result.size() == 6 ->
            fields("position", pair(result[0]), "size", pair(result[1]), "ascent", number(result[2]),
                "descent", number(result[3]), "offset", pair(result[4]), "advance", pair(result[5]))
        name == "fontmetrics" && result.size() == 7 ->
            fields("nominal", fields("ascent", number(result[0]), "descent", number(result[1])),
                "max", fields("ascent", number(result[2]), "descent", number(result[3])),
                "interline", number(result[4]), "font", fields("family", word(result[5]), "style", word(result[6])))
        else -> error("Unknown measurement result")
    }
} catch (_: RuntimeException) {
    unsupportedGeometry("Invalid native measurement result")
}
