package org.usvm.openscad

import com.google.gson.JsonElement
import com.google.gson.JsonObject

internal data class IdealSpatialContract(val kind: String, val probe: IntervalGeometryCheck.Probe?, val genus: Int? = null)

// Retain the faceted cylinder classifier, margins and interior strip
// search on trees supported by the original spatial engine.
private val spatialOperators = setOf("cube", "cylinder", "translate", "rotate", "difference", "intersection", "union")

private fun needsVolumeProof(node: BoundsNode): Boolean =
    node.operator !in spatialOperators || node.children.any(::needsVolumeProof)

internal fun readIdealCsgContract(value: JsonElement): IdealSpatialContract {
    val error = "idealCsgContract requires a single 3D box, genus or emptiness check"
    require(value.isJsonObject) { error }
    val obj = value.asJsonObject
    val kind = obj["kind"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    if (kind == "genus") {
        require(obj.keySet() == setOf("kind", "value")) { error }
        val expected = obj["value"].takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.asString?.toIntOrNull()?.takeIf { it >= 0 }
        return IdealSpatialContract(kind, null, requireNotNull(expected) { "genus requires a nonnegative integer" })
    }
    if (kind == "empty" || kind == "nonempty") {
        require(obj.keySet() == setOf("kind", "dimension") && obj["dimension"].let {
            it.isJsonPrimitive && it.asJsonPrimitive.isNumber && it.asString == "3"
        }) { error }
        return IdealSpatialContract(kind, null)
    }
    require(kind == "contains_box" || kind == "disjoint_box" || kind == "intersects_box") { error }
    val probe = try {
        intervalGeometryChecks(value.toString()).singleOrNull() as? IntervalGeometryCheck.Probe
    } catch (e: UnsupportedOperationException) {
        throw IllegalArgumentException("$error: ${e.message}", e)
    }
    return IdealSpatialContract(kind, requireNotNull(probe) { error })
}

internal fun idealSpatialObservation(
    roots: List<BoundsNode>, contract: IdealSpatialContract, maxNodes: Int,
    assets: Map<String, ByteArray> = emptyMap(), defaultMirror: Boolean = false,
): JsonObject {
    var visits = 0
    fun classify(node: BoundsNode, box: GeometryBox): BoxRelation {
        visits++
        return classifyGeometry(node.operator, node.labels, node.values, node.children.size, box,
            allowEmptyCylinder = true, ideal = true) { index, local -> classify(node.children[index], local) }
    }
    val result = JsonObject()
    val probe = contract.probe
    val passed = if (contract.genus != null) {
        idealPlateGenus(roots, maxNodes)?.let {
            result.addProperty("genus", it)
            it == contract.genus
        }
    } else if (probe != null && roots.isEmpty()) {
        null
    } else if (probe != null && roots.any(::needsVolumeProof)) {
        idealVolumeProbe(roots, probe, maxNodes, assets, defaultMirror)
    } else if (probe != null) {
        fun relationAt(box: GeometryBox) = unionRelations(roots.map { classify(it, box) })
        when (val relation = relationAt(probe.box)) {
            BoxRelation.UNKNOWN -> if (probe.partialOverlap && visits > 0 &&
                overlapsByStrips(probe.box, maxNodes / visits - 1, { roots }, ::relationAt)) true else null
            else -> relation == probe.required
        }
    } else {
        // Preserve the pairwise separation proof for intersections of
        // polygonal prisms. Other trees can have an interior without being a pair.
        val present = if (isPrismPair(roots)) idealPrismIntersection(roots, maxNodes, result)
            else idealVolume(roots, maxNodes, result, assets, defaultMirror)
        present?.let { it == (contract.kind == "nonempty") }
    }
    result.addProperty("semantics", "ideal_csg_without_native_meshing")
    result.addProperty("kind", contract.kind)
    result.addProperty("relation", when (passed) {
        true -> "satisfied"
        false -> "violated"
        null -> "undetermined"
    })
    return result
}
