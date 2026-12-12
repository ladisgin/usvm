package org.usvm.openscad

/**
 * Object identity is deliberately distinct from OpenSCAD equality. In particular,
 * two objects with equal members may iterate in different orders. The decision
 * diagram must never intern those objects as one leaf. The backing map is private
 * and filled only during construction, including the binding of methods to this.
 */
internal class ScadObject private constructor(fields: Map<String, Any?>) : Map<String, Any?> by fields {
    companion object {
        private val identifier = Regex("[a-zA-Z_$][a-zA-Z_0-9]*")

        fun validSource(value: Any?): Boolean = value is ScadObject || (value is List<*> && value.all {
            it is List<*> && it.size in 1..2 && it[0] is String
        })

        fun create(args: List<Any?>): ScadObject? {
            val fields = linkedMapOf<String, Any?>()
            for (i in args.indices step 2) {
                val label = args[i]
                val value = args[i + 1]
                when {
                    label is String -> fields[label] = value
                    label != null -> return null
                    value is ScadObject -> fields.putAll(value)
                    value is List<*> -> for (raw in value) {
                        val item = raw as? List<*> ?: return null
                        val key = item.firstOrNull() as? String ?: return null
                        when (item.size) {
                            1 -> fields.remove(key)
                            2 -> fields[key] = item[1]
                            else -> return null
                        }
                    }
                    else -> return null
                }
            }
            val result = ScadObject(fields)
            for (entry in fields.entries) {
                val value = entry.value
                if (value is FunctionValue && value.acceptsReceiver) {
                    entry.setValue(FunctionValue(value.key, value.captured, acceptsReceiver = true,
                        receiver = result, display = value.display))
                }
            }
            return result
        }

        private fun quotedString(key: String) = buildString {
            append('"')
            for (c in key) append(when (c) {
                '\t' -> "\\t"
                '\n' -> "\\n"
                '\r' -> "\\r"
                '"' -> "\\\""
                '\\' -> "\\\\"
                else -> c
            })
            append('"')
        }
    }

    fun render(): String {
        if (isEmpty()) return "{ }"
        return entries.joinToString(", ", "{ ", " }") { (key, value) ->
            // The OpenSCAD 2026 printer also treats the empty key as an identifier.
            val name = if (key.isEmpty() || identifier.matches(key)) key else quotedString(key)
            val text = if (value is String) quotedString(value) else ValueOperations.render(value)
            "$name : $text"
        }
    }
}
