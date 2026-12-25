package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval

// A missing outer bound means unknown. A zero dimension is reserved for an
// absent group, never for a failed proof or for an unsupported primitive.
private class Solid(
    val op: String, val dim: Int, val outer: VolumeAxes?,
    val parts: List<Solid> = emptyList(), val map: VolumeMap? = null, val primitive: VolumePrimitive? = null,
    val height: RealInterval? = null,
    val empty: Boolean = false,
    val svg: IdealSvgRegion? = null,
    val stl: IdealStl? = null,
    val sweep: IdealSvgSweep? = null,
    val text: IdealText? = null,
    val operand: RoundOperand? = primitive?.operand,
    val innerSum: ((VolumeAxes) -> Boolean)? = null,
    val planarOffset: BoundsNode? = null,
    val offsetProfile: Boolean = op == "offset" || dim == 2 && parts.any { it.offsetProfile },
    val missing: MissingImport? = parts.firstNotNullOfOrNull { it.missing },
) {
    // Never use the stock of a perforated cutter as a solid cube. Retain
    // the actual parts for diagnostics and the original witness search.
    val cube: IdealBoxContact? = when {
        empty -> null
        op == "difference" && parts.isNotEmpty() && (1 until parts.size).all { parts[it].empty } -> parts[0].cube
        op == "union" || map?.zeroTranslation == true -> parts.singleOrNull()?.cube
        else -> primitive?.contact as? IdealBoxContact
    }

    fun coveredBy(cutter: Solid): Boolean {
        if (cube != null) return cube.fits(cutter.cube ?: return false)
        if (map == null || cutter.map == null || !map.sameTranslation(cutter.map)) return false
        val stock = parts.singleOrNull()?.cube ?: return false
        return stock.fits(cutter.parts.singleOrNull()?.cube ?: return false)
    }
}

private fun envelope(parts: List<Solid>): VolumeAxes? {
    val boxes = parts.map { it.outer ?: return null }
    if (boxes.isEmpty()) return null
    return List(boxes.first().size) { i -> RealInterval(boxes.minOf { it[i].lower }, boxes.maxOf { it[i].upper }) }
}

private fun disjoint(a: VolumeAxes, b: VolumeAxes) =
    a.indices.any { i -> a[i].upper < b[i].lower || a[i].lower > b[i].upper }

private const val maxFaceSeeds = 8

