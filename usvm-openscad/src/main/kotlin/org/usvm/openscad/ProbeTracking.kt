package org.usvm.openscad

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject

internal data class ProbeSlot(
    val frame: Int, val index: Int, val values: List<Double>, val occurrences: Int = 0,
)

// The frontend appends index and input vector only to single-iterator, direct two-item loops.
internal fun probeSlot(frameIndex: Int, frame: List<*>): ProbeSlot? {
    if ((frame[6] as? String).isNullOrBlank()) return null
    val index = when ((frame[8] as? Number)?.toDouble()) {
        0.0 -> 0
        1.0 -> 1
        else -> return null
    }
    val raw = frame[9] as? List<*> ?: return null
    if (raw.size != 2) return null
    val values = raw.map { (it as? Number)?.toDouble()?.takeIf { n -> n.isFinite() && n != 0.0 } ?: return null }
    if ((values[0] > 0) == (values[1] > 0) || (frame[7] as? Number)?.toDouble() != values[index]) return null
    return ProbeSlot(frameIndex, index, values)
}

private data class SignedPosition(val index: Int, val positive: Boolean)

internal data class ProbeKey(val exact: List<*>, val slot: ProbeSlot? = null) {
    // Replace just the iterator value. The marker cannot equal a SCAD literal or vector.
    val signed: List<*>? = slot?.let { s ->
        exact.mapIndexed { i, frame ->
            if (i == s.frame) (frame as List<*>).take(7) + SignedPosition(s.index, s.values[s.index] > 0) else frame
        }
    }
}

internal class ProbeSites {
    val counts = mutableMapOf<List<*>, Int>() // All cutters, including ones hidden from the report.
    val pairs = mutableListOf<ProbeKey>() // Only emitted pairs, in report order.
}

/** Match source occurrences across final CSGs from the same finite-domain execution.
 * A source occurrence is a syntactic instance, not an assertion about design intent. */
internal class ProbeTracking(
    val axis: Int, private val parameter: String, val choices: JsonArray, trackSignedSlots: Boolean = false,
) {
    private val frames = arrayOfNulls<JsonObject>(choices.size())
    private val keys = linkedMapOf<List<*>, Int>()
    private val paths = ProbePathBudget()
    private val sites = if (trackSignedSlots) List(choices.size()) { ProbeSites() } else null

    fun record(index: Int, value: Any?, geometry: GeometryExecution) {
        if (frames[index] != null) unsupportedGeometry("Overlapping tracking paths")
        frames[index] = geometry.trackingFrame(value, keys, paths, sites?.get(index) ?: ProbeSites())
            .apply { add("value", choices[index]) }
    }

    private fun sameProbe(a: JsonObject, b: JsonObject) = a["cap"] == b["cap"] && a["operator"] == b["operator"]
    private fun position(pair: JsonObject) = pair.getAsJsonObject("radialChoice")?.get("position")

    private class SlotMatches(
        val indices: List<Int> = emptyList(), val ambiguous: Boolean = false, val changed: Set<Int> = emptySet(),
    )

    // Require one consistent series across the entire input domain. A key can be hidden
    // by truncation or filtering, so compare exact identities against the full census.
    private fun signedMatches(reference: JsonObject, index: Int, frames: List<JsonArray>): SlotMatches? {
        val all = sites ?: return null
        val signed = all.first().pairs[index].signed ?: return null
        // Duplicates and exact conflicts invalidate the entire series, regardless
        // of the order of neighbours. Section changes are local diagnostics.
        val indices = all.mapIndexed { i, frame ->
            val matches = frame.pairs.indices.filter { j ->
                frame.pairs[j].signed == signed && sameProbe(reference, frames[i][j].asJsonObject)
            }
            if (matches.size > 1) return SlotMatches(ambiguous = true)
            val j = matches.singleOrNull() ?: return@mapIndexed null
            val pair = frames[i][j].asJsonObject
            if (pair["occurrences"].asInt != 1 || pair.getAsJsonObject("slot")["occurrences"].asInt != 1)
                return SlotMatches(ambiguous = true)
            j
        }
        val exact = all.mapIndexed { i, frame -> indices[i]?.let { frame.pairs[it].exact } }
        val changed = mutableSetOf<Int>()
        for ((i, frame) in all.withIndex()) {
            val j = indices[i] ?: continue
            if (exact.any { it != null && it != exact[i] && it in frame.counts })
                return SlotMatches(ambiguous = true)
            if (position(frames[i][j].asJsonObject) != position(reference)) changed.add(i)
        }
        return if (changed.isNotEmpty() || null in indices) SlotMatches(changed = changed)
        else SlotMatches(indices.requireNoNulls())
    }

    private fun match(
        reference: JsonObject, index: Int, current: JsonArray, frame: Int, slots: SlotMatches?,
    ): JsonObject {
        val matches = (0 until current.size()).filter {
            val pair = current[it].asJsonObject
            pair["key"] == reference["key"] && sameProbe(reference, pair)
        }
        val selected = matches.singleOrNull() ?: slots?.indices?.getOrNull(frame)
        val result = JsonObject().apply { addProperty("reference", index) }
        val state = when {
            reference["occurrences"].asInt > 1 || matches.size > 1 -> "ambiguous"
            selected == null && slots?.ambiguous == true -> "ambiguous"
            selected == null && slots?.changed?.contains(frame) == true -> "position_changed"
            selected == null -> "unobserved"
            current[selected].asJsonObject["occurrences"].asInt > 1 -> "ambiguous"
            // A switch of cross section must not qualify as motion of a tracked probe.
            position(current[selected].asJsonObject) != position(reference) -> "position_changed"
            else -> {
                val pair = current[selected].asJsonObject
                result.addProperty("current", selected)
                if (sites != null) result.addProperty("basis", if (matches.isEmpty()) "signed_slot" else "exact")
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
        val pairs = ordered.map { it.getAsJsonArray("pairs") }
        val base = pairs.first()
        val slots = base.mapIndexed { index, ref -> signedMatches(ref.asJsonObject, index, pairs) }
        val comparisons = JsonArray()
        for (i in 1 until ordered.size) {
            val matches = JsonArray()
            base.forEachIndexed { index, ref -> matches.add(match(ref.asJsonObject, index, pairs[i], i, slots[index])) }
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
