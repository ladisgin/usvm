package org.usvm.openscad

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.Strictness
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

private fun unsupportedGeometry(reason: String): Nothing = throw UnsupportedOperationException(reason)

/** Intern CSG by operator, concrete argument values and ordered child handles. Each instance
 * belongs to one finite-domain analysis. Only roots demanded by a query are rendered. */
internal class GeometryExecution(
    private val maxNodes: Int,
    private val maxEvaluations: Int,
    private val measure: (String, String) -> Boolean = ::measureGeometry,
) {
    private data class Shape(val handle: Int)
    private data class Node(val call: String, val children: List<Shape>)
    private data class Query(val contract: String, val roots: List<Shape>)

    private val nodes = mutableListOf<Node>()
    private val handles = mutableMapOf<Node, Shape>()
    private val results = mutableMapOf<Query, Boolean>()
    val nodeCount get() = nodes.size
    var evaluations = 0
        private set
    var cacheHits = 0
        private set

    private fun shapes(value: Any?): List<Shape> = vector(value).map {
        it as? Shape ?: unsupportedGeometry("Expected a CSG child")
    }

    fun node(operands: List<Any?>): List<Any> {
        val name = operands[0] as? String
        if (name !in operators) unsupportedGeometry("Unsupported CSG operator: $name")
        val labels = vector(operands[1])
        val values = vector(operands[2])
        if (labels.size != values.size) unsupportedGeometry("CSG argument label count differs from value count")
        if (name == "background" && values.isNotEmpty()) unsupportedGeometry("Unexpected background argument")
        val args = values.indices.joinToString(",") { index ->
            val label = labels[index]
            if (label != null && (label !is String || !identifier.matches(label))) {
                unsupportedGeometry("Invalid CSG argument name")
            }
            (if (label == null) "" else "$label=") + scadValue(values[index])
        }
        val call = if (name == "background") "%union()" else "$name($args)"
        val node = Node(call, shapes(operands[3]))
        val shape = handles.getOrPut(node) {
            if (nodes.size >= maxNodes) throw DiagramBudgetExceeded("CSG node budget exceeded")
            nodes.add(node)
            Shape(nodes.lastIndex)
        }
        return listOf(shape)
    }

    fun check(operands: List<Any?>): Boolean {
        val contract = operands[0] as? String ?: unsupportedGeometry("Expected a geometry query string")
        val query = Query(contract, shapes(operands[1]))
        results[query]?.let { cacheHits++; return it }
        val source = render(query.roots)
        if (evaluations >= maxEvaluations) throw DiagramBudgetExceeded("Geometry evaluation budget exceeded")
        evaluations++
        val passed = measure(source, contract)
        results[query] = passed
        return passed
    }

    private fun render(roots: List<Shape>): String = buildString {
        val levels = ArrayDeque<Iterator<Shape>>()
        levels.addLast(roots.iterator())
        var expanded = 0
        while (levels.isNotEmpty()) {
            val level = levels.last()
            if (!level.hasNext()) {
                levels.removeLast()
                if (levels.isNotEmpty()) append("}\n")
                continue
            }
            if (++expanded > maxNodes) throw DiagramBudgetExceeded("Expanded CSG node budget exceeded")
            val node = nodes[level.next().handle]
            if (length.toLong() + node.call.length > 16L * 1024 * 1024) {
                throw DiagramBudgetExceeded("Expanded CSG source exceeds 16 MiB")
            }
            append(node.call)
            if (node.children.isEmpty()) append(";\n") else {
                append("{\n")
                levels.addLast(node.children.iterator())
            }
        }
    }

    private companion object {
        val operators = setOf(
            "cube", "sphere", "cylinder", "polyhedron", "circle", "square", "polygon", "text",
            "union", "difference", "intersection", "hull", "minkowski", "translate", "scale", "rotate",
            "resize", "mirror", "multmatrix", "linear_extrude", "rotate_extrude", "color", "offset",
            "projection", "render", "background",
        )
        val identifier = Regex("""\$?[A-Za-z_][A-Za-z_0-9]*""")

        fun vector(value: Any?) = value as? List<*> ?: unsupportedGeometry("Expected a CSG vector")

        fun scadValue(value: Any?, depth: Int = 0): String {
            if (depth > 128) throw DiagramBudgetExceeded("CSG argument nesting exceeds 128")
            return when (value) {
                null -> "undef"
                is Boolean -> value.toString()
                is Number -> value.toDouble().takeIf { it.isFinite() }?.toString()
                    ?: unsupportedGeometry("Non-finite CSG argument")
                is List<*> -> value.joinToString(",", "[", "]") { scadValue(it, depth + 1) }
                is String -> buildString {
                    append('"')
                    for (c in value) append(when (c) {
                        '\\' -> "\\\\"
                        '"' -> "\\\""
                        '\n' -> "\\n"
                        '\r' -> "\\r"
                        '\t' -> "\\t"
                        else -> if (c.isISOControl()) unsupportedGeometry("Control character in CSG argument") else c
                    })
                    append('"')
                }
                else -> unsupportedGeometry("Unsupported CSG argument type")
            }
        }
    }
}