private class VolumeProof(
    private var remaining: Int, assets: Map<String, ByteArray>, private val defaultMirror: Boolean,
    private val dimension: Int, private val probing: Boolean = false,
    private val approvedFont: () -> String?,
    private val idealCgal: IdealCgal2021?,
    private val onDeferred: (MissingImport) -> Unit,
) {
    private val imports = IdealSvgImports(assets, ::charge)
    private val meshes = IdealStlImports(assets, ::charge)
    private val drawings = IdealDxfOperands(assets, ::charge)
    private val profileCovers = IdealProfileCovers(remaining)
    private var hasRoundedBox = false
    private var hasSum = false
    private var mayRefineZ = false
    private var refineZ = false
    private var mayRefineHull = false
    private var refineHull = false
    private var mayRefineSum = false
    private var refineSum = false
    private var mayRefineCap = false
    private var hasPrismCap = false
    private var hasPolygonPrism = false
    private var hasSvgSweep = false
    private var hasFacet = false
    private var columns = 0
    private var hasIntersection = false
    private var mayRefineRotation = false
    private var refineRotation = false
    private var hasRectangle = false
    private var refineCap = false
    private val capHints = IdealCapHints()
    private var hasHull = false
    private var hasMovingShift = false
    private var refineMotion = false
    private var refineShared = false
    private var opaqueMirror = false
    private var varyingGeometry = false
    private var usedFont: String? = null

    fun report(result: JsonObject) {
        meshes.report(result)
        usedFont?.let { result.addProperty("fontSha256", it) }
    }

    private fun unresolved(root: Solid): Boolean? {
        // Unsupported stops coverage immediately. If a different operand
        // varies, a smaller input box may admit its own independent proof.
        if (!varyingGeometry) {
            root.missing?.let { throw ActiveMissingImport(it) }
            if (opaqueMirror) rejectVolume("possibly zero mirror normal")
        }
        return null
    }

    private fun charge() {
        if (--remaining < 0) throw DiagramBudgetExceeded("Ideal volume traversal budget exceeded")
    }

    // dim=3 also covers opaque sweeps. In 2021.01 an extrusion with
    // no profile need not produce an object (or an offset warning).
    // Require a spatial source before assigning the legacy behaviour.
    private fun hasSpatialSource(s: Solid): Boolean {
        charge()
        return when (s.op) {
            "cube", "sphere", "cylinder" -> true
            "difference" -> s.parts.firstOrNull()?.let(::hasSpatialSource) == true
            else -> s.parts.any(::hasSpatialSource)
        }
    }

    private fun compile(
        n: BoundsNode, allowOpaqueDxf: Boolean = true, movingParent: Boolean = false, additive: Boolean = probing,
    ): Solid {
        charge()
        val op = n.operator
        if (op == "background") return Solid(op, 0, null)
        val varyingBefore = varyingGeometry
        // A variable transform matters only on a path to a visible leaf.
        // Discard the entire path if an opaque mirror encloses that leaf.
        val moving = movingParent || !varyingBefore && n.values.any(::containsInterval)
        if (moving && n.children.isEmpty()) varyingGeometry = true
        if (op in setOf("cube", "cylinder", "sphere")) {
            val primitive = volumePrimitive(n, if (probing) ::charge else null)
                ?: return Solid(op, 3, null, empty = true)
            if (primitive.movingCap != null && dimension == 3) mayRefineCap = true
            if (primitive.facet != null && dimension == 3) hasFacet = true
            if (primitive.column != null) columns++
            return Solid(op, 3, primitive.outer, primitive = primitive)
        }
        // An unverified drawing might contribute no contour. Do not
        // assume it can stand in for a required operand, even through
        // a transform, an extrusion or a nested group.
        // Only a pure union of placed parts may discard distant computed
        // meshes by their bounds. Boolean operands must be verified up front.
        val additiveChildren = additive && op in setOf("union", "color", "translate", "scale", "rotate", "mirror", "multmatrix")
        val children = n.children.mapIndexed { i, child ->
            compile(child, allowOpaqueDxf && op != "intersection" && !(op == "difference" && i == 0),
                moving, additiveChildren)
        }
        // OpenSCAD 2021.01 ignores direct spatial children of offset.
        // With ONE such child the empty result still participates in
        // Boolean operations. Several ignored children can instead
        // establish a 2D result, changing which later operands survive.
        if (op == "offset" && idealCgal != null && children.any { it.dim == 3 } &&
            children.none { it.missing != null }) {
            if (children.any { it.dim == 3 && !hasSpatialSource(it) })
                rejectVolume("cannot establish spatial offset operand")
            idealCgal.onIgnored3D()
            if (children.size == 1 && dimension == 3) {
                varyingGeometry = varyingBefore
                return Solid(op, 3, null, empty = true)
            }
            val planar = children.indices.filter { children[it].dim == 2 }
            if (planar.isEmpty()) rejectVolume("ambiguous offset result dimension")
            // Do not flatten a mixed inner union: its operand order matters.
            val filtered = n.copy(children = planar.map { n.children[it] })
            val base = envelope(planar.map { children[it] })
            return Solid(op, 2, idealProfileEnvelope(filtered, base, ::charge), planarOffset = filtered)
        }
        val present = children.filter { it.dim != 0 }
        val dim = present.firstOrNull()?.dim ?: 0
        if (present.any { it.dim != dim }) rejectVolume("mixed dimensions")
        // An unavailable operand has neither an enclosure nor a witness.
        // Preserve the known members of additive groups, including those
        // under a shared transform. Other operations may change which operand
        // is first or even present, so hide their entire result.
        val missing = present.firstNotNullOfOrNull { it.missing }
        if (missing != null) {
            fun opaque(size: Int): Solid {
                // No subdivision can expose motion inside a hidden operand.
                varyingGeometry = varyingBefore
                return Solid(op, size, null, missing = missing)
            }
            when (op) {
                "union", "render", "color", "translate", "scale", "rotate", "multmatrix", "mirror" -> Unit
                "difference", "intersection", "hull", "minkowski" -> return opaque(dim)
                "linear_extrude", "rotate_extrude" -> if (dim == 2) return opaque(3) else rejectVolume("expected planar profile")
                "projection" -> if (dim == 3) return opaque(2) else rejectVolume("expected spatial body")
                "offset" -> if (dim == 2) return opaque(2) else rejectVolume("expected planar profile")
                else -> throw ActiveMissingImport(missing)
            }
        }
        // OpenSCAD 2021.01 with CGAL skips empty bodies in a sum.
        // A touching intersection or a singular map can still contribute
        // a face, even when it has no interior. Keep the original indices
        // for proofs that also inspect the extrusion's source profile.
        val legacySum = op == "minkowski" && dim == 3 && idealCgal != null
        val indices = if (legacySum) children.indices.filter { children[it].dim == 3 && !children[it].empty }
            .takeIf { it.isNotEmpty() && it.size != children.size } else null
        val parts = indices?.map(children::get) ?: present
        val box = envelope(parts)
        val svg = parts.singleOrNull()?.svg
        return when (op) {
            "import" -> {
                val file = n.values.getOrNull(n.labels.indexOf("file"))
                if (file is MissingImport) {
                    varyingGeometry = varyingBefore
                    return Solid(op, file.dimension ?: throw ActiveMissingImport(file), null, missing = file)
                }
                if (file is ComputedStl || file is String && file.endsWith(".stl")) {
                    val mesh = meshes.read(n, additive)
                    return Solid(op, 3, mesh.bounds, stl = mesh)
                }
                if (allowOpaqueDxf && drawings.accepts(n)) return Solid(op, 2, null)
                val region = imports.read(n) ?: run {
                    // Embedded filenames are content hashes. Keep them distinct
                    // from failed path lookups, even if a sibling proves volume.
                    val asset = file as? String ?: rejectVolume("missing SVG file")
                    val source = JsonObject().apply { addProperty("asset", asset) }
                    val deferred = MissingImport("Ideal volume: unsupported SVG contour", source, asset)
                    onDeferred(deferred)
                    varyingGeometry = varyingBefore
                    return Solid(op, 2, null, missing = deferred)
                }
                Solid(op, 2, region.bounds, svg = region)
            }
            "union", "hull", "intersection", "difference", "minkowski" -> {
                if (n.labels.isNotEmpty()) rejectVolume("unexpected arguments on $op")
                if (legacySum && parts.size == 1 && !parts.single().empty) return parts.single()
                if (op == "intersection" && parts.size != children.size ||
                    op == "difference" && children.firstOrNull()?.dim == 0)
                    rejectVolume("absent Boolean operand")
                // An empty operand may be skipped by OpenSCAD in a sum.
                // Include zero as a possible summand for the outer bound.
                val bound = when (op) {
                    "difference" -> parts.firstOrNull()?.outer
                    "minkowski" -> if (box == null) null else List(dim) { i ->
                        parts.fold(RealInterval(0.0, 0.0)) { sum, part ->
                            val a = requireNotNull(part.outer)[i]
                            sum + RealInterval(minOf(0.0, a.lower), maxOf(0.0, a.upper))
                        }
                    }
                    else -> box
                }
                if (op == "hull" && dim == 3) hasHull = true
                if (op == "minkowski" && dim == 3) hasSum = true
                if (op == "intersection" && dim == 3 && parts.size == 2) hasIntersection = true
                val proof = when (op) {
                    "hull" -> idealVolumeHull(n, bound, ::charge)
                    "minkowski" -> if (bound != null && probing)
                        roundedBox((if (legacySum) parts else children).map { it.operand }, bound, ::charge) else null
                    else -> null
                }
                if (op == "minkowski" && proof != null) hasRoundedBox = true
                val innerSum = if (op == "minkowski" && probing && dim == 3 && bound != null && proof == null) {
                    if (indices == null) roundedExtrusion(n, children)
                    else roundedExtrusion(n.copy(children = indices.map(n.children::get)), parts)
                } else null
                // An absent operand (dimension zero) can be skipped by the
                // language. Only a typed empty body can annihilate a product.
                val empty = when {
                    dim == 0 -> op == "union" && children.all { it.empty }
                    dim != 3 -> false
                    op == "intersection" -> parts.any { it.empty }
                    op == "difference" -> {
                        val stock = parts.first()
                        stock.empty || (1 until parts.size).any { stock.coveredBy(parts[it]) }
                    }
                    else -> parts.all { it.empty }
                }
                Solid(op, dim, bound, parts, primitive = proof, empty = empty, svg = if (op == "union") svg else null,
                    operand = if (op == "union") children.singleOrNull()?.operand else null, innerSum = innerSum)
            }
            "render", "color" -> Solid("union", dim, box, parts, empty = dim == 3 && parts.all { it.empty })
            "translate", "scale", "rotate", "multmatrix", "mirror" -> {
                // A zero normal gives no usable map. Keep the operand in
                // its Boolean position but hide both its exterior bound
                // and all interior witnesses, including the axes of a hull.
                if (op == "mirror" && dim != 0 && hasZeroMirrorNormal(n)) {
                    opaqueMirror = true
                    varyingGeometry = varyingBefore
                    return Solid(op, dim, null, missing = missing)
                }
                // A group with no active operands has no axes to invert.
                val transform = if (defaultMirror && op == "mirror" && n.labels.isEmpty() && n.values.isEmpty())
                    n.copy(labels = listOf("v"), values = listOf(listOf(1, 0, 0))) else n
                val map = volumeMap(transform, dim)
                if (map.translationZ?.motion != null) hasMovingShift = true
                if (map.inverse == null) {
                    if (missing != null) varyingGeometry = varyingBefore
                    return Solid("singular", dim, box?.let(map.forward), missing = missing)
                }
                val empty = children.isNotEmpty() && children.all { it.empty }
                val operand = children.singleOrNull()?.operand?.transform(n, map)
                Solid(op, dim, box?.let(map.forward), parts, map, empty = empty, operand = operand)
            }
            "text" -> Solid(op, 2, null, text = IdealText.of(n, approvedFont, ::charge))
            "linear_extrude" -> {
                if (children.size == 1 && children.single().op == "offset" && children.single().empty)
                    return Solid(op, 3, null, empty = true)
                // With no active profile we can still prove material in a
                // sibling. Keep this operand opaque, including as a cutter.
                if (dim == 0) return Solid(op, 3, null)
                if (dim != 2) rejectVolume("expected planar extrusion profile")
                val outer = idealProfileEnvelope(n, box, ::charge)
                // A font may have unknown XY extents. The height of a
                // vertical extrusion still bounds every possible glyph.
                val height = if (outer == null) idealExtrusionHeight(n) else null
                // A contained glyph rectangle is never an envelope of the
                // string. Only lift it through a straight, unscaled sweep.
                if (height != null) {
                    var profile = parts.singleOrNull()
                    while (profile?.op == "union") profile = profile.parts.singleOrNull()
                    profile?.text?.extrude(n)?.let { return Solid(op, 3, null, height = height, text = it) }
                }
                if (svg != null) {
                    val sweep = idealSvgSweep(n, svg, expanded = box == null)
                    if (sweep != null) hasSvgSweep = true
                    return Solid(op, 3, outer, height = height, sweep = sweep)
                }
                val extrusion = children.singleOrNull()?.planarOffset?.let { n.copy(children = listOf(it)) } ?: n
                val primitive = idealVolumeExtrusion(extrusion, outer, profileCovers, ::charge)
                    ?: scaledHullSweep(extrusion, outer, ::charge)
                if (primitive?.prism != null) hasPolygonPrism = true
                if (primitive?.movingCap != null && dimension == 3) {
                    hasPrismCap = true
                    mayRefineCap = true
                }
                Solid(op, 3, outer, primitive = primitive,
                    height = height, offsetProfile = parts.any { it.offsetProfile })
            }
            "square", "polygon", "circle", "polyhedron", "offset", "projection", "rotate_extrude" -> {
                if (op == "offset" && svg != null) {
                    checkSvgOffset(n)
                    // Retain a sufficient interior test but no exterior estimate.
                    return Solid(op, 2, null, svg = svg)
                }
                val size = if (op in setOf("polyhedron", "rotate_extrude")) 3 else 2
                val outer = idealProfileEnvelope(n, box, ::charge)
                val primitive = if (dimension == 2 && size == 2 && outer != null)
                    idealAreaPrimitive(n, outer, ::charge) else null
                if (primitive?.rectangle != null) hasRectangle = true
                Solid(op, size, outer, primitive = primitive)
            }
            else -> rejectVolume("unsupported operator $op")
        }
    }

    // A proof is directional. In particular, the exterior of every operand
    // of a hull does not imply the exterior of the hull itself.
    private fun proves(
        s: Solid, p: VolumeAxes, inside: Boolean, z: IdealProbeZ? = null, cap: IdealCapProbe? = null,
        openInterior: Boolean = false, frame: IdealPrismFrame? = null,
        rotated: RotatedProbe? = null, columnProbe: Boolean = false,
    ): Boolean {
        charge()
        if (s.empty) return !inside
        if (s.outer != null && disjoint(s.outer, p)) return !inside
        if (s.height != null && (p[2].lower > s.height.upper || p[2].upper < s.height.lower)) return !inside
        if (s.text != null) {
            if (!inside || !s.text.contains(p, ::charge)) return false
            usedFont = s.text.fontSha256
            return true
        }
        if (s.sweep != null) {
            val relation = s.sweep.classify(p, frame, openInterior)
            return relation == if (inside) BoxRelation.INSIDE else BoxRelation.OUTSIDE
        }
        val classify = s.primitive?.classify ?: s.stl?.let { it::classify }
        // Preserve the inexpensive centre certificate before charging for
        // the supporting planes of a rounded corner.
        if (s.op == "minkowski" && classify != null && inside && sumContains(s, p)) return true
        if (classify != null) {
            val moving = s.primitive?.movingCube
            if (moving != null && z != null) mayRefineZ = true
            val movingCap = s.primitive?.movingCap
            val prism = s.primitive?.prism
            val facet = s.primitive?.facet
            val rectangle = s.primitive?.rectangle
            val relation = when {
                rectangle != null && frame != null -> rectangle(frame, openInterior)
                    .takeUnless { it == BoxRelation.UNKNOWN } ?: classify(p)
                prism != null && frame != null -> prism.classify(frame, p[2])
                facet != null && frame != null -> facet.classify(frame, p[2], openInterior)
                    .takeUnless { it == BoxRelation.UNKNOWN } ?: classify(p)
                refineZ && moving != null && z != null -> moving(p, z)
                movingCap != null && cap != null && cap.motion == null -> movingCap(p, cap, openInterior)
                else -> classify(p)
            }
            val column = s.primitive?.column
            if (relation == BoxRelation.UNKNOWN && column != null && (columnProbe || rotated != null)) {
                val axis = requireNotNull(s.primitive.axis)
                val axial = slab(p[2], axis.first, axis.second, 0.0)
                if (inside && axial != BoxRelation.INSIDE) return false
                if (!columnProbe && !refineRotation) {
                    mayRefineRotation = true
                    return false
                }
                val radial = classifyRotatedSection(rotated?.box ?: p, column.radius, column.n,
                    rotated?.degrees ?: RealInterval(0.0, 0.0), ::charge)
                return intersectRelations(listOf(axial, radial)) == if (inside) BoxRelation.INSIDE else BoxRelation.OUTSIDE
            }
            return relation == if (inside) BoxRelation.INSIDE else BoxRelation.OUTSIDE
        }
        if (s.parts.isEmpty()) {
            // A positive offset preserves a known interior but can
            // cover points previously outside the imported contour.
            if (s.svg == null || !inside && s.outer == null) return false
            return s.svg.classify(p) == if (inside) BoxRelation.INSIDE else BoxRelation.OUTSIDE
        }
        val q = if (s.map == null) p else requireNotNull(s.map.inverse)(p)
        val localZ = if (s.map == null || !probing || dimension != 3) z
            else IdealProbeZ.through(z, p[2], s.map.translationZ)
        val localCap = if (s.map == null) cap else cap?.through(s.map.translationZ, refineMotion)
        val localFrame = if (frame == null || s.map == null) frame else s.map.prismInverse?.invoke(frame)
        val localRotation = when {
            s.map == null -> rotated
            probing || columnProbe -> s.map.planarAngle?.let { RotatedProbe(p, it) }
            else -> null
        }
        fun child(part: Solid, required: Boolean) =
            proves(part, q, required, localZ, localCap, openInterior, localFrame, localRotation, columnProbe)
        return when (s.op) {
            "difference" -> if (inside) {
                child(s.parts.first(), true) && (1 until s.parts.size).all { child(s.parts[it], false) }
            } else {
                // A cut can protect material from an enclosing subtraction
                // even when its own stock has no useful outer bound.
                (1 until s.parts.size).any { child(s.parts[it], true) } || child(s.parts.first(), false)
            }
            "intersection" -> if (inside) s.parts.all { child(it, true) } else s.parts.any { child(it, false) }
            "hull" -> {
                val frame = if (refineMotion) cap else null
                if (inside) s.parts.any { child(it, true) } || hullContains(s, p, frame)
                else frame != null && hullOutside(s, frame, openInterior)
            }
            // Sum candidates have their own local probes and reference frames.
            "minkowski" -> inside && (sumContains(s, q) || innerSumContains(s, q))
            else -> if (inside) s.parts.any { child(it, true) } else s.parts.all { child(it, false) }
        }
    }

    // Both endpoints bound the entire cylinder in Z. To exclude a hull
    // they must all lie in the SAME half-space. Only when excluding
    // the open probe may the separating plane touch a cap.
    private fun hullOutside(hull: Solid, frame: IdealCapProbe, openInterior: Boolean): Boolean {
        var side = 0
        fun endpoint(z: RealInterval, local: IdealCapProbe): Boolean {
            charge()
            val current = local.side(z, allowContact = openInterior)
            if (side == 0) side = current
            return current != 0 && current == side
        }
        fun visit(s: Solid, local: IdealCapProbe): Boolean {
            charge()
            if (s.empty) return true
            s.primitive?.axis?.let { return endpoint(it.first, local) && endpoint(it.second, local) }
            if (s.map == null && s.op != "union" && s.op != "hull") return false
            val next = if (s.map == null) local else local.through(s.map.translationZ, true) ?: return false
            return s.parts.all { visit(it, next) }
        }
        return visit(hull, frame) && side != 0
    }

    // For any nonzero normal, the point in its sign octant strictly
    // exceeds the support of the probe. Thus no plane separates any
    // point of the probe from the interior of the convex hull.
    private fun hullContains(hull: Solid, probe: VolumeAxes, frame: IdealCapProbe?): Boolean {
        if (!probing || dimension != 3) return false
        mayRefineHull = true
        if (!refineHull && frame == null) return false
        val maps = mutableListOf<VolumeMap>()
        val zero = RealInterval(0.0, 0.0)
        var covered = 0
        fun endpoint(z: RealInterval, local: IdealCapProbe?): Boolean {
            charge()
            var p = listOf(zero, zero, z)
            for (map in maps.asReversed()) {
                charge()
                p = map.forward(p)
            }
            var octant = 0
            for (i in probe.indices) {
                if (i == 2 && local != null) {
                    when (local.side(z)) {
                        0 -> return false
                        1 -> octant = octant or (1 shl i)
                    }
                } else if (p[i].lower > probe[i].upper) octant = octant or (1 shl i)
                else if (p[i].upper >= probe[i].lower) return false
            }
            covered = covered or (1 shl octant)
            return covered == 0xff
        }
        // Both ends of a nonempty cylinder's axis belong to the closed
        // solid, including the apex of a cone. Only additive groups and
        // invertible maps preserve these witnesses on the way to the hull.
        fun visit(s: Solid, local: IdealCapProbe?): Boolean {
            charge()
            if (s.empty) return false
            s.primitive?.axis?.let { return endpoint(it.first, local) || endpoint(it.second, local) }
            if (s.map == null && s.op != "union" && s.op != "hull") return false
            if (s.map != null) maps.add(s.map)
            val next = if (s.map == null) local else local?.through(s.map.translationZ, true)
            val complete = s.parts.any { visit(it, next) }
            if (s.map != null) maps.removeAt(maps.lastIndex)
            return complete
        }
        return visit(hull, frame)
    }

    // A prism contained in the stock gives a one-way certificate. The
    // original sum retains its full outer bound, including any planar rim.
    private fun roundedExtrusion(n: BoundsNode, children: List<Solid>): ((VolumeAxes) -> Boolean)? {
        if (children.size != 2) return null
        val i = children.indices.singleOrNull { children[it].operand is RoundKernel } ?: return null
        val kernel = children[i].operand as RoundKernel
        val stock by lazy(LazyThreadSafetyMode.NONE) { extrudedCore(n.children[1 - i], ::charge) }
        return { p -> stock?.let { kernel.classify(it, p, ::charge) == BoxRelation.INSIDE } == true }
    }

    private fun innerSumContains(s: Solid, p: VolumeAxes): Boolean {
        val contains = s.innerSum ?: return false
        mayRefineSum = true
        return refineSum && contains(p)
    }

    private fun sumCenters(s: Solid): List<VolumeAxes>? {
        if (s.outer == null || s.parts.size !in 2..8) return null
        return s.parts.map { child ->
            requireNotNull(child.outer).map { span ->
                val mid = span.lower * .5 + span.upper * .5
                RealInterval(mid, mid)
            }
        }
    }

    // Pick an interior point in every summand except one. If the entire
    // translated probe lies in the remaining summand, it lies in the sum.
    // No outer box or failed centre test can stand in for membership.
    private fun sumContains(s: Solid, p: VolumeAxes): Boolean {
        val centers = sumCenters(s) ?: return false
        return s.parts.indices.any { free ->
            var local = p
            for (i in s.parts.indices) if (i != free) {
                if (!proves(s.parts[i], centers[i], true)) return@any false
                local = local.zip(centers[i]) { axis, shift -> axis - shift }
            }
            proves(s.parts[free], local, true)
        }
    }

    private class Seed(
        val extent: VolumeAxes, val cuts: Int, val imported: Boolean, val offsetProfile: Boolean,
        val columns: Sequence<VolumeAxes>? = null,
        val deferred: Boolean = false,
    )

    // Candidate locations only. Neither a primitive's envelope nor a
    // positive occurrence alone suffices to certify the final object.
    private fun seeds(root: Solid, expandSums: Boolean = false): List<Seed> {
        val found = mutableListOf<Seed>()
        val maps = mutableListOf<(VolumeAxes) -> VolumeAxes>()
        fun visit(s: Solid, cuts: Int) {
            // The extra pass feeds only betweenFaces. Keep one excess
            // seed so it rejects an oversized tree instead of truncating it.
            if (expandSums && found.size > maxFaceSeeds) return
            charge()
            val profile = s.svg?.takeIf { s.parts.isEmpty() }
            val candidate = s.sweep?.seed ?: profile?.bounds ?: s.text?.boxes?.first() ?: s.outer
            val imported = s.sweep != null || profile != null || s.stl != null
            if (candidate != null && (imported || s.text != null || s.primitive != null || s.op == "minkowski")) {
                fun world(p: VolumeAxes, path: List<(VolumeAxes) -> VolumeAxes>): VolumeAxes {
                    var box = p
                    for (map in path.asReversed()) {
                        charge()
                        box = map(box)
                    }
                    return box
                }
                val columns = s.stl?.takeIf { cuts % 2 == 0 }?.let { mesh ->
                    val path = maps.toList()
                    mesh.seeds().take(32).map { world(it, path) }
                }
                found.add(Seed(world(candidate, maps), cuts, imported, s.offsetProfile && !imported, columns,
                    deferred = s.primitive?.deferredSeed == true))
                for (box in s.text?.boxes?.drop(1).orEmpty()) {
                    if (expandSums && found.size > maxFaceSeeds) return
                    charge()
                    found.add(Seed(world(box, maps), cuts, imported = false, offsetProfile = false))
                }
            }
            if (s.op == "minkowski") {
                if (!expandSums) return
                val centers = sumCenters(s) ?: return
                // A thin wall in one summand may be hidden by the envelope
                // of the sum. Lift its faces into the same frame used by
                // sumContains. These centres need not be in the solids:
                // only proves() on the complete root can accept a box.
                for (i in s.parts.indices) {
                    val shift = centers.filterIndexed { j, _ -> j != i }.reduce { a, b ->
                        a.zip(b) { x, y -> x + y }
                    }
                    maps.add { p -> p.zip(shift) { a, b -> a + b } }
                    visit(s.parts[i], cuts)
                    maps.removeAt(maps.lastIndex)
                }
                return
            }
            if (s.map != null) maps.add(s.map.forward)
            for ((i, child) in s.parts.withIndex()) {
                visit(child, if (s.op == "difference" && i > 0) cuts + 1 else cuts)
            }
            if (s.map != null) maps.removeAt(maps.lastIndex)
        }
        visit(root, 0)
        return found
    }

    // On small trees a web can be much thinner than either operand. Split at
    // both faces of each primitive's enclosure, including negative occurrences.
    // The cells only guide the search (rotated and curved faces can cross them).
    private fun betweenFaces(root: Solid, seeds: List<Seed>): VolumeAxes? {
        if (seeds.size !in 2..maxFaceSeeds) return null
        val regions = List(dimension) { i ->
            val faces = seeds.flatMap { listOf(it.extent[i].lower, it.extent[i].upper) }.distinct().sorted()
            val spans = faces.zipWithNext().mapNotNull { (a, b) ->
                val gap = (b - a) / 4
                if (a < a + gap && a + gap < b - gap && b - gap < b) RealInterval(a + gap, b - gap) else null
            }
            // Near-coincident faces can differ by only a few ULPs. Try
            // wider planar cells first, retaining thin webs as a fallback.
            if (dimension == 2) spans.sortedByDescending { it.upper - it.lower } else spans
        }
        return axisBoxes(regions).firstOrNull { proves(root, it, true) }
    }

    private fun union(roots: List<BoundsNode>) =
        compile(BoundsNode("union", emptyList<String>(), emptyList<Any>(), roots))

    fun probe(
        roots: List<BoundsNode>, query: IntervalGeometryCheck.Probe, afterGuarded: Boolean,
        onSplit: (IntervalSplitHint) -> Unit,
    ): Boolean? {
        val root = union(roots)
        if (root.dim != dimension) rejectVolume("no ${dimension}D body")
        // Refining an early operand can disable short-circuiting and use
        // the visits needed for a later witness. Preserve the original
        // search first, unless the guarded classifier already ran it.
        refineZ = afterGuarded
        search(root, query)?.let { return it }
        if (!refineZ && mayRefineZ && remaining > 0) {
            refineZ = true
            retry(root, query)?.let { return it }
        }
        if (mayRefineHull && remaining > 0) {
            refineHull = true
            retry(root, query)?.let { return it }
        }
        if (mayRefineSum && remaining > 0) {
            refineSum = true
            retry(root, query)?.let { return it }
        }
        if (mayRefineCap && remaining > 0) {
            refineCap = true
            retry(root, query)?.let { return it }
        }
        if (dimension == 3 && hasHull && hasMovingShift && capHints.split == null && remaining > 0) {
            refineCap = true
            refineMotion = true
            retry(root, query)?.let { return it }
        }
        if (dimension == 3 && mayRefineZ && hasMovingShift && capHints.split == null && remaining > 0) {
            refineZ = true
            refineCap = true
            refineShared = true
            retry(root, query)?.let { return it }
        }
        if (remaining > 0 && query.box.axes.all { it.lower < it.upper }) {
            if (dimension == 3) {
                optionalProof { contact(root, query) }?.let { return it }
                if (remaining > 0 && (hasPrismCap || hasHull || mayRefineZ && hasMovingShift)) {
                    optionalProof { interior(root, query) }?.let { return it }
                }
            }
            val project = if (dimension == 2) hasRectangle else hasPolygonPrism || hasFacet || hasSvgSweep
            if (remaining > 0 && project) {
                optionalProof { projectedProbe(root, query) }?.let { return it }
            }
        }
        // A second pass over the supporting planes must not consume
        // the visits needed for an inexpensive proof in another branch.
        if (mayRefineRotation && remaining > 0) {
            refineRotation = true
            retry(root, query)?.let { return it }
        }
        capHints.split?.let(onSplit)
        return unresolved(root)
    }

    // A strict result at a corner or face centre certifies an open
    // neighbourhood even if no binary64 strip fits. Only the full probe
    // may ignore its boundary or suggest splits.
    private fun projectedProbe(root: Solid, query: IntervalGeometryCheck.Probe): Boolean? {
        val p = query.box.axes
        val frame = IdealPrismFrame.original(p, capHints)
        if (proves(root, p, true, openInterior = true, frame = frame)) return query.required == BoxRelation.INSIDE
        if (proves(root, p, false, openInterior = true, frame = frame)) return query.required == BoxRelation.OUTSIDE
        val needMaterial = query.partialOverlap || query.required == BoxRelation.OUTSIDE
        fun witness(point: VolumeAxes) = proves(root, point, needMaterial, frame = IdealPrismFrame.original(point))
        val ends = p.map { listOf(RealInterval(it.lower, it.lower), RealInterval(it.upper, it.upper)) }
        for (corner in axisBoxes(ends)) if (witness(corner)) return query.partialOverlap
        if (hasFacet || hasSvgSweep) {
            val centre = p.map {
                val mid = (it.lower * 0.5 + it.upper * 0.5).coerceIn(it.lower, it.upper)
                RealInterval(mid, mid)
            }
            for (i in p.indices) for (face in ends[i]) {
                if (witness(centre.toMutableList().apply { set(i, face) })) return query.partialOverlap
            }
        }
        return null
    }

    // The boundary of the original box has zero volume. Classify its
    // entire open interior through the Boolean tree. Never use this pass
    // for face neighbourhoods, sub-boxes or Minkowski point witnesses.
    private fun interior(root: Solid, query: IntervalGeometryCheck.Probe): Boolean? {
        refineZ = true
        refineMotion = true
        val p = query.box.axes
        val cap = IdealCapProbe(p[2])
        val z = IdealProbeZ.original(p[2], openInterior = true)
        if (proves(root, p, true, z, cap, openInterior = true)) return query.required == BoxRelation.INSIDE
        if (proves(root, p, false, z, cap, openInterior = true)) return query.required == BoxRelation.OUTSIDE
        return null
    }

    // Inside the probe an intersection reduces to one operand only
    // when all the others strictly contain the entire probe. Never
    // carry contact through a transform, cut or multi-part union.
    private fun contact(root: Solid, query: IntervalGeometryCheck.Probe): Boolean? {
        var body = root
        while (true) {
            charge()
            body = when (body.op) {
                "union" -> body.parts.singleOrNull() ?: return null
                "intersection" -> body.parts.singleOrNull { !proves(it, query.box.axes, true) } ?: return null
                else -> return body.primitive?.contact?.check(query, capHints)
            }
        }
    }

    private fun retry(root: Solid, query: IntervalGeometryCheck.Probe): Boolean? =
        optionalProof { search(root, query) }

    private inline fun <T> optionalProof(check: () -> T?): T? =
        try {
            check()
        } catch (e: DiagramBudgetExceeded) {
            if (remaining >= 0) throw e
            null
        } catch (_: ArithmeticException) {
            // A newly reached operand may have an unrepresentable inverse.
            // Preserve the original undecided result so splitting can proceed.
            null
        }

    private fun search(root: Solid, query: IntervalGeometryCheck.Probe): Boolean? {
        val p = query.box.axes
        val cap = if (!refineCap) null else IdealCapProbe(p[2], hints = capHints)
        val z = if (refineShared) IdealProbeZ.original(p[2], capHints) else null
        if (proves(root, p, true, z, cap)) return query.required == BoxRelation.INSIDE
        if (proves(root, p, false, z, cap)) return query.required == BoxRelation.OUTSIDE

        // For partial coverage one common sub-box of positive area or volume suffices:
        // exterior refutes containment, interior decides both overlap queries.
        val needMaterial = query.partialOverlap || query.required == BoxRelation.OUTSIDE
        if (refineCap) {
            // Strict membership of a face in the interior or exterior of
            // the entire CSG implies a positive-volume neighbourhood within
            // the probe, even when no binary64 strip fits in the gap.
            for (edge in listOf(p[2].lower, p[2].upper)) {
                val face = RealInterval(edge, edge)
                val faceZ = if (refineShared) IdealProbeZ.original(face) else null
                if (proves(root, listOf(p[0], p[1], face), needMaterial, faceZ, IdealCapProbe(face)))
                    return query.partialOverlap
            }
            return null
        }
        for (strip in faceStrips(query.box)) {
            if (proves(root, strip.axes, needMaterial)) return query.partialOverlap
        }
        for (part in probeSubsets(p)) {
            if (proves(root, part, needMaterial)) return query.partialOverlap
        }
        // A rounded corner may leave only a thin sliver near contact.
        // Keep earlier candidates first under the same traversal budget.
        if (!hasRoundedBox) return null
        try {
            for (part in probeSubsets(p, fineCorners = true)) {
                if (proves(root, part, needMaterial)) return query.partialOverlap
            }
        } catch (e: DiagramBudgetExceeded) {
            // Only the optional pass ran out of traversal visits. Preserve
            // the undecided result so interval coverage can split this box.
            if (remaining >= 0) throw e
        }
        return null
    }

    // Only a pin may be bounded from above by ignoring material removed
    // from it. A cutter must be the entire prism, including its centre.
    private fun column(s: Solid, upper: Boolean): RegularColumn? {
        charge()
        s.primitive?.let { return it.column }
        if (upper && s.op == "difference") return s.parts.firstOrNull()?.let { column(it, true) }
        val child = s.parts.singleOrNull() ?: return null
        val map = s.map
        if (map == null) return if (s.op == "union" || s.op == "difference") column(child, upper) else null
        val local = column(child, upper) ?: return null
        return if (map.planarAngle != null) local.rotate(map.planarAngle) else map.placeColumn?.invoke(local)
    }

    private fun unwrap(s: Solid): Solid {
        var body = s
        while (body.op == "union" && body.parts.size == 1) {
            charge()
            body = body.parts.single()
        }
        return body
    }

    private fun coaxial(root: Solid): Pair<RegularColumn, RegularColumn>? {
        val body = unwrap(root)
        if (body.op != "intersection" || body.parts.size != 2) return null
        var candidate: Pair<RegularColumn, RegularColumn>? = null
        for (i in 0..1) {
            val stock = unwrap(body.parts[i])
            if (stock.op != "difference" || stock.parts.size < 2) continue
            val pin = column(body.parts[1 - i], true) ?: continue
            for (j in 1 until stock.parts.size) {
                val hole = column(stock.parts[j], false) ?: continue
                if (!pin.matches(hole)) continue
                if (pin.fits(hole)) return pin to hole
                // A later concentric cut may contain the whole pin.
                if (candidate == null || hole.radius.upper > candidate.second.radius.upper) candidate = pin to hole
            }
        }
        return candidate
    }

    fun check(roots: List<BoundsNode>, result: JsonObject): Boolean? {
        val root = union(roots)
        // A file with no top-level invocation supplies no tree. Do not
        // certify it via the synthetic union used to combine selected roots.
        if (roots.isNotEmpty() && root.empty && (root.dim == 0 || root.dim == dimension)) {
            result.addProperty("emptyProof", if (root.dim == 0) "empty_groups" else "empty_operands")
            return false
        }
        if (root.dim != dimension) rejectVolume("no ${dimension}D body")
        // Keep the original traversal budget for inexpensive witnesses.
        // Only spend spare visits on orientation-dependent candidates.
        // A newly recognized extrusion must not push an existing thin
        // web beyond the face search limit, even in the offset pass.
        val allSeeds = seeds(root)
        val (deferred, primary) = allSeeds.partition { it.deferred }
        var found = witness(root, primary)
        if (found == null && remaining > 0 && dimension == 3 && columns >= 2 &&
            hasIntersection && root.missing == null && !opaqueMirror) {
            val contained = optionalProof {
                val (pin, hole) = coaxial(root) ?: return@optionalProof null
                if (pin.fits(hole)) return@optionalProof true
                found = pin.candidates(hole).firstOrNull { proves(root, it, true, columnProbe = true) }
                false
            }
            if (contained == true) {
                result.addProperty("emptyProof", "coaxial_prism_containment")
                return false
            }
        }
        if (found == null && deferred.isNotEmpty() && remaining > 0) {
            found = optionalProof { betweenFaces(root, allSeeds) ?: aroundSeeds(root, deferred) }
        }
        if (found == null && hasSum && dimension == 3 && remaining > 0) {
            found = optionalProof { betweenFaces(root, seeds(root, expandSums = true)) }
        }
        val axes = found ?: return unresolved(root)
        result.add("witnessBox", JsonObject().apply {
            add("min", JsonArray().apply { axes.forEach { add(it.lower) } })
            add("max", JsonArray().apply { axes.forEach { add(it.upper) } })
        })
        return true
    }

    private fun witness(root: Solid, seeds: List<Seed>): VolumeAxes? {
        for (seed in seeds) {
            val columns = seed.columns ?: continue
            for (box in columns) {
                if (box.size == dimension && box.all { it.lower < it.upper } && proves(root, box, true)) return box
            }
        }
        // An additional extrusion can push a thin web past the eight-seed
        // face search limit. Preserve the original candidates first. Every
        // proposed box must still pass the entire tree, including offsets.
        if (seeds.none { it.offsetProfile }) return betweenFaces(root, seeds) ?: aroundSeeds(root, seeds)
        val (offsets, others) = seeds.partition { it.offsetProfile }
        return betweenFaces(root, others) ?: aroundSeeds(root, others)
            ?: betweenFaces(root, seeds) ?: aroundSeeds(root, offsets)
    }

    private fun aroundSeeds(root: Solid, seeds: List<Seed>): VolumeAxes? {
        // Nested subtractions often leave narrow supports inside a hollow shell.
        val material = seeds.filter { it.cuts % 2 == 0 }
        val positive = if (dimension == 2) material.sortedByDescending { seed ->
            seed.extent.minOf { it.upper - it.lower }
        } else material.sortedByDescending { it.cuts }
        // Stacked imports often have their first few layers cut away.
        // Start with the middle occurrence, then retain the usual search.
        val imports = positive.filter { it.imported }
        val middle = imports.getOrNull(imports.size / 2)
        val ordered = if (middle == null) positive else listOf(middle) + positive.filter { it !== middle }
        for (seed in ordered) {
            val width = seed.extent.map { it.upper - it.lower }
            val radius = width.min() / 256
            if (!radius.isFinite() || radius <= 0) continue
            val mid = seed.extent.map { it.lower * .5 + it.upper * .5 }
            fun tryBox(x: Double, y: Double, z: Double): VolumeAxes? {
                val position = listOf(x, y, z)
                val box = List(dimension) { i ->
                    val v = mid[i] + position[i] * width[i]
                    if (!(v - radius < v && v < v + radius) || !(v - radius).isFinite() || !(v + radius).isFinite())
                        return null
                    RealInterval(v - radius, v + radius)
                }
                return box.takeIf { proves(root, it, true) }
            }
            tryBox(0.0, 0.0, 0.0)?.let { return it }
            if (seed.imported || dimension == 2) {
                for (d in listOf(-.5 + 1.0 / 128, .5 - 1.0 / 128)) {
                    tryBox(d, 0.0, 0.0)?.let { return it }
                    tryBox(0.0, d, 0.0)?.let { return it }
                }
            }
            for (z in if (dimension == 2) listOf(0.0) else listOf(-.25, .25, 0.0)) {
                if (z != 0.0) tryBox(0.0, 0.0, z)?.let { return it }
                for (d in listOf(.25, -.25, .4375, -.4375)) {
                    tryBox(d, 0.0, z)?.let { return it }
                    tryBox(0.0, d, z)?.let { return it }
                }
            }
        }
        return null
    }
}

