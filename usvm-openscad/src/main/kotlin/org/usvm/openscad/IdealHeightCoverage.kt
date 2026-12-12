package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval

internal fun readIdealZContract(value: JsonElement): IntervalGeometryCheck.AxisBounds {
    val error = "idealZContract requires one bounds contract on the Z axis only"
    require(value.isJsonObject && value.asJsonObject["kind"]?.let {
        it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString == "bounds"
    } == true) { error }
    val check = try {
        intervalGeometryChecks(value.toString()).singleOrNull() as? IntervalGeometryCheck.AxisBounds
    } catch (e: UnsupportedOperationException) {
        throw IllegalArgumentException("$error: ${e.message}", e)
    }
    return requireNotNull(check?.takeIf { it.axis == 2 }) { error }
}

/** Cover all representable inputs. A split hint guides the partition only:
 * every child must still be evaluated with interval semantics. */
internal fun coverIdealHeight(
    input: String,
    domain: RealInterval,
    maxBoxes: Int,
    hasSteps: () -> Boolean,
    evaluate: (RealInterval) -> JsonObject,
): JsonObject {
    val pending = ArrayDeque<RealInterval>()
    pending.addLast(domain)
    val leaves = JsonArray()
    val relations = mutableSetOf<String>()
    var boxes = 0

    fun region(i: RealInterval) = JsonObject().apply {
        add(input, JsonArray().apply { add(i.lower); add(i.upper) })
    }
    fun result(status: String, reason: String) = JsonObject().apply {
        addProperty("status", status)
        addProperty("reason", reason)
        add("idealCoverage", JsonObject().apply {
            addProperty("semantics", "ideal_csg_without_native_meshing")
            addProperty("complete", pending.isEmpty())
            add("leaves", leaves)
            add("unresolved", JsonArray().apply { for (box in pending.reversed()) add(region(box)) })
        })
    }

    while (pending.isNotEmpty()) {
        if (boxes >= maxBoxes) return result("budget_exhausted", "Interval box budget exceeded")
        if (!hasSteps()) return result("budget_exhausted", "Total interval instruction budget exceeded")
        // The current box remains pending until a proof or an exhaustive subdivision replaces it.
        val box = pending.last()
        boxes++
        val assessment = evaluate(box)
        val status = assessment["status"].asString
        when (status) {
            "ideal_observed" -> {
                val observation = assessment.getAsJsonObject("idealCsgZ")
                val relation = observation["relation"].asString
                if (relation in setOf("satisfied", "violated")) {
                    leaves.add(JsonObject().apply { add("inputs", region(box)); add("idealCsgZ", observation) })
                    relations.add(relation)
                    pending.removeLast()
                    continue
                }
            }
            "refine" -> Unit
            "budget_exhausted" -> return result(status, assessment["reason"].asString)
            else -> return result("inconclusive", assessment["reason"].asString)
        }
        if (box.lower == box.upper)
            return result("inconclusive", "Unresolved singleton interval: " + assessment["reason"].asString)

        val split = assessment.getAsJsonObject("intervalSplit")?.takeIf { it["input"].asString == input }
        val hint = split?.get("leftUpper")?.asDouble?.takeIf { it >= box.lower && it < box.upper }
        val width = box.upper - box.lower
        val middle = if (width.isFinite()) box.lower + width * 0.5 else box.lower * 0.5 + box.upper * 0.5
        val cuts = mutableListOf(hint ?: middle.coerceIn(box.lower, Math.nextDown(box.upper)))
        if (hint != null) split.getAsJsonArray("additionalLeftUppers")?.forEach { value ->
            val cut = value.asDouble
            if (cut > cuts.last() && cut < box.upper) cuts.add(cut)
        }
        // Push in reverse order so the leftmost child is evaluated first.
        // At a zero boundary retain both IEEE signs in the interval touching it.
        pending.removeLast()
        var upper = box.upper
        for (cut in cuts.asReversed()) {
            val rightLow = Math.nextUp(cut).let { if (it == 0.0) -0.0 else it }
            pending.addLast(RealInterval(rightLow, upper))
            upper = if (cut == 0.0) 0.0 else cut
        }
        pending.addLast(RealInterval(box.lower, upper))
    }
    return result(when (relations.singleOrNull()) {
        "satisfied" -> "ideal_satisfied"
        "violated" -> "ideal_violated"
        else -> "ideal_mixed"
    }, "Interval observations cover the ideal CSG height of every input")
}
