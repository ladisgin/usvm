package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval
import java.math.BigDecimal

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

private typealias InputBox = Map<String, RealInterval>

private fun RealInterval.exactWidth() = BigDecimal(upper) - BigDecimal(lower)

private fun RealInterval.canSplit(resolution: Double?): Boolean {
    if (lower == upper) return false
    if (resolution == null) return true
    val width = upper - lower
    return width > resolution || width == resolution && exactWidth() > BigDecimal(resolution)
}

// Prioritize a cut proposed by the current path or solid. Otherwise bisect
// the least refined dimension relative to its original range, so different
// units cannot starve an axis. Exact cross products also handle overflow.
private fun chooseAxis(box: InputBox, domain: InputBox, split: JsonObject?, resolution: Double?): String? {
    val axes = box.keys.filter { box.getValue(it).canSplit(resolution) }
    if (axes.size < 2) return axes.singleOrNull()
    val preferred = split?.get("input")?.asString
    if (preferred != null && preferred in axes) {
        val span = box.getValue(preferred)
        val cut = split["leftUpper"].asDouble
        if (cut >= span.lower && cut < span.upper) return preferred
    }
    val (a, b) = axes.sorted()
    val first = box.getValue(a).exactWidth() * domain.getValue(b).exactWidth()
    val second = box.getValue(b).exactWidth() * domain.getValue(a).exactWidth()
    return if (first >= second) a else b
}

/** Partition the representable inputs by changing a single coordinate
 * per cut. Each child is evaluated independently on its entire product. */
internal fun coverIdealDomain(
    domain: InputBox,
    maxBoxes: Int,
    hasSteps: () -> Boolean,
    spatial: Boolean,
    resolution: Double?,
    evaluate: (InputBox) -> JsonObject,
): JsonObject {
    require(domain.size == 1 || spatial && domain.size == 2)
    val key = if (spatial) "idealCsg" else "idealCsgZ"
    val property = if (spatial) "geometry" else "height"
    val pending = ArrayDeque<InputBox>()
    pending.addLast(domain)
    val leaves = JsonArray()
    val unresolved = JsonArray()
    val relations = mutableSetOf<String>()
    var boxes = 0

    fun region(box: InputBox) = JsonObject().apply {
        for ((input, span) in box) add(input, JsonArray().apply { add(span.lower); add(span.upper) })
    }
    fun result(status: String, reason: String) = JsonObject().apply {
        addProperty("status", status)
        addProperty("reason", reason)
        add("idealCoverage", JsonObject().apply {
            addProperty("semantics", "ideal_csg_without_native_meshing")
            addProperty("complete", pending.isEmpty() && unresolved.size() == 0)
            add("leaves", leaves)
            add("unresolved", JsonArray().apply {
                addAll(unresolved)
                for (box in pending.reversed()) add(region(box))
            })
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
                val observation = assessment.getAsJsonObject(key)
                val relation = observation["relation"].asString
                if (relation in setOf("satisfied", "violated")) {
                    leaves.add(JsonObject().apply { add("inputs", region(box)); add(key, observation) })
                    relations.add(relation)
                    pending.removeLast()
                    continue
                }
            }
            "refine" -> Unit
            "budget_exhausted" -> return result(status, assessment["reason"].asString)
            else -> return result("inconclusive", assessment["reason"].asString)
        }
        // A resolution limit stops refinement, never discharges the box.
        // Continue on the other side so both sides of a contact can be located.
        val proposal = assessment.getAsJsonObject("intervalSplit")
        val input = chooseAxis(box, domain, proposal, resolution)
        if (input == null) {
            if (resolution == null)
                return result("inconclusive", "Unresolved singleton interval: " + assessment["reason"].asString)
            unresolved.add(region(box))
            pending.removeLast()
            continue
        }

        val span = box.getValue(input)
        val (lo, hi) = span
        val split = proposal?.takeIf { it["input"].asString == input }
        val hint = split?.get("leftUpper")?.asDouble?.takeIf { it >= lo && it < hi }
        val width = hi - lo
        val middle = if (width.isFinite()) lo + width * 0.5 else lo * 0.5 + hi * 0.5
        val cuts = mutableListOf(hint ?: middle.coerceIn(lo, Math.nextDown(hi)))
        if (hint != null) split.getAsJsonArray("additionalLeftUppers")?.forEach { value ->
            val cut = value.asDouble
            if (cut > cuts.last() && cut < hi) cuts.add(cut)
        }
        // Push in reverse order so the leftmost child is evaluated first.
        // At a zero boundary retain both IEEE signs in the interval touching it.
        pending.removeLast()
        var upper = hi
        for (cut in cuts.asReversed()) {
            val rightLow = Math.nextUp(cut).let { if (it == 0.0) -0.0 else it }
            pending.addLast(box + (input to RealInterval(rightLow, upper)))
            upper = if (cut == 0.0) 0.0 else cut
        }
        pending.addLast(box + (input to RealInterval(lo, upper)))
    }
    if (unresolved.size() > 0)
        return result("inconclusive", "Some input boxes remain undecided at the requested resolution")
    return result(when (relations.singleOrNull()) {
        "satisfied" -> "ideal_satisfied"
        "violated" -> "ideal_violated"
        else -> "ideal_mixed"
    }, "Interval observations cover the ideal CSG $property of every input")
}
