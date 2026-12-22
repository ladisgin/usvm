package org.usvm.openscad

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** Match source occurrences across final CSGs from the same finite-domain execution.
 * A source occurrence is a syntactic instance, not an assertion about design intent. */
internal class ProbeTracking(val axis: Int, private val parameter: String, val choices: JsonArray) {
    private val frames = arrayOfNulls<JsonObject>(choices.size())
    private val keys = linkedMapOf<List<*>, Int>()
    private val paths = ProbePathBudget()

    fun record(index: Int, value: Any?, geometry: GeometryExecution) {
        if (frames[index] != null) unsupportedGeometry("Overlapping tracking paths")
        frames[index] = geometry.trackingFrame(value, keys, paths).apply { add("value", choices[index]) }
    }

    private fun match(reference: JsonObject, index: Int, current: JsonArray): JsonObject {
        val matches = (0 until current.size()).filter {
            val pair = current[it].asJsonObject
            pair["key"] == reference["key"] && pair["cap"] == reference["cap"] &&
                pair["operator"] == reference["operator"]
        }
        val result = JsonObject().apply { addProperty("reference", index) }
        val state = when {
            reference["occurrences"].asInt > 1 -> "ambiguous"
            matches.isEmpty() -> "unobserved"
            matches.size > 1 || current[matches.first()].asJsonObject["occurrences"].asInt > 1 -> "ambiguous"
            // A switch of cross section must not qualify as motion of a tracked probe.
            current[matches.single()].asJsonObject.getAsJsonObject("radialChoice")?.get("position") !=
                reference.getAsJsonObject("radialChoice")?.get("position") -> "position_changed"
            else -> {
                val pair = current[matches.single()].asJsonObject
                result.addProperty("current", matches.single())
                result.addProperty("cutterChanged", pair["faces"] != reference["faces"])
                result.addProperty("probeChanged", pair["inner"] != reference["inner"] || pair["outer"] != reference["outer"])
                "matched"
            }
        }
        result.addProperty("state", state)
        return result
    }

    fun report(): JsonObject? {
        if (frames.any { it == null }) return null
        val ordered = frames.requireNoNulls()
        val base = ordered.first().getAsJsonArray("pairs")
        val comparisons = JsonArray()
        for (i in 1 until ordered.size) {
            val current = ordered[i].getAsJsonArray("pairs")
            val matches = JsonArray()
            base.forEachIndexed { index, ref -> matches.add(match(ref.asJsonObject, index, current)) }
            comparisons.add(JsonObject().apply {
                addProperty("index", i)
                add("matches", matches)
            })
        }
        return JsonObject().apply {
            addProperty("parameter", parameter)
            add("keys", Gson().toJsonTree(keys.keys))
            add("frames", JsonArray().apply { ordered.forEach { add(it) } })
            add("comparisons", comparisons)
        }
    }
}
