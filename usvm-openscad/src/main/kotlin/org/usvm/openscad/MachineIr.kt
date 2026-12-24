package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

private val stlAssetKey = Regex("""[0-9a-f]{64}\.stl""")

internal fun validateComputedStlTable(table: JsonObject, assets: JsonObject) {
    // Up to 256 explicitly registered files, each with a relative and a ./ spelling.
    require(table.size() in 1..512) { "Expected 1 to 512 computed STL names" }
    for ((file, target) in table.entrySet()) {
        require('\u0000' !in file && !file.startsWith('/') && importSuffix(file) == "stl") {
            "Expected a relative STL filename"
        }
        require(target.isJsonPrimitive && target.asJsonPrimitive.isString && stlAssetKey.matches(target.asString)) {
            "Invalid computed STL asset key"
        }
        // readDxfAssets checks the digest, decoded bytes and aggregate size once per program.
        val asset = assets[target.asString]
        require(asset != null && asset.isJsonPrimitive && asset.asJsonPrimitive.isString && asset.asString.isNotEmpty()) {
            "Missing embedded STL asset"
        }
    }
}

/** Validate the instruction format separately from execution. An explicit unsupported
 * operation is a well-formed instruction and is diagnosed only if its path is reachable.
 * Return an optional mapping from internal diagram levels to original input indices. */