private fun axisBoxes(choices: List<VolumeAxes>): Sequence<VolumeAxes> = sequence {
    for (x in choices[0]) for (y in choices[1]) {
        if (choices.size == 2) yield(listOf(x, y))
        else for (z in choices[2]) yield(listOf(x, y, z))
    }
}

// A polygon vertex may penetrate near a face centre but miss every corner.
// Check positive-volume subsets of the probe, never isolated samples.
private fun probeSubsets(p: VolumeAxes, fineCorners: Boolean = false): Sequence<VolumeAxes> = sequence {
    val ends = p.map { axis ->
        val step = (axis.upper - axis.lower) / if (fineCorners) 4096 else 1024
        val left = axis.lower + step
        val right = axis.upper - step
        if (!(axis.lower < left && left < right && right < axis.upper)) return@sequence
        val mid = axis.lower * .5 + axis.upper * .5
        buildList {
            add(RealInterval(axis.lower, left))
            add(RealInterval(right, axis.upper))
            if (!fineCorners && left < mid - step && mid - step < mid + step && mid + step < right)
                add(RealInterval(mid - step, mid + step))
        }
    }
    // Keep all original corners ahead of the extra work under tight budgets.
    yieldAll(axisBoxes(ends.map { it.take(2) }))
    if (fineCorners) return@sequence
    yieldAll(axisBoxes(ends).filter { box -> box.indices.any { i -> box[i] == ends[i].getOrNull(2) } })
}

