package org.usvm.openscad

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** Only a confirmed OpenSCAD 2021.01 CGAL profile enables its
 * dimension diagnostics and treatment of empty Minkowski operands. */
internal class IdealCgal2021(val onIgnored3D: () -> Unit)

internal data class IdealSpatialContract(
    val kind: String, val probe: IntervalGeometryCheck.Probe?, val genus: Int? = null, val dimension: Int = 3,
)

// Keep the original strip search wherever the native edge guard permits it.
private val spatialOperators = setOf("cube", "cylinder", "translate", "rotate", "difference", "intersection", "union")

private fun needsVolumeProof(node: BoundsNode): Boolean =
    node.operator !in spatialOperators ||
        // Only the volume classifier can bind a height after a named radius
        // or check an affine height with automatic fragment selection.
        node.operator == "cylinder" && (node.labels.indexOf(null) > 0 || hasMovingCylinderCap(node, automaticOnly = true)) ||
        node.children.any(::needsVolumeProof)

private fun hasShortFacets(node: BoundsNode): Boolean =
    node.operator == "cylinder" && needsIdealFacets(node) || node.children.any(::hasShortFacets)

internal fun readIdealCsgContract(value: JsonElement): IdealSpatialContract {
    val error = "idealCsgContract requires a single 2D or 3D box, genus or emptiness check"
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
        require(obj.keySet() == setOf("kind", "dimension")) { error }
        val dimension = obj["dimension"].takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.asString?.toIntOrNull()?.takeIf { it in 2..3 }
        return IdealSpatialContract(kind, null, dimension = requireNotNull(dimension) { error })
    }
    require(kind == "contains_box" || kind == "disjoint_box" || kind == "intersects_box") { error }
    val dimension = obj["min"]?.takeIf { it.isJsonArray }?.asJsonArray?.size()
    require(dimension == 2 || dimension == 3) { error }
    val probe = try {
        intervalGeometryChecks(value.toString(), dimension).singleOrNull() as? IntervalGeometryCheck.Probe
    } catch (e: UnsupportedOperationException) {
        throw IllegalArgumentException("$error: ${e.message}", e)
    }
    return IdealSpatialContract(kind, requireNotNull(probe) { error }, dimension = dimension)
}

internal fun idealSpatialObservation(
    roots: List<BoundsNode>, contract: IdealSpatialContract, maxNodes: Int,
    assets: Map<String, ByteArray> = emptyMap(), defaultMirror: Boolean = false,
    approvedFont: () -> String? = { null },
    idealCgal: IdealCgal2021? = null,
    onDeferred: (MissingImport) -> Unit = {},
    onSplit: (IntervalSplitHint) -> Unit = {},
): JsonObject {
    var visits = 0
    var movingCap = false
    var canCheckFacet = false
    var canClip = false
    fun classify(
        node: BoundsNode, box: GeometryBox, translated: Boolean = false, limiting: Boolean = roots.size == 1,
        rotated: Boolean = false,
    ): BoxRelation {
        visits++
        if (limiting && node.operator == "cube") canClip = true
        val passLimit = limiting && (node.operator == "intersection" ||
            node.operator == "union" && node.children.size == 1)
        val moving = translated || (node.operator == "translate" &&
            (node.values.singleOrNull() as? List<*>)?.getOrNull(2) is AffineValue)
        if (!movingCap && moving && node.operator == "cube") {
            movingCap = node.values.any { value ->
                value is AffineValue || value is List<*> && value.getOrNull(2) is AffineValue
            }
        }
        if (!movingCap && node.operator == "cylinder") movingCap = hasMovingCylinderCap(node)
        if (!canCheckFacet && node.operator == "cylinder")
            canCheckFacet = rotated || needsIdealFacets(node, vertexTest = true)
        return classifyGeometry(node.operator, node.labels, node.values, node.children.size, box,
            allowEmptyCylinder = true, ideal = true) { index, local ->
            classify(node.children[index], local, moving, passLimit, rotated || node.operator == "rotate")
        }
    }
    val result = JsonObject()
    val probe = contract.probe
    val boxHints = IdealCapHints()
    var preferredSplit: IntervalSplitHint? = null
    val covered = if (probe != null && roots.isNotEmpty()) idealBoxCoverProbe(roots, probe, maxNodes, boxHints) else null
    val passed = if (contract.genus != null) {
        idealPlateGenus(roots, maxNodes)?.let {
            result.addProperty("genus", it)
            it == contract.genus
        }
    } else if (probe != null && roots.isEmpty()) {
        null
    } else if (covered != null) {
        covered
    } else if (probe != null && (contract.dimension == 2 || roots.any(::needsVolumeProof) ||
            roots.any(::hasShortFacets))) {
        idealVolumeProbe(roots, probe, maxNodes, assets, defaultMirror,
            result = result, approvedFont = approvedFont, idealCgal = idealCgal, onDeferred = onDeferred,
            onSplit = { preferredSplit = it })
    } else if (probe != null) {
        fun relationAt(box: GeometryBox) = unionRelations(roots.map { classify(it, box) })
        when (val relation = relationAt(probe.box)) {
            BoxRelation.UNKNOWN -> {
                // Each strip is checked against the whole CSG and every
                // input. One common interior strip also refutes disjointness.
                val cost = visits
                val remaining = if (cost == 0) 0 else maxOf(0, maxNodes / cost - 1)
                val stripResult = when {
                    remaining == 0 -> null
                    probe.partialOverlap || probe.required == BoxRelation.OUTSIDE ->
                        if (overlapsByStrips(probe.box, remaining, { visits += cost; roots }, ::relationAt))
                            probe.partialOverlap else null
                    faceStrips(probe.box).take(remaining).any { relationAt(it) == BoxRelation.OUTSIDE } -> false
                    else -> null
                }
                // Spend only spare visits on correlated motion, cylinder
                // facets and exact contact with a single limiting box.
                val refine = movingCap || canClip || canCheckFacet
                if (stripResult != null || !refine || maxNodes - visits <= cost) stripResult else try {
                    idealVolumeProbe(roots, probe, maxNodes - visits, assets, defaultMirror,
                        afterGuarded = true, idealCgal = idealCgal, onDeferred = onDeferred,
                        onSplit = { preferredSplit = it })
                } catch (_: DiagramBudgetExceeded) {
                    null
                } catch (_: UnsupportedOperationException) {
                    null
                }
            }
            else -> relation == probe.required
        }
    } else {
        // Preserve the pairwise separation proof for intersections of
        // polygonal prisms. Other trees can have an interior without being a pair.
        val present = if (contract.dimension == 3 && isPrismPair(roots)) idealPrismIntersection(roots, maxNodes, result)
            else idealVolume(roots, maxNodes, result, assets, defaultMirror, contract.dimension, approvedFont,
                idealCgal = idealCgal, onDeferred = onDeferred)
        present?.let { it == (contract.kind == "nonempty") }
    }
    if (passed == null) (preferredSplit ?: boxHints.split)?.let(onSplit)
    result.addProperty("semantics", "ideal_csg_without_native_meshing")
    result.addProperty("kind", contract.kind)
    if (contract.dimension == 2) result.addProperty("dimension", 2)
    result.addProperty("relation", when (passed) {
        true -> "satisfied"
        false -> "violated"
        null -> "undetermined"
    })
    return result
}
