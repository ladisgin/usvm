package org.usvm.openscad

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.Strictness
import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import java.math.BigInteger
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

internal fun unsupportedGeometry(reason: String): Nothing = throw UnsupportedOperationException(reason)

internal fun importSuffix(file: String): String {
    val leaf = file.substringAfterLast('/')
    return if (leaf.lastIndexOf('.') > 0) leaf.substringAfterLast('.').lowercase() else ""
}

internal data class MissingImport(val reason: String, val source: JsonObject, @Transient val file: String? = null) {
    val dimension: Int? get() = when (file?.let(::importSuffix)) {
        "stl" -> 3
        "svg" -> 2
        else -> null
    }
}
internal class ActiveMissingImport(val asset: MissingImport) : UnsupportedOperationException(asset.reason)

internal fun geometryArguments(labels: List<*>, values: List<*>, positional: List<String>, extra: Set<String> = emptySet()): Map<String, Any?> {
    val result = mutableMapOf<String, Any?>()
    var named = false
    for ((i, raw) in labels.withIndex()) {
        val key = if (raw == null) {
            if (named || i >= positional.size) unsupportedGeometry("ambiguous positional geometry argument")
            positional[i]
        } else {
            named = true
            raw as String
        }
        if (key !in positional && key !in extra || key in result) unsupportedGeometry("unknown or repeated argument $key")
        result[key] = values[i]
    }
    return result
}

/** Intern CSG by operator, concrete argument values and ordered child handles. Each instance
 * belongs to one finite-domain analysis. Only roots demanded by a query are rendered. */