internal fun validateMachineIr(program: JsonObject, assertionLocations: MutableSet<JsonElement>? = null): IntArray? {
    fun array(value: JsonElement?, path: String): JsonArray {
        require(value != null && value.isJsonArray) { "$path: expected an array" }
        return value.asJsonArray
    }

    fun obj(value: JsonElement?, path: String): JsonObject {
        require(value != null && value.isJsonObject) { "$path: expected an object" }
        return value.asJsonObject
    }

    fun name(value: JsonElement?, path: String): String {
        require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.isNotBlank()) {
            "$path: expected a nonempty name"
        }
        return value.asString
    }

    fun literal(value: JsonElement, path: String) {
        val pending = ArrayDeque<JsonElement>()
        pending.addLast(value)
        while (pending.isNotEmpty()) {
            val next = pending.removeLast()
            when {
                next.isJsonArray -> pending.addAll(next.asJsonArray.asList())
                next.isJsonPrimitive && next.asJsonPrimitive.isNumber ->
                    require(next.asDouble.isFinite()) { "$path: number is outside binary64 range" }
                else -> require(next.isJsonNull || next.isJsonPrimitive) { "$path: invalid OpenSCAD literal" }
            }
        }
    }

    program["nativeProfileId"]?.let {
        require(name(it, "nativeProfileId") == System.getenv("USVM_OPENSCAD_PROFILE_ID")) {
            "IR and runtime OpenSCAD profiles differ"
        }
    }
    program["legacyBindingOrders"]?.let { value ->
        for ((key, raw) in obj(value, "legacyBindingOrders").entrySet()) {
            val labels = key.split(',')
            val order = array(raw, "legacyBindingOrders").map { name(it, "argument") }
            require(labels.all { it.isNotBlank() && !it.startsWith('$') && !it.startsWith('#') } &&
                labels.distinct().size == labels.size && labels.size == order.size && labels.toSet() == order.toSet()) {
                "Expected a permutation of ordinary argument names"
            }
        }
    }
    val inputs = obj(program["inputs"], "inputs")
    for ((key, domain) in inputs.entrySet()) {
        require(key.isNotBlank()) { "Empty input name" }
        val choices = array(domain, "inputs.$key")
        require(!choices.isEmpty) { "inputs.$key: empty domain" }
        choices.forEach { literal(it, "inputs.$key") }
    }
    val ideal = program.has("idealZContract") || program.has("idealCsgContract")
    program["excludedInputs"]?.let { exclusions ->
        require(!program.has("observation") && !ideal) {
            "excludedInputs requires a property query"
        }
        val continuous = program["continuousInputs"]?.let { obj(it, "continuousInputs") }
        array(exclusions, "excludedInputs").forEachIndexed { i, value ->
            val path = "excludedInputs[$i]"
            val point = obj(value, path)
            require(point.keySet() == inputs.keySet()) { "$path: expected all input names" }
            for ((name, coordinate) in point.entrySet()) {
                literal(coordinate, "$path.$name")
                if (continuous?.has(name) == true) {
                    require(coordinate.isJsonPrimitive && coordinate.asJsonPrimitive.isNumber) {
                        "$path.$name: expected a numeric point"
                    }
                }
            }
        }
    }
    program["shareBindings"]?.let {
        require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) { "shareBindings: expected a Boolean" }
    }
    program["hybridGeometry"]?.let {
        require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean &&
            !program.has("continuousInputs") && !program.has("observation")) {
            "hybridGeometry requires a finite property query"
        }
    }
    if (ideal) {
        require(!(program.has("idealZContract") && program.has("idealCsgContract"))) { "Conflicting ideal contracts" }
        require(!program.has("observation") && !program.has("hybridGeometry") &&
            inputs.entrySet().all { (_, domain) -> domain.asJsonArray.size() == 1 }) {
            "Ideal CSG requires a standalone contract and singleton finite inputs"
        }
        if (program.has("continuousInputs") || program.has("idealZContract")) {
            val count = obj(program["continuousInputs"], "continuousInputs").size()
            if (program.has("idealZContract") || program.has("idealSolver")) {
                require(count == 1) { "Ideal Z coverage and external solvers require one real input" }
            } else {
                require(count in 1..2) { "Ideal CSG coverage requires one or two real inputs" }
            }
        }
        program["idealZContract"]?.let(::readIdealZContract)
        program["idealCsgContract"]?.let {
            require(!program.has("trigCheck") && (!program.has("trigMode") || program["trigMode"].asString == "interval")) {
                "idealCsgContract requires interval rotations"
            }
            val contract = readIdealCsgContract(it)
            require(program.has("continuousInputs") || contract.probe != null || contract.kind in setOf("empty", "nonempty")) {
                "Finite ideal CSG requires a 2D or 3D box, empty or nonempty check"
            }
        }
    }
    program["idealDefaultMirror"]?.let {
        require(program.has("idealCsgContract") && it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean &&
            program.has("nativeProfileId") && System.getenv("USVM_OPENSCAD_STANDARD") == "2021.01" &&
            (System.getenv("USVM_OPENSCAD_BACKEND") ?: "CGAL") == "CGAL") {
            "idealDefaultMirror requires an ideal CSG contract and a matching OpenSCAD 2021.01 CGAL profile"
        }
    }
    program["pathSolver"]?.let {
        require(name(it, "pathSolver") in setOf("cvc5", "dreal", "z3") &&
            program.has("continuousInputs") &&
            (!program.has("trigMode") || name(program["trigMode"], "trigMode") == "interval")) {
            "pathSolver requires cvc5, dreal or z3 and continuous inputs in interval mode"
        }
    }
    program["idealSolver"]?.let {
        val option = obj(it, "idealSolver")
        val delta = option["precision"]
        val configured = when (name(option["solver"], "solver")) {
            "dreal" -> option.keySet() == setOf("solver", "precision") && delta.isJsonPrimitive &&
                delta.asJsonPrimitive.isNumber && delta.asDouble.isFinite() && delta.asDouble > 0
            "cvc5", "mathsat", "z3" -> option.keySet() == setOf("solver")
            else -> false
        }
        require(configured && program.has("continuousInputs") && program.has("idealCsgContract") &&
            readIdealCsgContract(program["idealCsgContract"]).probe != null) {
            "Expected a continuous ideal CSG box and cvc5, Z3, MathSAT or dReal with a positive precision"
        }
    }
    for (flag in listOf("idealSolverEarly", "idealSolverTiming")) {
        val enabled = program[flag] ?: continue
        require(enabled.isJsonPrimitive && enabled.asJsonPrimitive.isBoolean && enabled.asBoolean &&
            program.getAsJsonObject("idealSolver")?.get("solver")?.asString in setOf("cvc5", "dreal", "z3")) {
            "$flag requires true and an idealSolver using cvc5, dreal or z3"
        }
    }
    program["idealResolution"]?.let {
        require(program.has("idealCsgContract") && program.has("continuousInputs") &&
            it.isJsonPrimitive && it.asJsonPrimitive.isNumber && it.asDouble.isFinite() && it.asDouble > 0.0) {
            "idealResolution requires continuous idealCsgContract and a positive width"
        }
    }
    program["batchSplits"]?.let {
        require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) { "batchSplits: expected a Boolean" }
        require(!it.asBoolean || program.has("idealZContract")) { "batchSplits requires idealZContract" }
    }
    program["reclaimCallNodes"]?.let {
        require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) { "reclaimCallNodes: expected a Boolean" }
        require(!it.asBoolean || !program.has("continuousInputs")) {
            "reclaimCallNodes requires finite inputs"
        }
    }
    for (flag in listOf("observeEcho", "assertionCoverage")) {
        program[flag]?.let {
            require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) { "$flag: expected a Boolean" }
            require(!it.asBoolean || !program.has("continuousInputs")) { "$flag requires finite inputs" }
        }
    }
    for (flag in listOf("smallBranchFirst", "mergeLiteralIf")) {
        program[flag]?.let {
            require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) { "$flag: expected a Boolean" }
            require(!it.asBoolean || !program.has("continuousInputs") && program["observeEcho"]?.asBoolean != true) {
                "$flag requires finite inputs without echo observation"
            }
        }
    }
    program["pairAxes"]?.let {
        require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) { "pairAxes: expected a Boolean" }
        require(!it.asBoolean || !program.has("continuousInputs")) { "pairAxes requires finite inputs" }
    }
    val pairs = if (program["pairAxes"]?.asBoolean == true && program["observeEcho"]?.asBoolean != true)
        AxisPairs(inputs) else null
    program["radialProbes"]?.let {
        require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) { "radialProbes: expected a Boolean" }
        require(!it.asBoolean || name(program["observation"], "observation") in setOf("track_probes", "suggest_probes")) {
            "radialProbes requires a probe observation"
        }
    }
    program["trackSignedSlots"]?.let {
        require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) { "trackSignedSlots: expected a Boolean" }
        require(!it.asBoolean || name(program["observation"], "observation") == "track_probes") {
            "trackSignedSlots requires probe tracking"
        }
    }
    program["radialAuto"]?.let {
        require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) { "radialAuto: expected a Boolean" }
        require(!it.asBoolean || program["radialProbes"]?.asBoolean == true &&
            listOf("radialScale", "radialWallThickness", "radialPosition").none(program::has)) {
            "radialAuto requires radial probes without manual offsets"
        }
    }
    program["radialPosition"]?.let {
        require(program["radialProbes"]?.asBoolean == true &&
            name(it, "radialPosition") in setOf("lower", "middle", "upper")) { "Invalid radialPosition" }
    }
    for (field in listOf("radialScale", "radialWallThickness")) {
        program[field]?.let {
            require(program["radialProbes"]?.asBoolean == true && it.isJsonPrimitive &&
                it.asJsonPrimitive.isNumber && it.asDouble.isFinite() && it.asDouble > 0.0 &&
                (field != "radialScale" || it.asDouble <= 1.0)) { "Invalid $field for radial probes" }
        }
    }
    program["observation"]?.let {
        if (name(it, "observation") == "track_probes") {
            val varying = inputs.entrySet().map { it.value.asJsonArray }.filter { it.size() > 1 }.singleOrNull()
            require(!program.has("continuousInputs") && varying != null && varying.size() <= 16 &&
                (varying.all { it.isJsonPrimitive && it.asJsonPrimitive.isNumber } &&
                    varying.map { if (it.asDouble == 0.0) 0.0 else it.asDouble }.distinct().size == varying.size() ||
                    varying.all { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean } &&
                    varying.map { it.asBoolean }.distinct().size == varying.size())
            ) { "Probe tracking requires one varying parameter with 2 to 16 distinct numbers or Booleans" }
            return@let
        }
        require(name(it, "observation") in setOf("polyhedron_faces", "csg_complexity", "suggest_probes")) {
            "Unknown machine observation"
        }
        require(!program.has("continuousInputs") && inputs.entrySet().all { (_, values) -> values.asJsonArray.size() == 1 }) {
            "CSG observation requires one finite input configuration"
        }
    }
    program["limits"]?.let { value ->
        for ((key, limit) in obj(value, "limits").entrySet()) {
            if (key == "maxPathChecks" || key == "maxPathMillis") {
                val max = if (key == "maxPathChecks") PathSolverSession.MAX_CHECKS else PathSolverSession.MAX_MILLIS
                require(program.has("pathSolver") && limit.isJsonPrimitive && limit.asJsonPrimitive.isNumber &&
                    limit.asString.toIntOrNull()?.let { it in 0..max } == true) {
                    "limits.$key requires pathSolver and an integer between 0 and $max"
                }
                continue
            }
            require(key in setOf("maxSteps", "maxNodes", "maxCallDepth", "maxGeometryEvaluations", "maxEchoRecords")) { "limits.$key: unknown budget" }
            require(limit.isJsonPrimitive && limit.asJsonPrimitive.isNumber &&
                limit.asString.toIntOrNull()?.let { it > 0 } == true) { "limits.$key: expected a positive integer" }
        }
    }

    val pending = ArrayDeque<Pair<JsonElement, String>>()
    val tailSites = mutableMapOf<String, List<String>>()
    pending.addLast(requireNotNull(program["goal"]) { "Missing goal" } to "goal")
    val expressions = program["expressions"]?.let { array(it, "expressions") } ?: JsonArray()
    expressions.forEachIndexed { i, expr -> pending.addLast(expr to "expressions[$i]") }
    program["functions"]?.let { definitions ->
        for ((key, value) in obj(definitions, "functions").entrySet()) {
            require(key.isNotBlank()) { "Empty function name" }
            val path = "functions.$key"
            val fn = obj(value, path)
            fn["display"]?.let {
                require(it.isJsonPrimitive && it.asJsonPrimitive.isString) { "$path: invalid function display" }
            }
            fn["legacyName"]?.let { name(it, "$path.legacyName") }
            fn["sourceFunction"]?.let {
                require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) { "$path: expected function flag" }
            }
            fn["modernArity"]?.let {
                require(it.isJsonPrimitive && it.asJsonPrimitive.isNumber &&
                    it.asString.toIntOrNull() in 0..array(fn["params"], "$path.params").size()) {
                    "$path: invalid positional arity"
                }
            }
            val names = hashSetOf<String>()
            for ((i, declaration) in array(fn["params"], "$path.params").withIndex()) {
                val p = "$path.params[$i]"
                val pair = array(declaration, p)
                require(pair.size() == 2) { "$p: expected [name, default]" }
                require(names.add(name(pair[0], p)) || fn["allowRepeatedParameters"]?.asBoolean == true) { "$p: repeated formal parameter" }
                if (!pair[1].isJsonNull) pending.addLast(pair[1] to "$p.default")
            }
            pending.addLast(requireNotNull(fn["body"]) { "$path: missing body" } to "$path.body")
        }
    }

    while (pending.isNotEmpty()) {
        val (value, path) = pending.removeLast()
        val node = array(value, path)
        require(!node.isEmpty) { "$path: empty instruction" }
        val tag = name(node[0], path)
        fun arity(min: Int, max: Int = min) {
            require(node.size() - 1 in min..max) { "$path: invalid number of operands for $tag" }
        }
        fun child(i: Int) = pending.addLast(node[i] to "$path[$i]")
        when (tag) {
            "expr_ref" -> {
                arity(1)
                val index = node[1].takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toIntOrNull()
                require(index != null && index in 0 until expressions.size()) { "$path: invalid expression reference" }
            }
            "lit" -> { arity(1); literal(node[1], path) }
            "var" -> { arity(1); name(node[1], path) }
            "dynamic" -> { arity(1); require(name(node[1], path).startsWith('$')) { "$path: expected special variable" } }
            "if" -> { arity(3); for (i in 1..3) child(i) }
            "checked_length" -> {
                arity(2)
                val inner = array(node[2], path)
                require(!program.has("continuousInputs") &&
                    name(obj(node[1], path)["operator"], path) == "len" &&
                    inner.size() >= 2 && name(inner[0], path) == "op" &&
                    name(inner[1], path) in setOf("range_length", "rands_length", "rands_dev_length")) {
                    "$path: expected a finite length observation"
                }
                child(2)
            }
            "checked_op" -> {
                arity(2, 3)
                val op = name(obj(node[1], path)["operator"], path)
                require(!program.has("continuousInputs") &&
                    op in setOf("len", "+", "-", "*", "/", "%", "^", "<", "<=", ">", ">=")) {
                    "$path: expected a checked operator and finite inputs"
                }
                arity(if (op == "len") 2 else 3)
                for (i in 2 until node.size()) child(i)
            }
            "primitive_check" -> {
                arity(2)
                val site = obj(node[1], path)
                require(!program.has("continuousInputs") &&
                    name(site["primitive"], path) in setOf("translate", "cube", "square")) {
                    "$path: expected a supported primitive and finite inputs"
                }
                child(2)
            }
            "assert" -> {
                arity(2, 3)
                child(1)
                child(2)
                if (assertionLocations != null && node.size() == 4 && node[3].isJsonObject) {
                    assertionLocations.add(node[3])
                }
            }
            "at" -> { arity(2); child(2) }
            "order_guard" -> { arity(1); child(1) }
            "binding_guard" -> {
                arity(2)
                for (key in array(node[1], path)) {
                    require(name(key, path).startsWith('$')) { "$path: expected special variable" }
                }
                child(2)
            }
            "unsupported" -> { arity(1, 2); name(node[1], path) }
            "missing_import", "computed_import" -> {
                require(program.has("idealCsgContract")) { "$path: $tag requires ideal CSG" }
                if (tag == "computed_import") {
                    arity(2, 3)
                    child(1)
                    if (node.size() == 4) {
                        require(program.has("nativeProfileId") && System.getenv("USVM_OPENSCAD_STANDARD") == "2021.01" &&
                            (System.getenv("USVM_OPENSCAD_BACKEND") ?: "CGAL") == "CGAL") {
                            "$path: computed STL assets require a matching OpenSCAD 2021.01 CGAL profile"
                        }
                        validateComputedStlTable(obj(node[3], "$path.files"), obj(program["dxfAssets"], "dxfAssets"))
                    }
                } else {
                    arity(2, 3)
                    name(node[1], path)
                    if (node.size() == 4) {
                        val file = name(node[3], path)
                        require('\u0000' !in file && importSuffix(file) in
                            setOf("stl", "svg", "off", "dxf", "3mf", "nef3", "obj", "amf")) {
                            "$path: invalid unavailable import filename"
                        }
                    }
                }
                obj(node[2], "$path.source")
            }
            "cfor" -> {
                arity(3)
                child(1)
                child(2)
                for ((i, update) in array(node[3], "$path.updates").withIndex()) {
                    val pair = array(update, "$path.updates[$i]")
                    require(pair.size() == 2) { "$path.updates[$i]: expected a binding" }
                    name(pair[0], path)
                    pending.addLast(pair[1] to "$path.updates[$i]")
                }
            }
            "for" -> { arity(3); name(node[1], path); child(2); child(3) }
            "vec" -> for (i in 1 until node.size()) child(i)
            "closure" -> { arity(1); name(node[1], path) }
            "call", "invoke", "let", "file", "echo", "legacy_tail", "legacy_frame" -> {
                when (tag) {
                    "legacy_tail" -> arity(5)
                    "echo" -> arity(3)
                    "invoke" -> arity(2, 3)
                    else -> arity(2)
                }
                val isCall = tag != "let" && tag != "file" && tag != "legacy_frame"
                when (tag) {
                    "call" -> name(node[1], path)
                    "invoke" -> {
                        child(1)
                        if (node.size() == 4) name(node[3], path)
                    }
                    "legacy_tail" -> {
                        name(node[1], path)
                        child(3)
                        require(node[4].isJsonPrimitive && node[4].asJsonPrimitive.isNumber &&
                            node[4].asString.toIntOrNull() in 0..array(node[2], path).size()) {
                            "$path: invalid number of cached defaults"
                        }
                    }
                    "echo" -> {
                        require(program["observeEcho"]?.asBoolean == true) { "$path: echo requires observeEcho" }
                        obj(node[1], "$path.source")
                        child(3)
                    }
                    else -> child(2)
                }
                val entries = array(node[if (isCall) 2 else 1], path)
                for ((i, entry) in entries.withIndex()) {
                    val pair = array(entry, "$path.$tag[$i]")
                    require(pair.size() == 2) { "$path.$tag[$i]: expected a name and expression" }
                    if (!isCall || tag == "legacy_tail" || !pair[0].isJsonNull) name(pair[0], path)
                    pending.addLast(pair[1] to "$path.$tag[$i]")
                }
                if (tag == "legacy_tail") {
                    val key = name(node[5], path)
                    val defaults = entries.take(node[4].asInt).map { it.asJsonArray[0].asString }
                    require(tailSites.getOrPut(key) { defaults } == defaults) { "$path: inconsistent tail defaults" }
                }
            }
            "op" -> {
                arity(1, Int.MAX_VALUE)
                val op = name(node[1], path)
                require(op != "geom_check" || !ideal) {
                    "Ideal CSG cannot perform nested geometry checks"
                }
                val operands = node.size() - 2
                val counts = when (op) {
                    "!", "len", "range_length", "ord", "is_undef", "is_num", "is_string", "is_bool", "is_list", "abs", "floor",
                    "ceil", "round", "sqrt", "ln", "exp", "sin", "cos", "tan", "asin", "acos", "atan",
                    "is_function", "norm", "sign", "flatten1", "version_num", "~", "is_object", "each",
                    "parent_selector" -> 1..1
                    "==", "!=", "<", "<=", ">", ">=", "&&", "||", "*", "/", "%", "^", "pow",
                    "atan2", "cross", "lookup", "index", "member", "swizzle", "translate_point", "geom_root", "geom_check",
                    "&", "|", "<<", ">>", "has_key" -> 2..2
                    "textmetrics", "fontmetrics", "dxf_dim", "dxf_cross" -> 2..2
                    "geom_node" -> if (program["observation"]?.asString == "track_probes") 4..5 else 4..4
                    "fragments" -> 4..5
                    "object" -> {
                        require(operands % 2 == 0) { "$path: expected object label/value pairs" }
                        for (i in 2 until node.size() step 2) {
                            val label = array(node[i], "$path[$i]")
                            require(label.size() == 2 && name(label[0], path) == "lit" &&
                                (label[1].isJsonNull || label[1].isJsonPrimitive && label[1].asJsonPrimitive.isString)) {
                                "$path: expected literal string or null object label"
                            }
                        }
                        0..Int.MAX_VALUE
                    }
                    "+", "-", "log" -> 1..2
                    "range" -> 2..3
                    "search" -> 2..4
                    "rands", "rands_dev", "rands_length", "rands_dev_length" -> 3..4
                    "chr", "concat", "str" -> 0..Int.MAX_VALUE
                    "min", "max" -> 1..Int.MAX_VALUE
                    else -> 0..Int.MAX_VALUE
                }
                require(operands in counts) { "$path: $op does not take $operands operands" }
                if (operands == 2) pairs?.consider(node[2], node[3])
                for (i in 2 until node.size()) child(i)
            }
            else -> throw IllegalArgumentException("$path: unknown IR instruction $tag")
        }
    }
    return pairs?.order()
}