private fun measureGeometry(source: String, contract: String): Boolean {
    val kernel = System.getenv("USVM_OPENSCAD_GEOMETRY_KERNEL")
        ?: unsupportedGeometry("Geometry kernel path is missing")
    val python = System.getenv("USVM_OPENSCAD_PYTHON") ?: if (File.separatorChar == '\\') "python" else "python3"
    val timeout = System.getenv("USVM_OPENSCAD_GEOMETRY_TIMEOUT")?.let {
        it.toLongOrNull()?.takeIf { seconds -> seconds > 0 } ?: unsupportedGeometry("Invalid geometry timeout")
    } ?: 30L
    try {
        val dir = Files.createTempDirectory("usvm-csg-").toFile()
        try {
            val model = dir.resolve("model.scad").apply { writeText(source) }
            val output = dir.resolve("response")
            val errors = dir.resolve("errors")
            val process = ProcessBuilder(python, "-E", "-S", "-B", kernel, model.path, contract, "--timeout", timeout.toString())
                .redirectOutput(output).redirectError(errors).start()
            val terminate = Thread {
                process.descendants().use { descendants -> descendants.forEach { it.destroyForcibly() } }
                process.destroyForcibly()
            }
            Runtime.getRuntime().addShutdownHook(terminate)
            try {
                if (!process.waitFor(timeout, TimeUnit.SECONDS)) throw DiagramBudgetExceeded("Geometry kernel timeout")
                if (process.exitValue() == 3) throw DiagramBudgetExceeded("Geometry kernel timeout")
                if (process.exitValue() != 0) {
                    val detail = errors.bufferedReader().use { reader ->
                        val buffer = CharArray(2048)
                        String(buffer, 0, reader.read(buffer).coerceAtLeast(0)).trim()
                    }
                    unsupportedGeometry("Geometry kernel failed: ${detail.ifEmpty { "exit ${process.exitValue()}" }}")
                }
                if (output.length() > 1024 * 1024) unsupportedGeometry("Oversized geometry kernel response")
                val response = output.bufferedReader().use {
                    GsonBuilder().setStrictness(Strictness.STRICT).create().fromJson(it, JsonObject::class.java)
                }
                val result = response?.get("passed")
                if (result == null || !result.isJsonPrimitive || !result.asJsonPrimitive.isBoolean) {
                    unsupportedGeometry("Geometry kernel response is missing a boolean passed field")
                }
                return result.asBoolean
            } finally {
                if (process.isAlive) terminate.run()
                Runtime.getRuntime().removeShutdownHook(terminate)
            }
        } finally {
            dir.deleteRecursively()
        }
    } catch (e: IOException) {
        unsupportedGeometry("Geometry kernel I/O failure: ${e.message}")
    } catch (e: JsonParseException) {
        unsupportedGeometry("Invalid geometry kernel response: ${e.message}")
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw DiagramBudgetExceeded("Geometry kernel interrupted")
    }
}