internal class GeometryExecution(
    private val maxNodes: Int,
    private val maxEvaluations: Int,
    private val assets: Map<String, ByteArray> = emptyMap(),
    private val continuousSearch: Boolean = false,
    private val hybrid: Boolean = false,
    private val radialProbes: Boolean = false,
    private val offsets: RadialOffsets = RadialOffsets(),
    private val trackSignedSlots: Boolean = false,
    private val measure: (String, String) -> Boolean = { source, contract -> measureGeometry(source, contract, assets) },
) {
    private data class Root(val site: String, val handle: Int, val continuous: Boolean)

    private data class Shape(val handle: Int, val continuous: Boolean, val root: Root? = null)

    // Shapes refer to the append-only CSG store. Arbitrary values (in
    // particular closures) can instead refer to reclaimed diagram handles.
    fun reusableShapes(value: Any?): List<*>? =
        (value as? List<*>)?.takeIf { it.size in 1..128 && it.all { item -> item is Shape } }?.toList()
    private data class Node(
        val operator: String, val labels: List<*>, val values: List<*>, val call: String?, val children: List<Shape>,
        val probeKey: ProbeKey?,
    )
    private val profileId = System.getenv("USVM_OPENSCAD_PROFILE_ID")
    private val manifold = System.getenv("USVM_OPENSCAD_BACKEND") == "Manifold"
    private val legacyCgal = !manifold && (System.getenv("USVM_OPENSCAD_STANDARD") ?: "2021.01") == "2021.01"
    private val legacyHybrid = hybrid && legacyCgal
    // One check per analysis, including interval refinement. A project
    // registering faces changes the Fontconfig set used for matching.
    private val approvedFont by lazy(LazyThreadSafetyMode.NONE) {
        if (legacyCgal && assets.keys.none { it.endsWith(".ttf") || it.endsWith(".otf") })
            matchIdealFont() else null
    }
    private data class Query(val contract: String, val roots: List<Shape>, val profileId: String?)
    private data class Section(val options: String, val children: List<Shape>)
    private data class SectionProbe(val section: Section, val xy: List<RealInterval>)

    private val nodes = mutableListOf<Node>()
    private val deferredImports = linkedSetOf<MissingImport>()
    // Only the selected tree can trigger this diagnostic. Multiple
    // occurrences and interval subdivisions share the same warning.
    private var ignored3D = false
    private val idealCgal: IdealCgal2021? =
        if (legacyCgal && profileId != null) IdealCgal2021 { ignored3D = true } else null
    private val handles = mutableMapOf<Node, Shape>()
    private val results = mutableMapOf<Query, Boolean>()
    // Terminal point checks can refute a spatial contract on a sub-box.
    // Do not publish those answers to nested operations or interval proofs.
    private val pointResults = mutableMapOf<Query, Boolean>()
    var pointDecisions = 0
        private set
    private val measurements = NativeMeasurements(assets) { scadValue(it) }
    fun measureValue(name: String, operands: List<Any?>): Any? =
        measurements.evaluate(name, operands, onHit = { cacheHits++ }) {
            if (evaluations >= maxEvaluations) throw DiagramBudgetExceeded("Geometry evaluation budget exceeded")
            evaluations++
        }

    private val lineDxf = LineDxf(assets)
    private val validatedSections = mutableSetOf<Section>()
    private val sectionResults = mutableMapOf<SectionProbe, BoxRelation>()
    // Set only for one traced box/point assessment. The observation is scoped to
    // a single evaluated tree, which can represent one of several program paths.
    var onUnresolvedZ: ((JsonObject) -> Unit)? = null
    var onIdealTree: ((List<BoundsNode>, IdealSpatialContract) -> Unit)? = null

    val nodeCount get() = nodes.size
    var evaluations = 0
        private set
    var analyticalDecisions = 0
        private set
    var geometryFallbacks = 0
        private set
    var boxChecks = 0
        private set
    var boundsChecks = 0
        private set
    var sectionEvaluations = 0
        private set
    var cacheHits = 0
        private set

    private fun shapes(value: Any?): List<Shape> = vector(value).map {
        it as? Shape ?: unsupportedGeometry("Expected a CSG child")
    }

    // OpenSCAD selects the first marked node in preorder. Traversal is
    // independent of evaluation: later arguments and assertions still run.
    private fun firstRoot(children: List<Shape>): Root? = children.firstNotNullOfOrNull { it.root }

    fun markRoot(operands: List<Any?>): List<Any> {
        val site = operands[0] as? String ?: unsupportedGeometry("Expected a root modifier site")
        val children = shapes(operands[1])
        if (children.isEmpty()) return emptyList()
        val shape = children.singleOrNull() ?: unsupportedGeometry("Root modifier requires one CSG node")
        return listOf(shape.copy(root = Root(site, shape.handle, shape.continuous)))
    }

    // The loop slot can contain an object, a closure or undef. Reject those
    // values before interning the key or exposing it as ordinary JSON data.
    private fun checkedProbeKey(raw: Any?): ProbeKey {
        var remaining = 8192
        fun normalize(value: Any?, depth: Int): Any {
            if (depth > 32 || --remaining < 0) unsupportedGeometry("Probe key too large")
            return when (value) {
                is String, is Boolean -> value
                is Number -> {
                    val n = value.toDouble()
                    if (!n.isFinite()) unsupportedGeometry("Non-finite probe key")
                    // List.equals distinguishes signed zeros. SCAD equality does not.
                    if (n == 0.0) 0.0 else n
                }
                is List<*> -> value.map { normalize(it, depth + 1) }
                else -> unsupportedGeometry("Unsupported probe loop value")
            }
        }
        val key = vector(raw)
        if (key.isEmpty()) unsupportedGeometry("Missing probe key")
        if (!trackSignedSlots) return ProbeKey(key.map { normalize(it, 1) })
        val slots = mutableListOf<ProbeSlot>()
        val exact = key.mapIndexed { i, frame ->
            if (frame is List<*> && frame.size == 10 && frame[0] == "for") {
                // Optional evidence must not invalidate a usable original iteration value.
                probeSlot(i, frame)?.let(slots::add)
                normalize(frame.take(8), 1)
            } else normalize(frame, 1)
        }
        return ProbeKey(exact, slots.singleOrNull())
    }

    fun node(operands: List<Any?>, facts: OrderFacts? = null): List<Any> {
        val name = operands[0] as? String
        if (name !in operators) unsupportedGeometry("Unsupported CSG operator: $name")
        val labels = vector(operands[1])
        fun boundedArgument(value: Any?): Any? = when (value) {
            // Geometry consumes outer bounds. Selecting each independent
            // minimum here would fork every combination before the CSG check.
            is IntervalExtremum -> value.boundsAt(requireNotNull(facts))
            is AffineValue -> value.copy(bounds = value.enclose(requireNotNull(facts), value.bounds))
            is List<*> -> value.map(::boundedArgument)
            else -> value
        }
        val arguments = vector(operands[2])
        val values = if (facts == null) arguments else arguments.map(::boundedArgument)
        if (labels.size != values.size) unsupportedGeometry("CSG argument label count differs from value count")
        if (name == "background" && values.isNotEmpty()) unsupportedGeometry("Unexpected background argument")
        for ((i, label) in labels.withIndex()) {
            if (label != null && (label !is String || !identifier.matches(label))) {
                unsupportedGeometry("Invalid CSG argument name")
            }
            val value = values[i]
            if (value is ComputedStl && (name != "import" || label != "file" || !value.file.endsWith(".stl"))) {
                unsupportedGeometry("Expected a computed STL import filename")
            }
        }
        // Retain the marker in Node.values for ideal geometry. Only file validation
        // and the serialized import call consume its embedded asset key.
        fun argument(index: Int): Any? = (values[index] as? ComputedStl)?.file ?: values[index]
        var missing: MissingImport? = null
        if (name == "import" || name == "surface") {
            val allowed = if (name == "surface") surfaceArguments else importArguments
            val fileIndex = labels.indexOf("file")
            if (name == "import") missing = values.getOrNull(fileIndex) as? MissingImport
            if (fileIndex < 0 || labels.distinct().size != labels.size || labels.any { it !in allowed } ||
                (missing == null && (argument(fileIndex) as? String) !in assets.keys) || shapes(operands[3]).isNotEmpty()) {
                unsupportedGeometry("Expected an embedded asset and supported named geometry arguments")
            }
        }
        // The first positional parameter in the 2021 extruders doubles as a
        // deprecated filename. Never let a symbolic string select a host path.
        if (name == "linear_extrude" || name == "rotate_extrude") {
            val positional = labels.indexOf(null)
            for (i in labels.indices) {
                if (i != positional && labels[i] != "file") continue
                val value = values[i]
                if (value is String && (!value.endsWith(".dxf") || value !in assets)) {
                    unsupportedGeometry("Expected an embedded DXF profile")
                }
            }
        }
        val argsAreContinuous = values.any(::containsInterval)
        val call = if (missing != null) {
            deferredImports.add(missing)
            if (!argsAreContinuous) for (value in values) if (value !== missing) scadValue(value)
            null
        } else if (argsAreContinuous) null else if (name == "background") "%union()" else {
            val args = values.indices.joinToString(",") { index ->
                val label = labels[index]
                (if (label == null) "" else "$label=") + scadValue(argument(index))
            }
            "$name($args)"
        }
        val children = shapes(operands[3])
        val root = firstRoot(children)
        // Marks belong to an instantiation and must not change the interned geometry.
        val node = Node(requireNotNull(name), labels, values, call,
            children.map { if (it.root == null) it else it.copy(root = null) },
            if (operands.size == 5) checkedProbeKey(operands[4]) else null)
        val shape = handles.getOrPut(node) {
            if (nodes.size >= maxNodes) throw DiagramBudgetExceeded("CSG node budget exceeded")
            nodes.add(node)
            Shape(nodes.lastIndex, argsAreContinuous || node.children.any { it.continuous })
        }
        return listOf(if (root == null) shape else shape.copy(root = root))
    }

    private fun selectedRoots(value: Any?): List<Shape> {
        val children = shapes(value)
        val root = firstRoot(children)
        return if (root == null) children else listOf(Shape(root.handle, root.continuous))
    }

    // All represented terms are nonempty. Counts are monotone, so saturating
    // unused complements cannot affect an exact result below the limit.
    private data class Dnf(val products: BigInteger, val literals: BigInteger) {
        operator fun plus(b: Dnf) =
            Dnf((products + b.products).min(cap), (literals + b.literals).min(cap))

        operator fun times(b: Dnf) = Dnf(
            (products * b.products).min(cap),
            (literals * b.products + b.literals * products).min(cap),
        )

        companion object {
            val cap: BigInteger = BigInteger.ONE.shiftLeft(1024)
        }
    }

    private data class Forms(val positive: Dnf, val negative: Dnf)

    private val forms = mutableListOf<Forms?>()

    /** Formal expression size, without bounding-box pruning or Boolean simplification.
     * Child handles precede their parents. Shared subtrees are counted per occurrence. */
    private fun countDnf(roots: List<Shape>): Dnf {
        fun combine(operator: String, children: List<Shape>): Forms? {
            var acc: Forms? = null
            for (child in children) {
                val b = forms[child.handle] ?: continue
                val a = acc
                acc = when {
                    a == null -> b
                    operator == "difference" -> Forms(a.positive * b.negative, a.negative + b.positive)
                    operator == "intersection" -> Forms(a.positive * b.positive, a.negative + b.negative)
                    else -> Forms(a.positive + b.positive, a.negative * b.negative)
                }
            }
            return acc
        }
        val atom = Dnf(BigInteger.ONE, BigInteger.ONE)
        // The DAG is append-only throughout a finite-domain search.
        while (forms.size < nodes.size) {
            val node = nodes[forms.size]
            forms.add(when (node.operator) {
                "background" -> null
                "union", "intersection", "difference", "translate", "rotate", "scale",
                "mirror", "multmatrix", "color" -> combine(node.operator, node.children)
                else -> Forms(atom, atom)
            })
        }
        val count = combine("union", roots)?.positive ?: Dnf(BigInteger.ZERO, BigInteger.ZERO)
        if (count.literals >= Dnf.cap) throw DiagramBudgetExceeded("Formal DNF size exceeds 1024 bits")
        return count
    }

    fun complexity(value: Any?): JsonObject {
        val count = countDnf(selectedRoots(value))
        return JsonObject().apply {
            addProperty("products", count.products)
            addProperty("literals", count.literals)
        }
    }

    /** Inspect the evaluated primitive arguments in local coordinates, before CSG operations. */
    fun polyhedronFaces(value: Any?): JsonObject {
        val mesh = polyhedron(selectedRoots(value))
        return Gson().toJsonTree(mesh).asJsonObject
    }

    private data class Mesh(val points: List<List<Number>>, val faces: List<List<Int>>) {
        fun pairedEdges(byCoordinate: Boolean): Boolean {
            val ids = if (byCoordinate) {
                val seen = mutableMapOf<List<BigDecimal>, Int>()
                points.map { point ->
                    val key = point.map(::csgCoordinate)
                    seen.getOrPut(key) { seen.size }
                }
            } else points.indices.toList()
            val directed = mutableSetOf<Pair<Int, Int>>()
            for (face in faces) {
                val vertices = face.map { ids[it] }
                if (vertices.size < 3 || vertices.distinct().size != vertices.size) return false
                var previous = vertices.last()
                for (current in vertices) {
                    if (!directed.add(previous to current)) return false
                    previous = current
                }
            }
            return directed.isNotEmpty() && directed.all { (a, b) -> (b to a) in directed }
        }
    }

    private fun polyhedron(roots: List<Shape>, planarity: Boolean = false): Mesh {
        val pending = ArrayDeque(roots)
        var visited = 0
        var target: Node? = null
        while (pending.isNotEmpty()) {
            if (++visited > maxNodes) throw DiagramBudgetExceeded("Expanded CSG node budget exceeded")
            val node = nodes[pending.removeLast().handle]
            if (node.operator == "polyhedron") {
                if (target != null) unsupportedGeometry("Expected one polyhedron occurrence, found multiple")
                target = node
            }
            if (node.children.size > maxNodes - visited - pending.size)
                throw DiagramBudgetExceeded("Expanded CSG node budget exceeded")
            pending.addAll(node.children)
        }
        val node = target ?: unsupportedGeometry("No polyhedron in selected CSG tree")
        val args = geometryArguments(node.labels, node.values, listOf("points", "faces", "convexity"))
        val rawPoints = vector(args["points"])
        val rawFaces = vector(args["faces"])
        if (planarity) {
            if (rawPoints.size > minOf(maxNodes, 1_000_000) || rawFaces.size > maxNodes)
                throw DiagramBudgetExceeded("Planarity mesh size budget exceeded")
            if (rawFaces.isEmpty()) unsupportedGeometry("Expected a nonempty list of faces")
            var remaining = minOf(8L * maxNodes, 1_000_000L)
            for (row in rawFaces) {
                val size = vector(row).size
                remaining -= size
                if (size > 65_536 || remaining < 0)
                    throw DiagramBudgetExceeded("Planarity face index budget exceeded")
                if (size < 3) unsupportedGeometry("Expected at least three indices per face")
            }
        }
        val points = rawPoints.map { row ->
            val point = vector(row)
            if (point.size != 3 || point.any { it !is Number || !it.toDouble().isFinite() })
                unsupportedGeometry("Expected finite 3D polyhedron points")
            point.map { it as Number }
        }
        val faces = rawFaces.map { row ->
            vector(row).map { index ->
                val n = (index as? Number)?.toDouble() ?: unsupportedGeometry("Expected numeric face index")
                val i = n.toInt()
                if (i.toDouble() != n || i !in points.indices) unsupportedGeometry("Invalid polyhedron face index")
                i
            }
        }
        if (planarity && faces.any { it.toSet().size != it.size })
            unsupportedGeometry("Repeated vertex index in a face")
        return Mesh(points, faces)
    }

    private fun boundsTrees(
        shapes: List<Shape>, skipUnaryUnions: Boolean = false,
        onMissing: (MissingImport) -> Unit = { throw ActiveMissingImport(it) }, visit: () -> Int,
    ): List<BoundsNode> {
        fun tree(shape: Shape, depth: Int, background: Boolean): BoundsNode {
            if (visit() > maxNodes || depth > 128) throw DiagramBudgetExceeded("Interval CSG traversal budget exceeded")
            var node = nodes[shape.handle]
            // BOSL2 helper calls introduce long chains of identity groups. Count
            // every occurrence, but only recurse at a real operation or branch.
            while (skipUnaryUnions && node.operator == "union" && node.labels.isEmpty() && node.children.size == 1) {
                if (visit() > maxNodes) throw DiagramBudgetExceeded("Interval CSG traversal budget exceeded")
                node = nodes[node.children.single().handle]
            }
            // The first ! may select an import below a discarded % wrapper.
            // Check each occurrence after root selection, including shared nodes.
            if (!background && node.operator == "import") {
                val asset = node.values.getOrNull(node.labels.indexOf("file"))
                if (asset is MissingImport) onMissing(asset)
            }
            val hidden = background || node.operator == "background"
            return BoundsNode(node.operator, node.labels, node.values,
                node.children.map { tree(it, depth + 1, hidden) }, node.probeKey)
        }
        return shapes.map { tree(it, 1, false) }
    }

    // Expose one level at a time. Probe traversal budgets every occurrence before
    // expanding it, even if the same interned handle occurs under multiple parents.
    private inner class ProbeChildren(private val shapes: List<Shape>) : AbstractList<BoundsNode>() {
        override val size get() = shapes.size

        override fun get(index: Int): BoundsNode {
            val node = nodes[shapes[index].handle]
            return BoundsNode(node.operator, node.labels, node.values, ProbeChildren(node.children), node.probeKey)
        }
    }

    fun suggestProbes(value: Any?): JsonObject =
        probeSuggestions(ProbeChildren(selectedRoots(value)), maxNodes, radial = radialProbes, offsets = offsets)

    fun trackingFrame(
        value: Any?, keys: MutableMap<List<*>, Int>, paths: ProbePathBudget = ProbePathBudget(),
        sites: ProbeSites = ProbeSites(),
    ): JsonObject = probeSuggestions(ProbeChildren(selectedRoots(value)), maxNodes, keys, paths, radialProbes, offsets, sites)

    fun reportIdealWarnings(result: JsonObject, defaultMirror: Boolean) {
        if (deferredImports.isNotEmpty()) result.add("deferredImports", Gson().toJsonTree(deferredImports))
        val warnings = com.google.gson.JsonArray()
        if (defaultMirror && nodes.any { it.operator == "mirror" && it.labels.isEmpty() }) {
            warnings.add("WARNING: Unable to convert mirror(undef) parameter to a vec3 or vec2 of numbers")
        }
        if (ignored3D) warnings.add("WARNING: Ignoring 3D child object for 2D operation")
        if (warnings.size() > 0) result.add("idealWarnings", warnings)
    }

    fun idealSpatial(
        value: Any?, contract: IdealSpatialContract, defaultMirror: Boolean = false,
        onSplit: (IntervalSplitHint) -> Unit = {},
    ): JsonObject {
        boxChecks++
        var visits = 0
        val roots = boundsTrees(selectedRoots(value), contract.kind == "nonempty" || contract.kind == "empty",
            onMissing = { if (it.dimension == null || contract.genus != null) throw ActiveMissingImport(it) }) { ++visits }
        return idealSpatialObservation(roots, contract, maxNodes,
            if (legacyCgal) assets else emptyMap(), defaultMirror, approvedFont = { approvedFont },
            idealCgal = idealCgal, onDeferred = { deferredImports.add(it) }, onSplit = onSplit).also {
            onIdealTree?.invoke(roots, contract)
        }
    }

    fun idealHeight(value: Any?, contract: IntervalGeometryCheck.AxisBounds): JsonObject {
        boxChecks++
        boundsChecks++
        var visits = 0
        return idealCsgZObservation(boundsTrees(selectedRoots(value)) { ++visits }, contract, refine = true)
            ?: unsupportedGeometry("Cannot enclose ideal CSG height for this tree")
    }

    fun check(operands: List<Any?>): Boolean = check(operands, proposeCandidate = false) as Boolean

    fun check(operands: List<Any?>, proposeCandidate: Boolean): Any {
        val contract = operands[0] as? String ?: unsupportedGeometry("Expected a geometry query string")
        val query = Query(contract, selectedRoots(operands[1]), profileId)
        results[query]?.let { cacheHits++; return it }
        val hasIntervals = query.roots.any { it.continuous }
        if (contract.startsWith("csg_complexity:")) {
            if (continuousSearch || hasIntervals) unsupportedGeometry("Preview complexity requires finite inputs")
            val limit = contract.substringAfter(':').toLongOrNull()?.takeIf { it in 0L..9007199254740991L }
                ?: unsupportedGeometry("Invalid preview literal limit")
            if (evaluations >= maxEvaluations) throw DiagramBudgetExceeded("Geometry evaluation budget exceeded")
            evaluations++
            val passed = countDnf(query.roots).literals <= BigInteger.valueOf(limit)
            results[query] = passed
            return passed
        }
        if (contract in listOf("polyhedron_edges:index", "polyhedron_edges:csg6",
                "polyhedron_simple:csg6", "polyhedron_planar:csg6")) {
            if (continuousSearch || hasIntervals) unsupportedGeometry("Mesh checks require finite inputs")
            if (evaluations >= maxEvaluations) throw DiagramBudgetExceeded("Geometry evaluation budget exceeded")
            evaluations++
            val mesh = polyhedron(query.roots, planarity = contract == "polyhedron_planar:csg6")
            val passed = when (contract) {
                "polyhedron_simple:csg6" -> simpleTriangles(mesh.points, mesh.faces, maxNodes)
                "polyhedron_planar:csg6" -> planarFaces(mesh.points, mesh.faces)
                else -> mesh.pairedEdges(contract.endsWith(":csg6"))
            }
            results[query] = passed
            return passed
        }
        val checks = when {
            manifold -> {
                if (continuousSearch || hasIntervals) unsupportedGeometry("Manifold geometry requires finite inputs")
                // The existing bounds enclosures have not been proved on the exported Manifold mesh.
                null
            }
            hybrid -> {
                if (continuousSearch || hasIntervals) unsupportedGeometry("Hybrid checks require finite inputs")
                try {
                    intervalGeometryChecks(contract)
                } catch (_: UnsupportedOperationException) {
                    // The native kernel accepts a wider range of coordinates.
                    null
                }
            }
            hasIntervals -> intervalGeometryChecks(contract)
            // A concrete candidate in a continuous bounds search must use the same analytical
            // predicate as its enclosing box. Only terminal points may use probe refutations.
            continuousSearch -> try {
                intervalGeometryChecks(contract).takeIf { list -> proposeCandidate || list.all { it is IntervalGeometryCheck.AxisBounds } }
            } catch (_: UnsupportedOperationException) {
                null
            }
            else -> null
        }
        if (checks != null) {
            val pointProbe = continuousSearch && proposeCandidate && !hasIntervals &&
                checks.any { it is IntervalGeometryCheck.Probe }
            if (pointProbe) pointResults[query]?.let { cacheHits++; return it }
            boxChecks++
            var visits = 0
            val holes = legacyHybrid && checks.all { it is IntervalGeometryCheck.Probe && it.required == BoxRelation.OUTSIDE }
            val roots by lazy { boundsTrees(query.roots) { ++visits } }
            val contact by lazy { roots.any(::possibleBoreContact) }
            val clear: () -> Boolean = { !contact }
            var hasDifference = false
            var hasExtrusion = false
            fun classify(shape: Shape, box: GeometryBox, depth: Int, cut: Boolean = false,
                         capZ: RealInterval? = null): BoxRelation {
                if (++visits > maxNodes || depth > 128) throw DiagramBudgetExceeded("Interval CSG traversal budget exceeded")
                val node = nodes[shape.handle]
                // A parameterless union over an empty loop emits no material in 2021.01.
                val emptyUnion = legacyCgal && pointProbe && node.operator == "union" && node.labels.isEmpty()
                if ((hybrid || pointProbe) && !emptyUnion && node.children.isEmpty() &&
                    node.operator !in setOf("cube", "cylinder", "sphere"))
                    unsupportedGeometry("Unresolved finite CSG leaf")
                // Other pairs (including two cubes) keep their existing envelope traversal budget.
                if (legacyCgal && node.operator == "minkowski" && node.children.size == 2 &&
                    node.children.map { nodes[it.handle].operator }.toSet() == setOf("cube", "cylinder")
                ) {
                    visits += 2
                    if (visits > maxNodes || depth >= 128)
                        throw DiagramBudgetExceeded("Interval CSG traversal budget exceeded")
                    val pair = node.children.map {
                        val leaf = nodes[it.handle]
                        if (leaf.children.isNotEmpty()) unsupportedGeometry("Expected direct Minkowski operands")
                        BoundsNode(leaf.operator, leaf.labels, leaf.values, emptyList())
                    }
                    return minkowskiPrismRelation(BoundsNode(node.operator, node.labels, node.values, pair), box)
                }
                if (node.operator == "difference") hasDifference = true
                if (node.operator == "linear_extrude") {
                    hasExtrusion = true
                    val child = node.children.singleOrNull()?.let { nodes[it.handle] }
                    // Two direct squares form an implicit union. Charge the extra
                    // operator only when the source actually supplies one.
                    val group = child?.takeIf { (it.operator == "union" || it.operator == "difference") &&
                        it.children.size == 2 }
                    val leaves = group?.children ?: node.children
                    if (leaves.size in 1..2 && leaves.all {
                            val leaf = nodes[it.handle]
                            leaf.operator == "square" && leaf.children.isEmpty()
                        }) {
                        val extra = if (group == null) 0 else 1
                        visits += leaves.size + extra
                        if (visits > maxNodes || depth + 1 + extra > 128)
                            throw DiagramBudgetExceeded("Interval CSG traversal budget exceeded")
                        val loops = leaves.map {
                            val leaf = nodes[it.handle]
                            BoundsNode(leaf.operator, leaf.labels, leaf.values, emptyList())
                        }
                        val sections = if (group == null) loops else
                            listOf(BoundsNode(group.operator, group.labels, group.values, loops))
                        val prism = BoundsNode(node.operator, node.labels, node.values, sections)
                        prismRelation(prism, box)?.let { return it }
                    }
                    if (child?.operator == "import" && child.children.isEmpty() &&
                        (++visits > maxNodes || depth >= 128))
                        throw DiagramBudgetExceeded("Interval CSG traversal budget exceeded")
                    return extrusionRelation(node.labels, node.values, box) { xy -> classifySection(node, xy, pointProbe) }
                }
                if (holes && cut && node.operator == "hull" && node.labels.isEmpty() &&
                    node.children.size in 2..8 && node.children.all { partShape ->
                        val part = nodes[partShape.handle]
                        part.operator == "translate" && part.children.singleOrNull()?.let {
                            nodes[it.handle].operator in setOf("cube", "cylinder")
                        } == true
                    }
                ) {
                    // Validate every operand, including its facet count and transforms.
                    // The hull may bridge a gap: only another operand of the enclosing
                    // Boolean operation can prove the result in this case.
                    node.children.forEach { classify(it, box, depth + 1, cut) }
                    return BoxRelation.UNKNOWN
                }
                // Only consult the additional contact guard when the original
                // facet-size check would have declined the cylinder.
                val compact = clear.takeIf { holes && (cut || node.operator != "cylinder") }
                return classifyGeometry(node.operator, node.labels, node.values, node.children.size, box, compact,
                    allowEmptyCylinder = legacyCgal, capZ = capZ) { index, probe ->
                    // Only translations and Booleans preserve a short, unrotated cap path.
                    // The normal classifier has already validated the translation vector.
                    val nextZ = if (capZ == null || depth > 16) null else when (node.operator) {
                        "union", "difference", "intersection" -> capZ
                        "translate" -> translatedCapProbe(capZ, node.values.single())
                        else -> null
                    }
                    classify(node.children[index], probe, depth + 1, cut || node.operator == "difference", nextZ)
                }
            }
            val retainedFaces by lazy { if (legacyHybrid) retainedCubeFaces(roots) else null }
            val extrema = mutableMapOf<Int, Pair<RealInterval, RealInterval>>()
            var fallback = false
            var remainingChecks = checks.size
            val passed = try {
                checks.all { check ->
                    remainingChecks--
                    when (check) {
                        is IntervalGeometryCheck.AxisBounds -> check.check(extrema.getOrPut(check.axis) {
                            boundsChecks++
                            val solid = solidAxisBounds(roots, check.axis)
                                ?: if (legacyHybrid) cylinderAxisBounds(roots, check.axis) else null
                            solid ?: retainedFaces?.get(check.axis)
                                ?: (if (check.axis == 2) symbolicZBounds(roots) else null)
                                ?: run {
                                    onUnresolvedZ?.let { capture -> idealCsgZObservation(roots, check)?.let(capture) }
                                    throw IntervalRefinement("Cannot enclose attained bounds on axis ${check.axis}")
                                }
                        })
                        is IntervalGeometryCheck.Probe -> {
                            val compactCaps = hasIntervals && legacyCgal
                            fun relationAt(box: GeometryBox) = unionRelations(query.roots.map {
                                classify(it, box, 1, capZ = box.axes[2].takeIf { compactCaps })
                            })
                            val before = visits
                            val relation = try {
                                relationAt(check.box)
                            } catch (failure: UnsupportedOperationException) {
                                // Only strict separation can be inferred from an
                                // outer bound. Preserve all other inconclusive cases.
                                if (!hasIntervals || check.required != BoxRelation.OUTSIDE ||
                                    !roots.all { outsideExtrusion(it, check.box) ||
                                        outsideRevolution(it, check.box) || outsideAggregate(it, check.box) }
                                ) throw failure
                                BoxRelation.OUTSIDE
                            }
                            val cost = visits - before
                            if (compactCaps && check.required == BoxRelation.OUTSIDE && relation == BoxRelation.UNKNOWN &&
                                // Avoid additional kernel calls for extrusion sections.
                                cost > 0 && hasDifference && !hasExtrusion &&
                                outsideBySlabs(check.box, (maxNodes - visits) / cost - remainingChecks, ::relationAt)
                            ) return@all true
                            if (!pointProbe && check.required == BoxRelation.INSIDE && relation == BoxRelation.UNKNOWN &&
                                isCubePair(query.roots) &&
                                // Leave one full traversal per remaining clause. Optional
                                // probes must not block a later check or its native fallback.
                                coversByPair(check.box, (maxNodes - visits) / cost - remainingChecks, ::relationAt)
                            ) return@all true
                            if (check.partialOverlap && relation == BoxRelation.UNKNOWN) {
                                // Reserve the later clauses. Never issue additional
                                // native section queries to look for an interior web.
                                if (cost > 0 && overlapsByStrips(check.box, (maxNodes - visits) / cost - remainingChecks,
                                        { if (hasExtrusion) null else roots }, ::relationAt)) return@all true
                            } else if (pointProbe && relation == BoxRelation.UNKNOWN) {
                                // One strictly opposite subvolume refutes the universal
                                // requirement. Passing subvolumes never prove it.
                                for (strip in faceStrips(check.box)) {
                                    if (cost > maxNodes - visits) break
                                    val part = relationAt(strip)
                                    if (part != BoxRelation.UNKNOWN && part != check.required) return@all false
                                }
                            }
                            if (relation == BoxRelation.UNKNOWN || (!hybrid && !pointProbe && relation != check.required))
                                throw IntervalRefinement("Box relation requires subdivision or a concrete geometry observation")
                            relation == check.required
                        }
                    }
                }
            } catch (failure: RuntimeException) {
                // The complete selected tree is constant on this path. The same geometry
                // can also occur at a concrete witness; both use the identical interned tree.
                val unresolved = failure is IntervalRefinement || failure is UnsupportedOperationException
                val fixedHorizontal = continuousSearch && !hasIntervals &&
                    checks.any { it is IntervalGeometryCheck.AxisBounds && it.axis != 2 }
                // Optional classification may run out of visits across several
                // clauses. The native path enforces its own expansion budget.
                if (!unresolved && !((hybrid || pointProbe) && failure is DiagramBudgetExceeded)) throw failure
                if (hybrid) {
                    fallback = true
                    geometryFallbacks++
                    observe(render(query.roots), contract)
                } else if (pointProbe) {
                    fallback = true
                    observe(render(query.roots), contract)
                } else if (fixedHorizontal) observe(render(query.roots), contract)
                else if (proposeCandidate && continuousSearch && !hasIntervals &&
                    checks.filterIsInstance<IntervalGeometryCheck.AxisBounds>().any { outsideZEnvelope(roots, it) }
                ) return OuterBoundsMiss
                else throw failure
            }
            if (hybrid && !fallback) analyticalDecisions++
            if (pointProbe && !fallback) {
                pointResults[query] = passed
                pointDecisions++
            } else results[query] = passed
            return passed
        }
        if (hybrid) geometryFallbacks++
        val source = render(query.roots)
        val passed = observe(source, contract)
        results[query] = passed
        return passed
    }

    // A channel probe may extend beyond both ends of a cutter. Cover the entire closed Z interval
    // by adjacent sub-boxes. Each must be outside the body or inside a cut for every input.
    private fun outsideBySlabs(box: GeometryBox, remaining: Int, relation: (GeometryBox) -> BoxRelation): Boolean {
        var budget = minOf(remaining, 32)
        fun outside(lo: Double, hi: Double): Boolean {
            if (budget-- <= 0) return false
            val slice = box.copy(axes = box.axes.take(2) + RealInterval(lo, hi))
            return when (relation(slice)) {
                BoxRelation.OUTSIDE -> true
                BoxRelation.INSIDE -> false
                BoxRelation.UNKNOWN -> {
                    val mid = lo + (hi - lo) / 2
                    lo < mid && mid < hi && outside(lo, mid) && outside(mid, hi)
                }
            }
        }
        val z = box.axes[2]
        val mid = z.lower + (z.upper - z.lower) / 2
        return z.lower < mid && mid < z.upper && outside(z.lower, mid) && outside(mid, z.upper)
    }

    private fun isCubePair(roots: List<Shape>): Boolean {
        val single = roots.singleOrNull()?.let { nodes[it.handle] }
        val parts = if (single?.operator == "union") single.children else roots
        return parts.size == 2 && parts.all { part ->
            val node = nodes[part.handle]
            node.operator == "cube" || (node.operator == "translate" &&
                node.children.singleOrNull()?.let { nodes[it.handle].operator } == "cube")
        }
    }

    // Look for a cut inside an overlap. Each closed part must be contained
    // with the ordinary vertex and translation guards, including the cut.
    // A failed search only declines this proof. Each call traverses the same
    // fixed tree as the initial test and shares its node budget.
    private fun coversByPair(box: GeometryBox, remaining: Int, relation: (GeometryBox) -> BoxRelation): Boolean {
        var budget = remaining
        for ((axis, original) in box.axes.withIndex()) {
            var lo = original.lower
            var hi = original.upper
            fun inside(start: Double, end: Double): Boolean {
                val axes = box.axes.toMutableList()
                axes[axis] = RealInterval(start, end)
                return relation(box.copy(axes = axes)) == BoxRelation.INSIDE
            }
            for (attempt in 1..8) {
                if (budget < 2) return false
                val cut = lo + (hi - lo) / 2
                if (cut <= lo || cut >= hi) break
                budget -= 2
                val left = inside(original.lower, cut)
                val right = inside(cut, original.upper)
                when {
                    left && right -> return true
                    left -> lo = cut
                    right -> hi = cut
                    else -> break
                }
            }
        }
        return false
    }

    private fun observe(source: String, contract: String, section: Boolean = false): Boolean {
        if (evaluations >= maxEvaluations) throw DiagramBudgetExceeded("Geometry evaluation budget exceeded")
        evaluations++
        if (section) sectionEvaluations++
        return measure(source, contract)
    }

    private fun classifySection(node: Node, xy: List<RealInterval>, pointProbe: Boolean): BoxRelation {
        if (node.children.any { it.continuous }) unsupportedGeometry("Continuous extrusion requires a constant planar profile")
        val profile = node.children.singleOrNull()?.let { nodes[it.handle] }
        if (profile?.operator == "import" && profile.children.isEmpty()) {
            // extrusionRelation has already validated height, centering, scale,
            // twist and slices. Restrict the remaining native options here.
            val safeOptions = node.labels.zip(node.values).all { (label, value) ->
                val number = (value as? Number)?.toDouble()
                when (label) {
                    "convexity" -> number != null && number in 1.0..256.0 && number == Math.rint(number)
                    "\$fn" -> number != null && number in 0.0..256.0 && number == Math.rint(number)
                    "\$fa", "\$fs" -> number != null && number.isFinite() && number >= 0.01
                    else -> true
                }
            }
            if (safeOptions) lineDxf.classify(profile.labels, profile.values, xy)?.let { return it }
        }
        if (hybrid) unsupportedGeometry("Unresolved hybrid extrusion")
        // Preserve fixed fragment settings inherited by raw-IR children. The reference
        // extrusion uses an interior slice well away from either cap.
        val options = node.labels.zip(node.values).filter { (label, _) ->
            label != null && label != "height" && label != "center"
        }.joinToString("") { (label, value) -> ",$label=" + scadValue(value) }
        val section = Section(options, node.children)
        val key = SectionProbe(section, xy)
        sectionResults[key]?.let { cacheHits++; return it }
        if (pointProbe) unsupportedGeometry("Unresolved point requires a full-tree observation")
        val source = "linear_extrude(height=2,center=false$options){\n" + render(node.children) + "}\n"
        fun sample(contract: String) = observe(source, contract, section = true)
        if (section !in validatedSections) {
            // The native XY rounding guard applies to bounded, nonempty sections.
            if (!sample("""{"kind":"bounds","min":[0,0,null],"max":[0,0,null],"tolerance":4096}"""))
                unsupportedGeometry("Extrusion profile is empty or exceeds the 4096-unit coordinate guard")
            validatedSections.add(section)
        }
        val min = "[${xy[0].lower},${xy[1].lower},0.5]"
        val max = "[${xy[0].upper},${xy[1].upper},1.5]"
        fun check(kind: String) = sample("""{"kind":"$kind","min":$min,"max":$max}""")
        val relation = when {
            check("disjoint_box") -> BoxRelation.OUTSIDE
            check("contains_box") -> BoxRelation.INSIDE
            else -> BoxRelation.UNKNOWN
        }
        sectionResults[key] = relation
        return relation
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
            val call = requireNotNull(node.call)
            if (length.toLong() + call.length > 16L * 1024 * 1024) {
                throw DiagramBudgetExceeded("Expanded CSG source exceeds 16 MiB")
            }
            append(call)
            if (node.children.isEmpty()) append(";\n") else {
                append("{\n")
                levels.addLast(node.children.iterator())
            }
        }
    }

    private companion object {
        val operators = setOf(
            "cube", "sphere", "cylinder", "polyhedron", "circle", "square", "polygon", "text", "import",
            "union", "difference", "intersection", "hull", "minkowski", "translate", "scale", "rotate",
            "resize", "mirror", "multmatrix", "linear_extrude", "rotate_extrude", "color", "offset",
            "projection", "render", "background", "fill", "surface", "roof",
        )
        val surfaceArguments = setOf("file", "center", "invert", "convexity")
        val importArguments = setOf("file", "width", "height", "center", "id", "dpi", "layer", "origin", "scale", "convexity", "\$fn", "\$fa", "\$fs", "\$fe")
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

/** Geometry assets are addressed by digest and a validated extension. Keep the original IR field for compatibility. */
internal fun readDxfAssets(program: JsonObject): Map<String, ByteArray> {
    val field = program["dxfAssets"] ?: return emptyMap()
    require(field.isJsonObject) { "Expected dxfAssets object" }
    val maxBytes = 16 * 1024 * 1024
    val filename = Regex("[a-f0-9]{64}\\.(dxf|stl|off|svg|3mf|nef3|obj|amf|dat|png|txt|ttf|otf)")
    val digest = MessageDigest.getInstance("SHA-256")
    var remaining = maxBytes
    return field.asJsonObject.entrySet().associate { (name, value) ->
        require(filename.matches(name) && value.isJsonPrimitive && value.asJsonPrimitive.isString) { "Invalid DXF asset" }
        val encoded = value.asString
        require(encoded.isNotEmpty() && encoded.length <= 4 * ((remaining + 2) / 3)) { "DXF assets exceed 16 MiB" }
        val bytes = Base64.getDecoder().decode(encoded)
        require(bytes.isNotEmpty() && bytes.size <= remaining) { "Invalid DXF asset size" }
        val hash = digest.digest(bytes).joinToString("") { "%02x".format(it) }
        require(name.substringBefore('.') == hash) { "Asset content digest mismatch" }
        remaining -= bytes.size
        name to bytes
    }
}

private fun measureGeometry(source: String, contract: String, assets: Map<String, ByteArray>): Boolean {
    val kernel = System.getenv("USVM_OPENSCAD_GEOMETRY_KERNEL")
        ?: unsupportedGeometry("Geometry kernel path is missing")
    val python = System.getenv("USVM_OPENSCAD_PYTHON") ?: if (File.separatorChar == '\\') "python" else "python3"
    val timeout = System.getenv("USVM_OPENSCAD_GEOMETRY_TIMEOUT")?.let {
        it.toLongOrNull()?.takeIf { seconds -> seconds > 0 } ?: unsupportedGeometry("Invalid geometry timeout")
    } ?: 30L
    try {
        val dir = Files.createTempDirectory("usvm-csg-").toFile()
        try {
            assets.forEach { (name, bytes) -> dir.resolve(name).writeBytes(bytes) }
            val model = dir.resolve("model.scad").apply {
                writeText(buildString {
                    assets.keys.filter { it.endsWith(".ttf") || it.endsWith(".otf") }
                        .forEach { appendLine("use <$it>") }
                    append(source)
                })
            }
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