/** Greedy, disjoint pairs. A shadowed name may suggest a poor ordering, but it
 * cannot change a binding. Never expand calls or follow shared expression refs. */
private class AxisPairs(private val inputs: JsonObject) {
    private val indices = inputs.keySet().withIndex().associate { it.value to it.index }
    private val partner = IntArray(inputs.size()) { -1 }

    private fun input(expr: JsonElement): Int? {
        val node = expr as? JsonArray ?: return null
        if (node.size() != 2 || !node[0].isJsonPrimitive || node[0].asString != "var" ||
            !node[1].isJsonPrimitive) return null
        val name = node[1].asString
        val i = indices[name] ?: return null
        return i.takeIf { partner[it] < 0 && inputs[name].asJsonArray.size() > 1 }
    }

    fun consider(left: JsonElement, right: JsonElement) {
        val a = input(left) ?: return
        val b = input(right) ?: return
        if (a == b) return
        partner[a] = b
        partner[b] = a
    }

    fun order(): IntArray? {
        val order = IntArray(partner.size)
        var next = 0
        for ((i, other) in partner.withIndex()) {
            if (other in 0 until i) continue
            order[next++] = i
            if (other > i) order[next++] = other
        }
        return order.takeUnless { it.indices.all { index -> it[index] == index } }
    }
}