internal fun idealVolumeProbe(
    roots: List<BoundsNode>, query: IntervalGeometryCheck.Probe, maxNodes: Int,
    assets: Map<String, ByteArray>, defaultMirror: Boolean, afterGuarded: Boolean = false,
    result: JsonObject? = null,
    approvedFont: () -> String? = { null },
    idealCgal: IdealCgal2021? = null,
    onDeferred: (MissingImport) -> Unit = {},
    onSplit: (IntervalSplitHint) -> Unit = {},
): Boolean? = try {
    val proof = VolumeProof(maxNodes, assets, defaultMirror, query.box.axes.size, probing = true,
        approvedFont = approvedFont, idealCgal = idealCgal, onDeferred = onDeferred)
    proof.probe(roots, query, afterGuarded, onSplit).also { if (result != null) proof.report(result) }
} catch (_: ArithmeticException) {
    rejectVolume("cannot enclose transformed coordinates")
}

/** Certify a common interior box or structural emptiness for every valuation.
 * Failure to find a box alone is always inconclusive. */
internal fun idealVolume(
    roots: List<BoundsNode>, maxNodes: Int, result: JsonObject, assets: Map<String, ByteArray>, defaultMirror: Boolean,
    dimension: Int = 3, approvedFont: () -> String? = { null },
    idealCgal: IdealCgal2021? = null, onDeferred: (MissingImport) -> Unit = {},
): Boolean? {
    return try {
        val proof = VolumeProof(maxNodes, assets, defaultMirror, dimension, approvedFont = approvedFont,
            idealCgal = idealCgal, onDeferred = onDeferred)
        proof.check(roots, result).also { proof.report(result) }
    } catch (_: ArithmeticException) {
        rejectVolume("cannot enclose transformed coordinates")
    }
}
