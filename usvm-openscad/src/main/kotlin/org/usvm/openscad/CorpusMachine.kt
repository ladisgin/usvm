package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.toPersistentHashMap
import org.usvm.approximation.SmtLibTrigOracle
import org.usvm.approximation.SolverCheckedRealTheory
import org.usvm.approximation.TaylorRealTheory
import org.usvm.approximation.TrigSolver
import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import org.usvm.approximation.RealTheoryBackend
import org.usvm.StepResult
import org.usvm.UInterpreter
import org.usvm.runSymbolicMachine
import org.usvm.statistics.UMachineObserver
import org.usvm.stopstrategies.StopStrategy
import org.usvm.ps.DfsPathSelector
import java.math.BigInteger
import java.util.IdentityHashMap

/** Keep computed and literal imports distinct even when their embedded bytes coincide. */
internal data class ComputedStl(val file: String)

internal fun resolveComputedImport(value: Any?, source: JsonObject, files: JsonObject?): Any {
    val file = value as? String
    if (file.isNullOrBlank() || '\u0000' in file) unsupportedGeometry("Expected an import filename")
    // Only a spelling registered for this translation unit may select an embedded STL.
    // Never resolve paths on the host or treat a computed name as an asset key.
    files?.get(file)?.let { return ComputedStl(it.asString) }
    val asset = MissingImport("Computed import asset was not loaded: $file", source, file)
    // Unsupported formats are errors even under % or outside !.
    if (asset.dimension == null) unsupportedGeometry("Unsupported computed import format")
    return asset
}

/** Execute the finite choices with decision diagrams. Optional continuous inputs place
 * interval enclosures in the leaves and adaptively subdivide the real input box. */
object CorpusMachine {
    fun analyze(program: JsonObject): JsonObject {
        val mode = program["trigMode"]?.text()
        require(mode == null || program.has("continuousInputs")) { "trigMode requires continuousInputs" }
        require(!program.has("taylorTerms") || mode == "taylor") { "taylorTerms requires trigMode taylor" }
        val base = when (mode) {
            null, "interval" -> IntervalRealTheory
            "taylor" -> {
                val terms = program["taylorTerms"]?.let {
                    require(it.isJsonPrimitive && it.asJsonPrimitive.isNumber) { "Expected integer taylorTerms" }
                    requireNotNull(it.asString.toIntOrNull()) { "Expected integer taylorTerms" }
                } ?: TaylorRealTheory.DEFAULT_TERMS
                TaylorRealTheory(terms)
            }
            else -> throw IllegalArgumentException("Unknown trigMode: $mode")
        }
        val result = if (program.has("trigCheck")) analyzeWithSolver(program, base) else analyzeWithBackend(program, base)
        if (base is TaylorRealTheory) result.addProperty("taylorTerms", base.terms)
        return result
    }

    private fun analyzeWithSolver(program: JsonObject, base: RealTheoryBackend): JsonObject {
        val selection = program["trigCheck"]
        require(program.has("continuousInputs") && selection.isJsonPrimitive && selection.asJsonPrimitive.isString) {
            "trigCheck requires continuousInputs and a solver name"
        }
        val reasons = JsonObject()
        fun recordUnknown(reason: String) {
            reasons.addProperty(reason, (reasons[reason]?.asLong ?: 0L) + 1)
        }
        val oracle = when (selection.asString) {
            "mathsat" -> MathSatTrigOracle(onUnknown = ::recordUnknown)
            "cvc5", "z3" -> RealTrigOracle(selection.asString, onUnknown = ::recordUnknown)
            "dreal" -> SmtLibTrigOracle(TrigSolver.DREAL, System.getenv("USVM_DREAL") ?: "dreal", timeoutMillis = 5000)
            else -> throw IllegalArgumentException("Unknown trigCheck solver")
        }
        val answers = JsonObject()
        val backend = SolverCheckedRealTheory(base = base, oracle = { query ->
            oracle.check(query).also { answer ->
                answers.addProperty(answer.name, (answers[answer.name]?.asLong ?: 0L) + 1)
            }
        })
        return analyzeWithBackend(program, backend).apply {
            add("theoryAnswers", answers)
            if (reasons.size() != 0) add("theoryUnknownReasons", reasons)
        }
    }

    fun analyze(program: JsonObject, backend: RealTheoryBackend): JsonObject {
        require(listOf("trigCheck", "trigMode", "taylorTerms").none(program::has)) {
            "Choose either an injected backend or IR trigonometry settings"
        }
        return analyzeWithBackend(program, backend)
    }

    private fun analyzeWithBackend(program: JsonObject, backend: RealTheoryBackend): JsonObject {
        val enabled = program["assertionCoverage"]?.takeIf { it.isJsonPrimitive }?.asBoolean == true
        val coverage = if (enabled) AssertionCoverage() else null
        val axisOrder = validateMachineIr(program, coverage?.locations)
        require(!program.has("intervalMaxBoxes") || program.has("continuousInputs")) {
            "intervalMaxBoxes requires continuousInputs"
        }
        require(!program.has("intervalTraceLimit") || program.has("continuousInputs")) {
            "intervalTraceLimit requires continuousInputs"
        }
        if (!program.has("continuousInputs")) return Executor(program, axisOrder = axisOrder, coverage = coverage).run()
        val session = program["pathSolver"]?.let { PathSolverSession(it.asString, program.getAsJsonObject("limits")) }
        return analyzeIntervals(program) { values, intervalEvaluation, steps, geometry ->
            val executor = Executor(program, values, if (intervalEvaluation) backend else null, steps, geometry,
                numericPath = if (intervalEvaluation) session?.let { NumericPath(it) } else null)
            val report = executor.run()
            IntervalRun(report, executor.candidateBounds, executor.solverGuardCut)
        }.apply {
            if (session != null) add("pathSolver", session.report())
        }
    }
}

private fun JsonElement.text(): String {
    require(isJsonPrimitive && asJsonPrimitive.isString) { "Expected an IR string, got $this" }
    return asString
}

private fun literal(value: JsonElement): Any? = when {
    value.isJsonNull -> null
    value.isJsonArray -> value.asJsonArray.map(::literal)
    value.isJsonPrimitive && value.asJsonPrimitive.isBoolean -> value.asBoolean
    value.isJsonPrimitive && value.asJsonPrimitive.isNumber -> value.asDouble.also {
        require(it.isFinite()) { "Input number is outside binary64 range" }
    }
    else -> value.text()
}

private typealias SymbolicValue = Int
private typealias Environment = Map<String, SymbolicValue>

// Ordinary let/for bindings typically live for just one expression. Share the
// immutable parent and bound the lookup chain even in long sequential loops.
private class LocalBinding(
    val parent: Environment, val name: String, val value: SymbolicValue,
) : AbstractMap<String, SymbolicValue>() {
    val depth: Int = 1 + ((parent as? LocalBinding)?.depth ?: 0)

    override fun get(key: String): SymbolicValue? = if (key == name) value else parent[key]
    override fun containsKey(key: String): Boolean = get(key) != null
    override val entries: Set<Map.Entry<String, SymbolicValue>> get() = copyBindings().entries
}

private fun Environment.copyBindings(): MutableMap<String, SymbolicValue> =
    if (this is LocalBinding) parent.copyBindings().apply { put(name, value) } else LinkedHashMap(this)

// Overlay a caller's dynamic bindings oldest first, without flattening its
// lexical bindings. Repeated names have the same last-write semantics as put.
private fun Environment.copySpecialsTo(target: MutableMap<String, SymbolicValue>) {
    if (this is LocalBinding) {
        parent.copySpecialsTo(target)
        if (name.startsWith('$')) target[name] = value
    } else {
        for ((key, value) in this) if (key.startsWith('$')) target[key] = value
    }
}

// No mutable builder escapes a binding operation: forks, saved callers and
// closures may all keep the previous environment alive.
private inline fun Environment.extend(bind: MutableMap<String, SymbolicValue>.() -> Unit): Environment =
    if (this is PersistentMap) mutate(bind) else copyBindings().apply(bind)

private fun Environment.bind(name: String, value: SymbolicValue): Environment = when {
    this is PersistentMap -> put(name, value)
    this is LocalBinding && depth >= 8 -> copyBindings().apply { put(name, value) }
    else -> LocalBinding(this, name, value)
}

// OpenSCAD compares closures by identity, including a method's bound receiver.
internal class FunctionValue(
    val key: String,
    val captured: Map<String, Int>,
    val acceptsReceiver: Boolean = false,
    val receiver: ScadObject? = null,
    val display: String? = null,
)
// A lexical slot has a stable identity across later assignments and closure returns.
// Each execution path owns the mapping from these handles to its current values.
private class FileCell
private typealias Action = (MachineState) -> Unit

private data class TailFrame(
    val mark: Int,
    val lookup: String?,
    val body: JsonElement,
    val lexical: Environment,
    val source: JsonElement?,
    val specialBindings: Set<String> = emptySet(),
    val cells: Map<String, SymbolicValue> = emptyMap(),
    val repetitions: Int = 0,
)

/** Active only during evaluation of one actual, including transitive calls.
 * Reading the previous value of this argument's own name is unambiguous.
 * Nested calls must also respect the suspended caller's restrictions. */
private class BindingGuard(val names: Set<String>, val parent: BindingGuard?) {
    fun blocks(name: String): Boolean {
        var guard: BindingGuard? = this
        while (guard != null) {
            if (name in guard.names) return true
            guard = guard.parent
        }
        return false
    }
}

/** Values and pending actions are immutable across forks. Each fork owns its stacks and refers to a distinct symbolic path condition. */
private class MachineState(
    var path: Int,
    var env: Environment,
    val todo: ArrayDeque<Action> = ArrayDeque(),
    val stack: ArrayDeque<SymbolicValue> = ArrayDeque(),
    var depth: Int = 0,
    var source: JsonElement? = null,
    var orderFacts: OrderFacts = OrderFacts(),
    var fileValues: PersistentMap<Int, SymbolicValue> = persistentHashMapOf(),
    var tailDefaults: Map<String, List<SymbolicValue>>? = null,
    var bindingGuard: BindingGuard? = null,
    var randomPosition: SymbolicValue? = null,
) {
    fun fork(mask: Int) = MachineState(
        mask, env, ArrayDeque(todo), ArrayDeque(stack), depth, source, orderFacts, fileValues,
        tailDefaults, bindingGuard, randomPosition,
    )
    fun writeCell(slot: Int, value: SymbolicValue) {
        fileValues = fileValues.put(slot, value)
    }

    fun pop(): SymbolicValue = stack.removeLast()
    fun pop(count: Int): List<SymbolicValue> = List(count) { pop() }.asReversed()
}

/** Local to one execution on a single, fixed input. Binding identities
 * include the entire module stack, specials, globals and child arguments.
 * The file store is persistent. A change invalidates all earlier entries. */
private class ModuleCache {
    data class Key(val name: String, val depth: Int, val bindings: Map<String, Any>)
    class Start(val key: Key, val steps: Int, val effects: Long, val files: Any)

    private var files: Any? = null
    private val entries = mutableMapOf<Key, List<*>>()
    private var effects = 0L
    var hits = 0
        private set

    fun effect() { effects++ }

    fun start(name: String, s: MachineState, steps: Int, diagrams: DecisionDiagrams): Start? {
        if (s.bindingGuard != null || s.tailDefaults != null || s.randomPosition != null || s.env.size > 256) return null
        if (files !== s.fileValues) {
            entries.clear()
            files = s.fileValues
        }
        val key = Key(name, s.depth, s.env.mapValues { diagrams.leafIdentity(it.value) })
        return Start(key, steps, effects, s.fileValues)
    }

    fun lookup(start: Start): List<*>? = entries[start.key]?.also { hits++ }

    fun finish(start: Start, s: MachineState, steps: Int, diagrams: DecisionDiagrams, geometry: GeometryExecution) {
        if (steps - start.steps < 100_000 || entries.size >= 128 || start.effects != effects ||
            start.files !== s.fileValues || s.tailDefaults != null || s.randomPosition != null) return
        val result = diagrams.evaluate(s.stack.last(), IntArray(0))
        entries[start.key] = geometry.reusableShapes(result) ?: return
    }
}

/** Reversed immutable prefix of a comprehension, shared when paths fork. */
private class Item(val previous: Item?, val value: Any?) {
    fun collect(): List<Any?> {
        val result = mutableListOf<Any?>()
        var item: Item? = this
        while (item != null) {
            result.add(item.value)
            item = item.previous
        }
        result.reverse()
        return result
    }
}

private data class InputAxis(val name: String, val choices: JsonArray)
private data class Outcome(val status: String, val reason: String, val source: JsonElement?, val model: IntArray?)

/** One path union per reached source location. Repeated calls and loop iterations
 * may reach the same assertion with partially overlapping sets of inputs.
 */
private class AssertionCoverage {
    // A conservative watermark also covers newly interned unions of old paths.
    var highestGuard = -1
        private set

    // Populated during the existing IR validation walk, including unvisited branches.
    val locations = linkedSetOf<JsonElement>()
    private val anonymous = IdentityHashMap<JsonArray, Any>()
    private val reached = linkedMapOf<Any, SymbolicValue>()

    fun record(node: JsonArray, path: SymbolicValue, diagrams: DecisionDiagrams) {
        // Structural equality would merge distinct, textually identical IR nodes
        // when the frontend supplies no location.
        val key = node.getOrNull(3)?.takeUnless { it.isJsonNull } ?: anonymous.getOrPut(node) { Any() }
        val previous = reached[key]
        val guard = if (previous == null) path else diagrams.or(previous, path)
        reached[key] = guard
        highestGuard = maxOf(highestGuard, guard)
    }

    fun report(diagrams: DecisionDiagrams, totalModels: BigInteger, complete: Boolean) = JsonObject().apply {
        addProperty("complete", complete)
        addProperty("totalModels", totalModels)
        add("sites", JsonArray().apply {
            fun site(key: Any, models: BigInteger) = JsonObject().apply {
                add("source", key as? JsonElement ?: JsonNull.INSTANCE)
                addProperty("reachedModels", models)
            }
            for ((key, path) in reached) add(site(key, diagrams.cardinality(path)))
            // Preserve the first-visit order. Zero needs no extra guard or diagram node,
            // even when setup exhausted the node budget before the first assertion.
            for (source in locations) if (source !in reached) add(site(source, BigInteger.ZERO))
        })
    }
}

private class Executor(
    private val program: JsonObject,
    private val overrides: Map<String, Any> = emptyMap(),
    private val intervalBackend: RealTheoryBackend? = null,
    stepBudget: Int? = null,
    sharedGeometry: GeometryExecution? = null,
    private val axisOrder: IntArray? = null,
    private val coverage: AssertionCoverage? = null,
    private val numericPath: NumericPath? = null,
) : UInterpreter<MachineState>() {
    private val limits = program.getAsJsonObject("limits") ?: JsonObject()
    private fun limit(key: String, default: Int): Int {
        val value = limits[key] ?: return default
        return value.asString.toIntOrNull()?.takeIf { it > 0 }
            ?: throw IllegalArgumentException("Expected a positive integer for limits.$key")
    }
    private val reclaimCalls = program["reclaimCallNodes"]?.asBoolean == true
    private val legacy = (System.getenv("USVM_OPENSCAD_STANDARD") ?: "2021.01") == "2021.01"
    private val smallBranchFirst = program["smallBranchFirst"]?.asBoolean == true
    private val mergeLiteralIf = program["mergeLiteralIf"]?.asBoolean == true
    private val maxNodes = limit("maxNodes", 150_000)
    private val maxSteps = stepBudget ?: limit("maxSteps", 1_000_000)
    private val maxCallDepth = limit("maxCallDepth", 128)
    private val radialProbes = program["radialProbes"]?.asBoolean == true
    private val geometry = sharedGeometry ?: GeometryExecution(
        maxNodes, limit("maxGeometryEvaluations", 512), readDxfAssets(program),
        hybrid = program.has("hybridGeometry"), radialProbes = radialProbes,
        trackSignedSlots = program["trackSignedSlots"]?.asBoolean == true,
        offsets = RadialOffsets(
            scale = program["radialScale"]?.asDouble ?: 1.0,
            wallThickness = program["radialWallThickness"]?.asDouble,
            position = program["radialPosition"]?.asString ?: "middle",
            auto = program["radialAuto"]?.asBoolean == true,
        ),
    )
    private val expressions = program.getAsJsonArray("expressions") ?: JsonArray()
    private val functions = program.getAsJsonObject("functions") ?: JsonObject()
    private val axes = requireNotNull(program.getAsJsonObject("inputs")) { "Missing inputs" }.entrySet().map { (name, values) ->
        require(values.isJsonArray && !values.asJsonArray.isEmpty) { "Expected nonempty choices for $name" }
        InputAxis(name, values.asJsonArray)
    }
    private val echoEvents = if (program["observeEcho"]?.asBoolean == true) JsonArray() else null
    private val maxEchoRecords = limit("maxEchoRecords", 10_000)
    private lateinit var globals: Environment
    private lateinit var diagrams: DecisionDiagrams
    private var steps = 0
    private var forks = 0
    private var assertionChecks = 0
    private var operandChecks = 0
    private var primitiveChecks = 0
    private var completed = BigInteger.ZERO
    private var depthReached = 0
    private var incomplete: Outcome? = null
    private var observedGeometry: JsonObject? = null
    private val tracking = if (program["observation"]?.asString == "track_probes") {
        val index = axes.indexOfFirst { it.choices.size() > 1 }
        ProbeTracking(index, axes[index].name, axes[index].choices, program["trackSignedSlots"]?.asBoolean == true)
    } else null
    private val idealContract = program["idealZContract"]?.let(::readIdealZContract)
    private val spatialContract = program["idealCsgContract"]?.let(::readIdealCsgContract)
    private val finiteIdeal = spatialContract != null && !program.has("continuousInputs")
    private val modules = if (finiteIdeal && legacy && reclaimCalls && axes.isEmpty() && echoEvents == null)
        ModuleCache() else null
    private var idealObservation: JsonObject? = null
    private var idealPathSplit: IntervalSplitHint? = null
    var solverGuardCut: IntervalSplitHint? = null
        private set
    private var candidate: Outcome? = null
    private var needsGeometryReplay = false
    private var sawOuterBoundsMiss = false
    private var alternative: MachineState? = null
    private val continued = StepResult<MachineState>(emptySequence(), true)
    private var refinementSource: JsonElement? = null
    var candidateBounds: Map<String, RealInterval> = emptyMap()
        private set

    private fun JsonObject.addSplit(hint: IntervalSplitHint?) {
        if (hint == null) return
        add("intervalSplit", JsonObject().apply {
            addProperty("input", hint.input)
            addProperty("leftUpper", hint.leftUpper)
            if (hint.additionalLeftUppers.isNotEmpty()) add("additionalLeftUppers", JsonArray().apply {
                hint.additionalLeftUppers.forEach { add(it) }
            })
        })
    }

    fun run(): JsonObject = try {
        diagrams = DecisionDiagrams(axes.map { it.choices.size() }, maxNodes, axisOrder)
        explore()
    } catch (e: IntervalRefinement) {
        val status = if (finiteIdeal) "inconclusive" else "refine"
        report(Outcome(status, e.message ?: "Undecided interval condition", refinementSource, null)).apply {
            // A nested expression can request refinement before the path
            // returns. Prefer its own hint, then the earlier branch boundary.
            addSplit(e.split ?: idealPathSplit)
        }
    } catch (e: DiagramBudgetExceeded) {
        report(Outcome("budget_exhausted", e.message ?: "Decision diagram budget exceeded", null, null))
    }

    private fun explore(): JsonObject {
        val bindings = mutableMapOf<String, SymbolicValue>()
        for ((axis, input) in axes.withIndex()) {
            val value = overrides[input.name]
            bindings[input.name] = if (value == null) {
                diagrams.variable(axis, input.choices.map(::literal))
            } else diagrams.constant(value)
        }
        globals = if (program["shareBindings"]?.asBoolean == true) bindings.toPersistentHashMap() else bindings
        val goal = requireNotNull(program["goal"]) { "Missing goal" }
        var path = diagrams.constant(true)
        // A rejected real point does not exclude any enclosing interval.
        // At a concrete probe, the real coordinates are singleton variables.
        if (intervalBackend == null && program.has("excludedInputs")) {
            val variables = axes.map { bindings.getValue(it.name) }
            for (point in program.getAsJsonArray("excludedInputs")) {
                val tuple = axes.map { literal(point.asJsonObject[it.name]) }
                path = diagrams.and(path, diagrams.outsideTuple(variables, tuple))
                if (path == diagrams.constant(false)) {
                    return report(Outcome("no_violation", "No remaining input models", null, null))
                }
            }
        }
        var spatialSplit: IntervalSplitHint? = null
        val initial = MachineState(path, globals, orderFacts = OrderFacts(numericPath = numericPath))
        initial.todo.addLast { state ->
            val result = state.pop()
            if (idealContract != null || spatialContract != null) {
                // The ideal observation describes a single returned CSG tree. Do not
                // promote an observation from one path to a claim about a whole box.
                if (forks != 0) throw IntervalRefinement("Ideal CSG requires a single execution path per box")
                try {
                    val tree = diagrams.evaluate(result, IntArray(axes.size))
                    idealObservation = if (spatialContract != null) {
                        geometry.idealSpatial(tree, spatialContract, program.has("idealDefaultMirror")) {
                            spatialSplit = it
                        }
                    } else geometry.idealHeight(tree, requireNotNull(idealContract))
                    completed++
                } catch (e: ActiveMissingImport) {
                    state.source = e.asset.source
                    stop(state, e.asset.reason)
                } catch (e: UnsupportedOperationException) {
                    stop(state, e.message ?: "Unsupported ideal CSG tree")
                }
                return@addLast
            }
            if (tracking != null) {
                // A fork may cover only some choices. Evaluate the result only where
                // its path guard holds, and assemble the report in declaration order.
                try {
                    val input = IntArray(axes.size)
                    for (choice in 0 until tracking.choices.size()) {
                        input[tracking.axis] = choice
                        if (diagrams.evaluate(state.path, input) == true) {
                            tracking.record(choice, diagrams.evaluate(result, input), geometry)
                            completed++
                        }
                    }
                } catch (e: UnsupportedOperationException) {
                    stop(state, e.message ?: "Unsupported tracking observation")
                }
                return@addLast
            }
            if (program.has("observation")) {
                try {
                    val tree = diagrams.evaluate(result, IntArray(axes.size))
                    observedGeometry = when (program["observation"].asString) {
                        "csg_complexity" -> geometry.complexity(tree)
                        "suggest_probes" -> geometry.suggestProbes(tree)
                        else -> geometry.polyhedronFaces(tree)
                    }
                    completed++
                } catch (e: UnsupportedOperationException) {
                    stop(state, e.message ?: "Unsupported CSG observation")
                }
                return@addLast
            }
            val predicate = if (sawOuterBoundsMiss) lift(state, listOf(result)) { (value) ->
                if (value === OuterBoundsMiss) false else value
            } else result
            val falseModel = firstFalse(state, predicate)
            if (falseModel != null) {
                needsGeometryReplay = diagrams.evaluate(result, falseModel) === OuterBoundsMiss
                val at = goal.asJsonArray
                val source = program["source"] ?: when (at[0].text()) {
                    "at" -> at[1]
                    "call" -> functions[at[1].text()]?.asJsonObject?.get("source")
                    else -> null
                }
                candidate = Outcome("candidate", "postcondition", source, falseModel)
            } else completed += diagrams.cardinality(state.path)
        }
        // A proposed geometry witness can only be consumed as the result of this
        // concrete probe. Bindings, operands and nested Boolean tests use ordinary evaluation.
        val concreteProbe = overrides.isNotEmpty() && intervalBackend == null && !program.has("observation")
        initial.todo.addLast(eval(goal, terminal = concreteProbe))
        val selector = DfsPathSelector<MachineState>()
        selector.add(listOf(initial))
        runSymbolicMachine(
            interpreter = this,
            pathSelector = selector,
            observer = object : UMachineObserver<MachineState> {},
            isStateTerminated = { it.todo.isEmpty() },
            isStateSatisfiable = { it.path != diagrams.constant(false) },
            stopStrategy = StopStrategy { candidate != null || steps >= maxSteps },
        )
        val outcome = candidate ?: if (!selector.isEmpty()) {
            Outcome("budget_exhausted", "Instruction budget exceeded", selector.peek().source, null)
        } else incomplete ?: Outcome("no_violation", if (program.has("excludedInputs"))
            "All remaining input models satisfy the goal" else "All input models satisfy the goal", null, null)
        if (finiteIdeal) return finiteIdealReport(outcome)
        if (idealObservation != null && outcome.status == "no_violation") {
            val property = if (spatialContract != null) "geometry" else "height"
            return report(Outcome("ideal_observed", "Evaluated ideal CSG $property on the entire box", null, null)).apply {
                add(if (spatialContract != null) "idealCsg" else "idealCsgZ", idealObservation)
                if (idealObservation?.get("relation")?.asString == "undetermined") addSplit(spatialSplit)
            }
        }
        if (tracking != null && outcome.status == "no_violation") {
            val observations = tracking.report()
                ?: return report(Outcome("unsupported", "Incomplete probe tracking domain", null, null))
            val message = if (radialProbes) "Tracked cylinder walls on the finite domain"
                else "Tracked cutter ends on the finite domain"
            return report(Outcome("observed", message, null, null)).apply {
                add("probeTracking", observations)
            }
        }
        if (observedGeometry != null && outcome.status == "no_violation") {
            val (field, message) = when (program["observation"].asString) {
                "csg_complexity" -> "csgComplexity" to "Counted formal CSG products"
                "suggest_probes" -> "probeSuggestions" to if (radialProbes) "Inspected cylinder walls in the selected CSG tree"
                    else "Inspected cutter ends in the selected CSG tree"
                else -> "polyhedron" to "Inspected polyhedron arguments"
            }
            return report(Outcome("observed", message, null, null)).apply { add(field, observedGeometry) }
        }
        return report(outcome)
    }

    // The IR validator permits exactly one configuration. A failed assertion
    // interrupts CSG construction and must not trigger a native witness replay.
    private fun finiteIdealReport(outcome: Outcome): JsonObject {
        if (outcome.status == "budget_exhausted") return report(outcome)
        if (outcome.status != "no_violation") return report(outcome.copy(status = "inconclusive"))
        val observation = idealObservation
            ?: return report(Outcome("inconclusive", "Missing ideal CSG observation", null, null))
        val status = when (observation["relation"].asString) {
            "satisfied" -> "ideal_satisfied"
            "violated" -> "ideal_violated"
            else -> "inconclusive"
        }
        return report(Outcome(status, "Evaluated ideal CSG on one input configuration", null, null)).apply {
            add("idealCsg", observation)
        }
    }

    override fun step(state: MachineState): StepResult<MachineState> {
        steps++
        alternative = null
        try {
            state.todo.removeLast().invoke(state)
        } catch (e: IntervalRefinement) {
            refinementSource = state.source
            if (intervalBackend != null) {
                val bounds = state.orderFacts.probeBounds(e.upperEndpoints)
                candidateBounds = e.probe?.let { (axis, x) ->
                    bounds + (axis.name to RealInterval(x, x))
                } ?: bounds
            }
            throw e
        }
        val alive = state.path != diagrams.constant(false)
        if (alive && alternative == null) return continued
        return StepResult(listOfNotNull(alternative).asSequence(), alive)
    }

    private fun report(outcome: Outcome) = JsonObject().apply {
        if (finiteIdeal) geometry.reportIdealWarnings(this, program.has("idealDefaultMirror"))
        addProperty("status", outcome.status)
        addProperty("reason", outcome.reason)
        outcome.source?.let { add("source", it) }
        if (needsGeometryReplay) addProperty("candidateBasis", "outer_geometry_bounds")
        outcome.model?.let { model ->
            add("inputs", JsonObject().apply {
                for ((i, axis) in axes.withIndex()) {
                    val input = overrides[axis.name]
                    if (input is Double) addProperty(axis.name, input)
                    else if (input == null) add(axis.name, axis.choices[model[i]])
                }
            })
        }
        echoEvents?.let { add("echoEvents", it) }
        val totalModels = axes.fold(BigInteger.ONE) { n, axis -> n * axis.choices.size().toBigInteger() }
        coverage?.let {
            // A counterexample stops the traversal even if some other paths have completed.
            val complete = outcome.status in setOf("no_violation", "observed", "ideal_satisfied", "ideal_violated") &&
                program.getAsJsonArray("excludedInputs").let { it == null || it.isEmpty }
            add("assertionCoverage", it.report(diagrams, totalModels, complete))
        }
        add("metrics", JsonObject().apply {
            addProperty("geometryNodes", geometry.nodeCount)
            addProperty("geometryEvaluations", geometry.evaluations)
            addProperty("geometryCacheHits", geometry.cacheHits)
            modules?.hits?.takeIf { it > 0 }?.let { addProperty("reusedModuleCalls", it) }
            if (program.has("hybridGeometry")) {
                addProperty("analyticalDecisions", geometry.analyticalDecisions)
                addProperty("geometryFallbacks", geometry.geometryFallbacks)
            }
            addProperty("steps", steps)
            addProperty("forks", forks)
            addProperty("assertionChecks", assertionChecks)
            if (operandChecks > 0) addProperty("operandChecks", operandChecks)
            if (primitiveChecks > 0) addProperty("primitiveChecks", primitiveChecks)
            addProperty("completedModels", completed)
            addProperty("domainModels", totalModels)
            addProperty("diagramNodes", if (::diagrams.isInitialized) diagrams.nodeCount else 0)
            if (reclaimCalls && ::diagrams.isInitialized) {
                addProperty("reclaimedNodes", diagrams.reclaimedNodes)
                addProperty("peakDiagramNodes", diagrams.peakNodeCount)
            }
            addProperty("maxCallDepth", depthReached)
        })
    }

    private fun stop(state: MachineState, reason: String, status: String = "unsupported") {
        if (incomplete == null) incomplete = Outcome(status, reason, state.source, null)
        state.path = diagrams.constant(false)
    }

    private data class UnsupportedLeaf(val reason: String)

    /** Lift a primitive across only the feasible diagram leaves. A failed primitive
     * removes exactly its part of the current path. Other models continue normally. */
    private fun lift(state: MachineState, args: List<SymbolicValue>, op: (List<Any?>) -> Any?): SymbolicValue {
        var hadFailure = false
        val result = diagrams.lift(state.path, args) { leaves ->
            try {
                op(leaves)
            } catch (e: UnsupportedOperationException) {
                hadFailure = true
                UnsupportedLeaf(e.message ?: "Unsupported primitive")
            }
        }
        if (hadFailure) {
            val failed = diagrams.lift(state.path, listOf(result)) { it.single() is UnsupportedLeaf }
            val failedPath = diagrams.truth(state.path, failed)
            if (incomplete == null) {
                val model = requireNotNull(diagrams.witness(failedPath))
                val error = diagrams.evaluate(result, model) as UnsupportedLeaf
                incomplete = Outcome("unsupported", error.reason, state.source, null)
            }
            state.path = diagrams.and(state.path, diagrams.negate(failedPath))
        }
        return result
    }

    // These are the parameter conversion rules used during CSG construction.
    // Sizes accept an omitted/undef default. Only translate requires finite coordinates.
    private fun acceptsArgument(name: String, value: Any?): Boolean = when (name) {
        "translate" -> value is List<*> && value.size in 2..3 && (
            value.all { it is Number && it.toDouble().isFinite() } ||
                // 2021 and RC1 silently use the identity transform when a
                // *two*-element vector contains a non-number.
                value.size == 2 && System.getenv("USVM_OPENSCAD_STANDARD") != "2026-dev" &&
                    value.any { it !is Number }
            )
        "cube", "square" -> value == null || value is Number ||
            value is List<*> && value.size == (if (name == "cube") 3 else 2) && value.all { it is Number }
        else -> error("Invalid primitive: $name")
    }

    private fun firstFalse(state: MachineState, predicate: SymbolicValue): IntArray? {
        val passing = diagrams.truth(state.path, predicate)
        val model = diagrams.witness(diagrams.and(state.path, diagrams.negate(passing))) ?: return null
        if (intervalBackend != null) {
            // Order facts overapproximate this path. Only concrete re-execution
            // can decide whether the suggested input really violates the goal.
            candidateBounds = state.orderFacts.numericPath?.probe(overrides, state.orderFacts)
                ?: state.orderFacts.probeBounds()
        }
        return model
    }

    private fun branch(state: MachineState, predicate: SymbolicValue, yes: Action, no: Action) {
        val truePath = diagrams.truth(state.path, predicate)
        if (truePath == diagrams.constant(false) || truePath == state.path) {
            state.todo.addLast(if (truePath == state.path) yes else no)
        } else {
            val falsePath = diagrams.and(state.path, diagrams.negate(truePath))
            // DFS visits the newly pushed alternative first. Keep the original
            // false-first order on ties and retain the other path for backtracking.
            val visitTrue = smallBranchFirst && diagrams.cardinality(truePath) < diagrams.cardinality(falsePath)
            alternative = state.fork(if (visitTrue) truePath else falsePath).also {
                it.todo.addLast(if (visitTrue) yes else no)
            }
            state.path = if (visitTrue) falsePath else truePath
            state.todo.addLast(if (visitTrue) no else yes)
            forks++
        }
    }

    // Evaluate the actual operands once. Check the current path before
    // computing the result, which can itself be undef on unrelated inputs.
    private fun checkOperands(
        state: MachineState, source: JsonObject, args: List<SymbolicValue>, lengthOnly: Boolean,
    ) {
        operandChecks++
        val op = source["operator"].asString
        val valid = lift(state, args) { values ->
            if (op == "len" && !lengthOnly) ValueOperations.apply("len", values) != null else null !in values
        }
        val model = firstFalse(state, valid)
        if (model == null) {
            if (lengthOnly) state.stack.addLast(args.single()) else applyOperation(state, op, args)
            return
        }
        val operands = args.map { diagrams.evaluate(it, model) }
        val detail = source.deepCopy()
        try {
            detail.add("operandTypes", JsonArray().apply {
                operands.forEach { add(ValueOperations.diagnosticType(it)) }
            })
            if (op == "len") detail.addProperty("argument", ValueOperations.render(operands.single()))
            candidate = Outcome("candidate", "operand_warning", detail, model)
        } catch (e: UnsupportedOperationException) {
            stop(state, e.message ?: "Cannot describe operand")
        }
    }

    private fun applyOperation(
        state: MachineState, name: String?, args: List<SymbolicValue>, terminal: Boolean = false,
        typeTest: String? = null,
    ) {
        try {
            if (name == "rands" || name == "rands_dev" || name == "rands_length" || name == "rands_dev_length") {
                modules?.effect()
                // Legacy bindings need not run in source order. Neither the
                // current draw nor the next stream position can be assumed.
                if ("$#echoBindingOrder" in state.env)
                    return stop(state, "rands in arguments with unspecified binding order")
                val prior = state.randomPosition ?: diagrams.constant(null)
                val result = lift(state, args + prior) { tuple ->
                    val values = tuple.dropLast(1)
                    if (intervalBackend != null && values.any(::containsInterval)) {
                        // The number of draws may depend on unresolved endpoints.
                        RandomResult(intervalOperation(name, values, intervalBackend, state.orderFacts), null)
                    } else {
                        randomCall(values, name.startsWith("rands_dev"), name.endsWith("_length"),
                            tuple.last() as RandomPosition?)
                    }
                }
                state.randomPosition = lift(state, listOf(result)) { (it.single() as RandomResult).next }
                state.stack.addLast(lift(state, listOf(result)) { (it.single() as RandomResult).value })
                return
            }
            state.stack.addLast(lift(state, args) { values ->
                if (typeTest != null && intervalBackend != null && values.any(::containsInterval)) {
                    intervalTypeProbe(typeTest, requireNotNull(name), values, state.orderFacts)?.let { return@lift it }
                }
                val value = when (name) {
                    null -> values
                    "geom_node" -> geometry.node(values, if (intervalBackend != null) state.orderFacts else null)
                    "textmetrics", "fontmetrics", "dxf_dim", "dxf_cross" -> {
                        modules?.effect()
                        geometry.measureValue(name, values)
                    }
                    "geom_root" -> geometry.markRoot(values)
                    "geom_check" -> geometry.check(values, proposeCandidate = terminal).also {
                        modules?.effect()
                        if (it === OuterBoundsMiss) sawOuterBoundsMiss = true
                    }
                    else -> if (intervalBackend != null && values.any(::containsInterval)) {
                        intervalOperation(name, values, intervalBackend, state.orderFacts)
                    } else ValueOperations.apply(name, values)
                }
                when {
                    typeTest == null -> value
                    intervalBackend != null && containsInterval(value) ->
                        intervalOperation(typeTest, listOf(value), intervalBackend, state.orderFacts)
                    else -> ValueOperations.apply(typeTest, listOf(value))
                }
            })
        } catch (split: OrderSplit) {
            // Only guide the next subdivision. Both children must still
            // execute from scratch and prove their own ideal CSG observation.
            if (idealPathSplit == null && (idealContract != null || spatialContract != null))
                idealPathSplit = split.endpointHint(includeInterior = overrides.size > 1)
            // A solver-only re-execution can isolate the branches sooner. Do not
            // change the coverage cut or assume the resulting children have one path.
            if (solverGuardCut == null && program.has("idealSolverEarly"))
                solverGuardCut = split.endpointHint(includeInterior = true)
            // Finite diagram leaves can disagree about which comparison to evaluate.
            // Retry from the same evaluated operands under each exhaustive real-order assumption.
            val resume: Action = { applyOperation(it, name, args, terminal, typeTest) }
            alternative = state.fork(state.path).also {
                it.orderFacts = state.orderFacts.assume(split, false)
                it.todo.addLast(resume)
            }
            state.orderFacts = state.orderFacts.assume(split, true)
            state.todo.addLast(resume)
            forks++
        }
    }

    private fun eval(expr: JsonElement, terminal: Boolean = false, tailFrame: TailFrame? = null): Action = { state ->
        val node = expr.asJsonArray
        when (val tag = node[0].text()) {
            "expr_ref" -> state.todo.addLast(eval(expressions[node[1].asInt], terminal, tailFrame))
            "lit" -> state.stack.addLast(diagrams.constant(literal(node[1])))
            "dynamic", "var" -> {
                val name = node[1].text()
                val value = state.env[name]
                when {
                    state.bindingGuard?.blocks(name) == true -> stop(state, "Dynamic argument binding order: $name")
                    tag == "dynamic" -> state.stack.addLast(value ?: diagrams.constant(null))
                    value == null -> stop(state, "Unresolved variable: $name")
                    else -> state.stack.addLast(state.fileValues[value] ?: value)
                }
            }
            "at" -> {
                val old = state.source
                state.source = node[1]
                state.todo.addLast { it.source = old }
                state.todo.addLast(eval(node[2], terminal, tailFrame))
            }
            "computed_import" -> {
                val files = node.getOrNull(3)?.asJsonObject
                state.todo.addLast { s ->
                    val previous = s.source
                    s.source = node[2]
                    s.stack.addLast(lift(s, listOf(s.pop())) { args ->
                        resolveComputedImport(args.single(), node[2].asJsonObject, files)
                    })
                    s.source = previous
                }
                state.todo.addLast(eval(node[1]))
            }
            "unsupported", "missing_import" -> {
                if (tag == "missing_import" && (node.size() == 4 || "$#background" in state.env)) {
                    val missing = MissingImport(node[1].text(), node[2].asJsonObject, node.getOrNull(3)?.text())
                    state.stack.addLast(diagrams.constant(missing))
                } else {
                    if (node.size() > 2) state.source = node[2]
                    stop(state, node[1].text())
                }
            }
            "if" -> {
                // Only literal numbers are safe to read without interpreting the
                // chosen arm. Calls, assertions and all other expressions stay lazy.
                val yes = if (mergeLiteralIf) node[2].numericLiteral() else null
                val no = if (yes != null) node[3].numericLiteral() else null
                if (yes != null && no != null) {
                    state.todo.addLast { s ->
                        s.stack.addLast(lift(s, listOf(s.pop())) { if (ValueOperations.truth(it.single())) yes else no })
                    }
                } else {
                    state.todo.addLast { branch(it, it.pop(), eval(node[2], tailFrame = tailFrame), eval(node[3], tailFrame = tailFrame)) }
                }
                state.todo.addLast(eval(node[1]))
            }
            "echo" -> {
                modules?.effect()
                val args = node[2].asJsonArray.map { it.asJsonArray }
                state.todo.addLast(eval(node[3], tailFrame = tailFrame))
                state.todo.addLast { recordEcho(it, node[1], args) }
                for (arg in args.asReversed()) state.todo.addLast(eval(arg[1]))
            }
            "checked_op", "checked_length" -> {
                modules?.effect()
                val args = node.asList().drop(2)
                state.todo.addLast { s ->
                    checkOperands(s, node[1].asJsonObject, s.pop(args.size), tag == "checked_length")
                }
                for (arg in args.asReversed()) state.todo.addLast(eval(arg))
            }
            "primitive_check" -> {
                modules?.effect()
                state.todo.addLast { s ->
                    primitiveChecks++
                    val argument = s.pop()
                    val source = node[1].asJsonObject
                    val name = source["primitive"].asString
                    val valid = lift(s, listOf(argument)) { acceptsArgument(name, it.single()) }
                    val model = firstFalse(s, valid)
                    if (model == null) {
                        s.stack.addLast(diagrams.constant(null))
                    } else {
                        // Format only the violating leaf. Replay must match the entire
                        // diagnostic, including the actual argument and its undef slots.
                        val value = diagrams.evaluate(argument, model)
                        try {
                            val detail = source.deepCopy()
                            detail.addProperty("argument", if (value is String) "\"$value\"" else ValueOperations.render(value))
                            candidate = Outcome("candidate", "primitive_argument", detail, model)
                        } catch (e: UnsupportedOperationException) {
                            stop(s, e.message ?: "Cannot format primitive argument")
                        }
                    }
                }
                state.todo.addLast(eval(node[2]))
            }
            "assert" -> {
                modules?.effect()
                state.todo.addLast { s ->
                    assertionChecks++
                    coverage?.record(node, s.path, diagrams)
                    val falseModel = firstFalse(s, s.pop())
                    if (falseModel != null) {
                        candidate = Outcome("candidate", "assertion", node.getOrNull(3) ?: s.source, falseModel)
                    } else s.todo.addLast(eval(node[2], tailFrame = tailFrame))
                }
                state.todo.addLast(eval(node[1]))
            }
            "let", "file" -> {
                val outer = state.env
                val bindings = node[1].asJsonArray.map { it.asJsonArray }
                val prefix = if (tag == "file") "$#global:" else "$#local:"
                val slots = if (bindings.any { it[0].text().startsWith(prefix) }) {
                    // A local has two writes: its outer value, then the evaluated initializer.
                    bindings.map { it[0].text() }.filter { it.startsWith(prefix) }.distinct()
                        .associateWith { diagrams.constant(FileCell()) }
                } else emptyMap()
                if (slots.isNotEmpty()) {
                    val undef = diagrams.constant(null)
                    for (cell in slots.values) state.writeCell(cell, undef)
                    state.env = outer.extend { putAll(slots) }
                }
                state.todo.addLast { it.env = outer }
                val innerFrame = if (tailFrame?.lookup == null) tailFrame else {
                    val specials = bindings.map { it[0].text() }.filter { it.startsWith('$') && !it.startsWith("$#") }
                    if (specials.isEmpty()) tailFrame else tailFrame.copy(specialBindings = tailFrame.specialBindings + specials)
                }
                state.todo.addLast(eval(node[2], terminal, innerFrame))
                for (binding in bindings.asReversed()) {
                    val name = binding[0].text()
                    val cell = slots[name]
                    state.todo.addLast {
                        if (cell == null) it.env = it.env.bind(name, it.pop()) else it.writeCell(cell, it.pop())
                    }
                    state.todo.addLast(eval(binding[1]))
                }
            }
            "closure" -> {
                modules?.effect()
                val key = node[1].text()
                val definition = functions[key]?.asJsonObject
                val method = definition?.getAsJsonArray("params")?.any {
                    it.asJsonArray[0].text() == "this"
                } == true
                val closure = FunctionValue(key, state.env, method, display = definition?.get("display")?.text())
                state.stack.addLast(diagrams.constant(closure))
            }
            "legacy_frame" -> {
                val bindings = node[1].asJsonArray.map { it.asJsonArray }
                state.todo.addLast { live ->
                    val values = live.pop(bindings.size)
                    val cells = bindings.mapIndexed { index, binding ->
                        val cell = diagrams.constant(FileCell())
                        live.writeCell(cell, values[index])
                        binding[0].text() to cell
                    }.toMap()
                    live.env = live.env.extend { putAll(cells) }
                    val frame = tailFrame?.copy(body = node[2], lexical = live.env, cells = cells)
                    live.todo.addLast(eval(node[2], tailFrame = frame))
                }
                for (binding in bindings.asReversed()) state.todo.addLast(eval(binding[1]))
            }
            "legacy_tail" -> {
                modules?.effect()
                if (tailFrame?.lookup == node[1].text()) {
                    repeatLegacy(state, node, requireNotNull(tailFrame))
                } else state.todo.addLast(eval(node[3], terminal, tailFrame))
            }
            "invoke" -> {
                modules?.effect()
                val args = node[2].asJsonArray.map { it.asJsonArray }
                state.todo.addLast { s -> s.todo.addLast(invokeClosure(s.pop(), args, node.getOrNull(3)?.text())) }
                state.todo.addLast(eval(node[1]))
            }
            "call" -> {
                val args = node[2].asJsonArray.map { it.asJsonArray }
                val key = node[1].text()
                val deferred = orderedActuals(key, args)
                if (deferred != null) {
                    call(state, key, emptyList(), tailFrame = tailFrame?.mark, deferredActuals = deferred)
                } else {
                    val labels = args.map { if (it[0].isJsonNull) null else it[0].text() }
                    state.todo.addLast { call(it, key, labels, tailFrame = tailFrame?.mark) }
                    for (arg in args.asReversed()) state.todo.addLast(eval(arg[1]))
                }
            }
            "order_guard" -> {
                val outer = state.env
                state.env = outer.bind("$#echoBindingOrder", diagrams.constant(true))
                state.todo.addLast { it.env = outer }
                state.todo.addLast(eval(node[1], terminal, tailFrame))
            }
            "binding_guard" -> {
                val outer = state.bindingGuard
                val names = node[1].asJsonArray.map { it.text() }.toSet()
                state.bindingGuard = BindingGuard(names, outer)
                state.todo.addLast { it.bindingGuard = outer }
                state.todo.addLast(eval(node[2]))
            }
            "cfor" -> {
                val outer = state.env
                state.todo.addLast { it.env = outer }
                state.todo.addLast(conditionalLoop(node, diagrams.constant(null)))
            }
            "for" -> {
                state.todo.addLast { s ->
                    val iterable = lift(s, listOf(s.pop())) { ValueOperations.iterate(it.single()) }
                    s.todo.addLast(iteration(node[1].text(), node[3], iterable, 0, diagrams.constant(null), s.env))
                }
                state.todo.addLast(eval(node[2]))
            }
            "vec", "op" -> {
                val name = if (tag == "op") node[1].text() else null
                val args = node.asList().drop(if (name == null) 1 else 2)
                if (intervalBackend != null && name != null && name in intervalTypeTests &&
                    args.size == 1 && args[0].asJsonArray[0].text() == "op" &&
                    args[0].asJsonArray[1].text() in setOf("str", "chr", "range", "index")) {
                    val inner = args[0].asJsonArray
                    val op = inner[1].text()
                    val operands = inner.asList().drop(2)
                    state.todo.addLast { s -> applyOperation(s, op, s.pop(operands.size), typeTest = name) }
                    for (operand in operands.asReversed()) state.todo.addLast(eval(operand))
                } else if (intervalBackend != null && (name == "member" || name == "swizzle") &&
                    args[0].asJsonArray.let { it.size() == 5 && it[0].text() == "op" && it[1].text() == "range" }) {
                    // Explicit [a:s:b] retains its three operands verbatim.
                    // Evaluate all of them, including any embedded assertions,
                    // without demanding a single concrete step for the box.
                    val operands = args[0].asJsonArray.asList().drop(2) + listOf(args[1])
                    state.todo.addLast { s ->
                        s.stack.addLast(lift(s, s.pop(4)) { values ->
                            if ((0..2).any { values[it] !is Number && intervalBoundsOrNull(values[it]) == null })
                                return@lift null
                            when (values[3]) {
                                "begin" -> values[0]
                                "step" -> values[1]
                                "end" -> values[2]
                                else -> null
                            }
                        })
                    }
                    for (operand in operands.asReversed()) state.todo.addLast(eval(operand))
                } else if (name == "object") {
                    state.todo.addLast(objectArguments(args, 0))
                } else if (legacy && name == "lookup") {
                    legacyLookup(state, args[0], args[1])
                } else if ((name == "rands" || name == "rands_length" || name == "log" && args.size == 2 ||
                        (name == "min" || name == "max") && args.size > 1) && legacy) {
                    state.todo.addLast(numericArguments(name, args, 0))
                } else if (name == "&&" || name == "||") {
                    require(args.size == 2) { "Expected two operands for $name" }
                    state.todo.addLast { s ->
                        val convert: Action = { v ->
                            v.todo.addLast { t -> t.stack.addLast(lift(t, listOf(t.pop())) { ValueOperations.truth(it.single()) }) }
                            v.todo.addLast(eval(args[1]))
                        }
                        val constant: Action = { it.stack.addLast(diagrams.constant(name == "||")) }
                        if (name == "&&") branch(s, s.pop(), convert, constant) else branch(s, s.pop(), constant, convert)
                    }
                    state.todo.addLast(eval(args[0]))
                } else {
                    state.todo.addLast { s -> applyOperation(s, name, s.pop(args.size), terminal) }
                    for (arg in args.asReversed()) state.todo.addLast(eval(arg))
                }
            }
            else -> stop(state, "Unknown IR instruction: $tag")
        }
    }

    // In 2021.01 lookup reads an invalid key again to format the warning.
    // Even if that evaluation produces a finite number, the table is skipped.
    private fun legacyLookup(state: MachineState, key: JsonElement, table: JsonElement) {
        state.todo.addLast { s ->
            val first = s.pop()
            val finite = lift(s, listOf(first)) { (value) ->
                value is Number && value.toDouble().isFinite() || intervalBoundsOrNull(value) != null
            }
            branch(s, finite, { valid ->
                valid.todo.addLast { applyOperation(it, "lookup", listOf(first, it.pop())) }
                valid.todo.addLast(eval(table))
            }) { invalid ->
                invalid.todo.addLast {
                    it.pop()
                    it.stack.addLast(diagrams.constant(null))
                }
                invalid.todo.addLast(eval(key))
            }
        }
        state.todo.addLast(eval(key))
    }

    // The old EvalContext stops on a non-number before evaluating subsequent
    // operands. The C++ type test includes NaN, unlike the public is_num().
    private fun numericArguments(name: String, args: List<JsonElement>, index: Int): Action = { state ->
        state.todo.addLast { s ->
            if (index == args.lastIndex) {
                applyOperation(s, name, s.pop(args.size))
            } else {
                val numeric = lift(s, listOf(s.stack.last())) {
                    it.single() is Number || intervalBoundsOrNull(it.single()) != null
                }
                branch(s, numeric, numericArguments(name, args, index + 1)) { invalid ->
                    invalid.pop(index + 1)
                    invalid.stack.addLast(diagrams.constant(null))
                }
            }
        }
        state.todo.addLast(eval(args[index]))
    }

    // The native object constructor stops evaluating actuals at the first invalid
    // unnamed source. Only schedule the remainder on paths where it is valid.
    private fun objectArguments(args: List<JsonElement>, index: Int): Action = { state ->
        if (index == args.size) {
            applyOperation(state, "object", state.pop(args.size))
        } else {
            val label = args[index].asJsonArray[1]
            val next = objectArguments(args, index + 2)
            if (!label.isJsonNull || index + 2 == args.size) {
                state.todo.addLast(next)
            } else {
                state.todo.addLast { s ->
                    val valid = lift(s, listOf(s.stack.last())) { ScadObject.validSource(it.single()) }
                    branch(s, valid, next) { invalid ->
                        invalid.pop(index + 2)
                        invalid.stack.addLast(diagrams.constant(null))
                    }
                }
            }
            state.todo.addLast(eval(args[index + 1]))
            state.todo.addLast(eval(args[index]))
        }
    }

    // Gson object equality ignores key order. Preserve order in observable diagnostics.
    private class EchoArguments(val json: JsonArray)

    private fun recordEcho(state: MachineState, source: JsonElement, args: List<JsonArray>) {
        if ("$#echoBindingOrder" in state.env) {
            state.source = source
            return stop(state, "Echo in arguments with unspecified binding order")
        }
        val events = requireNotNull(echoEvents)
        val values = lift(state, state.pop(args.size)) { leaves ->
            EchoArguments(JsonArray().apply {
                for ((i, value) in leaves.withIndex()) add(JsonObject().apply {
                    add("name", args[i][0])
                    add("value", ValueOperations.echoValue(value))
                })
            })
        }
        if (diagrams.cardinality(state.path) > (maxEchoRecords - events.size()).toBigInteger()) {
            throw DiagramBudgetExceeded("Echo output exceeds $maxEchoRecords event/input records")
        }
        diagrams.forEachModel(state.path) { model ->
            events.add(JsonObject().apply {
                add("inputs", JsonObject().apply {
                    for ((i, axis) in axes.withIndex()) add(axis.name, axis.choices[model[i]])
                })
                add("choices", JsonArray().apply { model.forEach { add(it) } })
                add("source", source)
                add("arguments", (diagrams.evaluate(values, model) as EchoArguments).json)
            })
        }
    }

    private fun conditionalLoop(node: JsonArray, acc: SymbolicValue): Action = { state ->
        state.todo.addLast { s ->
            branch(s, s.pop(), { live ->
                live.todo.addLast { afterBody ->
                    val next = lift(afterBody, listOf(acc, afterBody.pop())) { Item(it[0] as Item?, it[1]) }
                    afterBody.todo.addLast(conditionalLoop(node, next))
                    increment(afterBody, node[3].asJsonArray)
                }
                live.todo.addLast(eval(node[2]))
            }, { done ->
                done.stack.addLast(lift(done, listOf(acc)) { (it.single() as Item?)?.collect().orEmpty() })
            })
        }
        state.todo.addLast(eval(node[1]))
    }

    private fun increment(state: MachineState, updates: JsonArray) {
        // Increments are sequential in a fresh lexical scope. A closure from
        // the body still sees the previous iteration until *all* updates
        // finish. A closure created here retains this update's own cells.
        val outer = state.env
        var cells: MutableMap<String, SymbolicValue>? = null
        for (update in updates) {
            val name = update.asJsonArray[0].text()
            if (!name.startsWith("$#local:") || cells?.containsKey(name) == true) continue
            val cell = outer[name] ?: continue
            val old = state.fileValues[cell] ?: continue
            val slot = diagrams.constant(FileCell())
            if (cells == null) cells = mutableMapOf()
            cells[name] = slot
            state.writeCell(slot, old)
        }
        cells?.let { captured ->
            state.env = outer.extend { putAll(captured) }
            // 2026 keeps the new iteration's frame. Only 2021.01 copies
            // finished updates into the mutable frame captured by the body.
            if (!legacy) return@let
            state.todo.addLast { done ->
                done.env = done.env.extend {
                    for ((name, slot) in captured) {
                        val cell = outer.getValue(name)
                        done.writeCell(cell, done.fileValues.getValue(slot))
                        put(name, cell)
                    }
                }
            }
        }
        for (binding in updates.asList().asReversed()) {
            val pair = binding.asJsonArray
            val name = pair[0].text()
            val slot = cells?.get(name)
            state.todo.addLast {
                if (slot == null) it.env = it.env.bind(name, it.pop()) else it.writeCell(slot, it.pop())
            }
            state.todo.addLast(eval(pair[1]))
        }
    }

    private class CallMark(
        val first: Int, val forks: Int, val files: Map<Int, SymbolicValue>,
        val defaults: Map<String, List<SymbolicValue>>?,
    )

    private fun markFrame(state: MachineState) =
        if (reclaimCalls) CallMark(diagrams.nodeCount, forks, state.fileValues, state.tailDefaults) else null

    // DFS leaves older suspended states untouched. A fork since entry can
    // expose local handles to a sibling, even if both guards predate entry.
    // A partial unsupported operation can also narrow the path without a fork.
    private fun canRelease(state: MachineState, mark: CallMark): Boolean =
        forks == mark.forks && state.path < mark.first && (coverage?.highestGuard ?: -1) < mark.first &&
            state.fileValues === mark.files && state.tailDefaults === mark.defaults &&
            (state.randomPosition ?: -1) < mark.first

    private fun iteration(
        name: String, body: JsonElement, sequence: SymbolicValue, index: Int, acc: SymbolicValue, outer: Environment,
    ): Action = { state ->
        val active = lift(state, listOf(sequence)) { index < (it.single() as List<*>).size }
        branch(state, active, { live ->
            val mark = markFrame(live)
            val element = lift(live, listOf(sequence)) { (it.single() as List<*>)[index] }
            live.env = outer.bind(name, element)
            live.todo.addLast { s ->
                // The sequence, prefix and outer bindings all predate this
                // iteration. Drop the loop variable before reusing its handle.
                s.env = outer
                val item = s.pop()
                val value = if (mark != null && canRelease(s, mark)) diagrams.releaseFrame(mark.first, item) else item
                val next = lift(s, listOf(acc, value)) { Item(it[0] as Item?, it[1]) }
                s.todo.addLast(iteration(name, body, sequence, index + 1, next, outer))
            }
            live.todo.addLast(eval(body))
        }, { done ->
            done.env = outer
            done.stack.addLast(lift(done, listOf(acc)) { (it.single() as Item?)?.collect().orEmpty() })
        })
    }

    // OpenSCAD 2021 repeats the current function on a tail call through
    // the same identifier, even if a local has since shadowed that name.
    // Its omitted defaults are evaluated once per call site and concrete run.
    private fun repeatLegacy(state: MachineState, node: JsonArray, frame: TailFrame) {
        val args = node[2].asJsonArray.map { it.asJsonArray }
        val count = node[4].asInt
        val site = node[5].text()
        val cached = state.tailDefaults?.get(site)
        // An unordered argument group or an effectful ordinary default may
        // initialize this site first. Do not certify a guessed evaluation order.
        if (cached == null && "$#echoBindingOrder" in state.env &&
            args.take(count).any { it[1].asJsonArray[0].text() != "lit" }) {
            return stop(state, "Tail default depends on argument evaluation order")
        }
        state.todo.addLast resume@{ live ->
            // evaluate_function checks its per-activation counter after actuals.
            if (frame.repetitions >= 1_000_000) {
                return@resume stop(live, "OpenSCAD 2021 tail recursion limit exceeded", "budget_exhausted")
            }
            val values = live.pop(args.size)
            val current = live.env
            live.env = frame.lexical.extend {
                // Transfer dynamic variables, but leave internal lexical cells
                // in the defining activation. The inner let wins over an actual.
                for ((name, value) in current) if (name.startsWith('$') && !name.startsWith("$#")) put(name, value)
                for ((i, arg) in args.withIndex()) {
                    val name = arg[0].text()
                    val cell = frame.cells[name]
                    if (cell != null) live.writeCell(cell, values[i])
                    else if (name !in frame.specialBindings) put(name, values[i])
                }
            }
            live.source = frame.source
            while (live.todo.size > frame.mark) live.todo.removeLast()
            val next = frame.copy(specialBindings = emptySet(), repetitions = frame.repetitions + 1)
            live.todo.addLast(eval(frame.body, tailFrame = next))
        }
        for (i in args.lastIndex downTo count) state.todo.addLast(eval(args[i][1]))
        if (cached != null) {
            state.stack.addAll(cached)
        } else if (count > 0) {
            state.todo.addLast { live ->
                val defaults = live.pop(count)
                live.tailDefaults = live.tailDefaults.orEmpty() + (site to defaults)
                live.stack.addAll(defaults)
            }
            for (i in count - 1 downTo 0) state.todo.addLast(eval(args[i][1]))
        }
    }

    /** Resolve only the outer order guard. Nested calls still require their own calibration. */
    private fun orderedActuals(key: String, args: List<JsonArray>): List<JsonArray>? {
        val orders = program.getAsJsonObject("legacyBindingOrders") ?: return null
        if (args.isEmpty() || args.any { it[0].isJsonNull }) return null
        val fn = functions[key]?.asJsonObject ?: return null
        if (fn.has("modernArity") || fn.has("allowRepeatedParameters") ||
            fn.getAsJsonArray("params").any { it.asJsonArray[0].text().startsWith('$') }) return null
        val byName = args.associateBy { it[0].text() }
        // Commas cannot occur in SCAD identifiers, but raw machine IR
        // permits them. Such labels have no unambiguous probe signature.
        if (byName.size != args.size || byName.keys.any { ',' in it }) return null
        val signature = byName.keys.filter { it != "#children" }.joinToString(",")
        val order = orders.getAsJsonArray(signature) ?: return null
        val sorted = order.map { name ->
            val arg = byName.getValue(name.text())
            val expr = arg[1].asJsonArray
            if (expr[0].text() == "order_guard") JsonArray().apply { add(arg[0]); add(expr[1]) } else arg
        }
        val children = byName["#children"] ?: return sorted
        return sorted + listOf(children)
    }

    private fun invokeClosure(target: SymbolicValue, args: List<JsonArray>, lookup: String?): Action = { state ->
        val representative = diagrams.evaluate(target, requireNotNull(diagrams.witness(state.path)))
        val matches = lift(state, listOf(target)) { it.single() == representative }
        branch(state, matches, { live ->
            if (representative is FunctionValue) {
                val fn = functions[representative.key]?.asJsonObject
                val formals = fn?.takeUnless { it.has("modernArity") }
                    ?.getAsJsonArray("params")?.map { it.asJsonArray[0].text() }
                val special = formals?.any { it.startsWith('$') } == true
                // Legacy closures discard overwritten and excess arguments
                // before evaluation, including calls that would reseed rands.
                val actuals = if (formals == null) args else {
                    val positional = formals.iterator()
                    val retained = linkedMapOf<String, JsonArray>()
                    for (arg in args) {
                        val label = if (!arg[0].isJsonNull) arg[0].text() else if (positional.hasNext()) positional.next() else continue
                        retained[label] = JsonArray().apply { add(label); add(arg[1]) }
                    }
                    if (special && retained.size > 1 && retained.keys.any { it.startsWith('$') } &&
                        retained.values.any { it[1].asJsonArray[0].text() != "lit" }) {
                        stop(live, "Computed argument with a special formal and an unordered override")
                        return@branch
                    }
                    retained.values.toList()
                }
                val deferred = orderedActuals(representative.key, actuals)
                if (deferred != null || special && actuals.isNotEmpty()) {
                    call(live, representative.key, emptyList(),
                        representative.captured.bind(representative.key, diagrams.constant(representative)),
                        representative.receiver, lookup = lookup, deferredActuals = deferred ?: actuals)
                    return@branch
                }
                val labels = actuals.map { if (it[0].isJsonNull) null else it[0].text() }
                live.todo.addLast {
                    call(it, representative.key, labels,
                        representative.captured.bind(representative.key, diagrams.constant(representative)),
                        representative.receiver, lookup = lookup)
                }
                if (fn?.get("effectfulDefaults")?.asBoolean == true && actuals.isNotEmpty()) {
                    val outer = live.env
                    live.env = outer.bind("$#echoBindingOrder", diagrams.constant(true))
                    live.todo.addLast { it.env = outer }
                }
                for (arg in actuals.asReversed()) live.todo.addLast(eval(arg[1]))
            } else stop(live, "Invocation of a value without a function body")
        }, { other -> other.todo.addLast(invokeClosure(target, args, lookup)) })
    }

    private fun call(
        state: MachineState, name: String, names: List<String?>, captures: Environment = emptyMap(),
        receiver: ScadObject? = null, tailFrame: Int? = null, lookup: String? = null,
        deferredActuals: List<JsonArray>? = null,
    ) {
        val fn = functions[name]?.asJsonObject
        if (fn == null) return stop(state, "Unresolved call: $name")
        val function = fn["sourceFunction"]?.asBoolean == true
        val reuse = tailFrame != null && function
        if (!reuse && state.depth >= maxCallDepth) return stop(state, "Call-depth budget exceeded", "budget_exhausted")
        val params = fn.getAsJsonArray("params").map { it.asJsonArray }
        val paramNames = params.map { it[0].text() }
        if (deferredActuals?.any { it[0].text() !in paramNames && !it[0].text().startsWith('$') } == true) {
            return stop(state, "Unsupported argument binding for $name")
        }
        val supplied = mutableMapOf<String, SymbolicValue>()
        val arguments = state.pop(names.size)
        val arity = fn["modernArity"]?.asInt
        val named = mutableSetOf<String>()
        var positional = 0
        for ((i, argName) in names.withIndex()) {
            if (arity != null) {
                if (argName != null) {
                    named.add(argName)
                    if (argName !in paramNames && !argName.startsWith('$')) {
                        return stop(state, "Unknown closure parameter: $argName")
                    }
                    supplied[argName] = arguments[i]
                } else {
                    while (positional < arity && paramNames[positional] in named) positional++
                    if (positional < arity) supplied[paramNames[positional++]] = arguments[i]
                }
                continue
            }
            val param = argName ?: paramNames.getOrNull(positional++)
            if (param == null || (param !in paramNames && argName?.startsWith('$') != true) ||
                (supplied.put(param, arguments[i]) != null && (argName != null || paramNames.count { it == param } < 2))) {
                return stop(state, "Unsupported argument binding for $name")
            }
        }
        if (receiver != null) supplied["this"] = diagrams.constant(receiver)
        val caller = state.env
        val oldSource = state.source
        // A closure retains lexical slots of its defining activation. User
        // special variables and the module call stack belong to the caller.
        state.env = globals.extend {
            caller.copySpecialsTo(this)
            for ((key, value) in captures) {
                if (!key.startsWith('$') || key.startsWith("$#") && key != "$#moduleStack" &&
                    key != "$#probeStack" && key != "$#echoBindingOrder" && key != "$#background") {
                    put(key, value)
                }
            }
        }
        state.source = fn["source"] ?: oldSource
        var moduleStart: ModuleCache.Start? = null
        if (reuse) {
            // Only lexical/source restoration actions can separate a tail call
            // from its return. Keep the outer return, including its reclaim mark.
            while (state.todo.size > requireNotNull(tailFrame)) state.todo.removeLast()
        } else {
            state.depth++
            depthReached = maxOf(depthReached, state.depth)
            val mark = markFrame(state)
            state.todo.addLast {
                val start = moduleStart
                if (start != null && incomplete == null && forks == 0)
                    modules?.finish(start, it, steps, diagrams, geometry)
                if (mark != null && canRelease(it, mark)) {
                    it.stack.addLast(diagrams.releaseFrame(mark.first, it.pop()))
                }
                it.env = caller
                it.source = oldSource
                it.depth--
            }
        }
        val definition = state.env
        fun enterBody(live: MachineState, defaults: List<SymbolicValue>, bindings: Environment) {
            val frame = if (function || lookup != null) {
                val identifier = fn["legacyName"]?.text() ?: lookup
                // Additional named actuals of the original call remain visible
                // across repetitions even when the tail site omits them.
                val lexical = if (identifier == null) definition else definition.extend { putAll(bindings) }
                TailFrame(live.todo.size, identifier, fn["body"], lexical, live.source)
            } else null
            live.env = definition.extend {
                val indices = if (arity == null) paramNames.indices else paramNames.indices.reversed()
                for (i in indices) put(paramNames[i], defaults[i])
                putAll(bindings)
            }
            // Always evaluate defaults and supplied arguments. Only skip a
            // previously completed, effect-free body with identical bindings.
            if (modules != null && frame == null && "#children" in paramNames && incomplete == null && forks == 0) {
                val start = modules.start(name, live, steps, diagrams)
                if (start != null) {
                    val shapes = modules.lookup(start)
                    if (shapes != null) {
                        live.stack.addLast(diagrams.constant(shapes))
                        return
                    }
                    moduleStart = start
                }
            }
            live.todo.addLast(eval(fn["body"], tailFrame = frame))
        }
        // Only 2021 evaluates overridden defaults and exposes special defaults
        // while evaluating the remaining ones. In 2026 defaults see the definition scope.
        state.todo.addLast { s ->
            val defaults = s.pop(params.size)
            if (deferredActuals == null) {
                enterBody(s, defaults, supplied)
            } else {
                // A 2021 call evaluates actuals in the caller's lexical scope
                // with the already evaluated special defaults on its dynamic stack.
                val source = s.source
                s.source = oldSource
                s.env = caller.extend {
                    for ((i, formal) in paramNames.withIndex()) if (formal.startsWith('$')) put(formal, defaults[i])
                }
                s.todo.addLast { live ->
                    val values = live.pop(deferredActuals.size)
                    val bindings = supplied.extend {
                        for ((i, arg) in deferredActuals.withIndex()) put(arg[0].text(), values[i])
                    }
                    live.source = source
                    enterBody(live, defaults, bindings)
                }
                for (arg in deferredActuals.asReversed()) s.todo.addLast(eval(arg[1]))
            }
        }
        val firstIndex = if (arity == null) emptyMap() else paramNames.indices.reversed().associateBy { paramNames[it] }
        for (i in params.indices.reversed()) {
            val param = params[i]
            val formal = paramNames[i]
            if (arity == null && formal.startsWith('$')) {
                state.todo.addLast { it.env = it.env.bind(formal, it.stack.last()) }
            }
            val skip = arity != null && (formal in supplied || firstIndex[formal] != i)
            if (param[1].isJsonNull || skip || (receiver != null && formal == "this")) {
                state.todo.addLast { it.stack.addLast(diagrams.constant(null)) }
            } else state.todo.addLast(eval(param[1]))
        }
    }
}

private fun JsonElement.numericLiteral(): Double? {
    val node = asJsonArray
    if (node[0].asString != "lit") return null
    val value = node[1]
    return if (value.isJsonPrimitive && value.asJsonPrimitive.isNumber) value.asDouble else null
}

private fun JsonArray.getOrNull(index: Int): JsonElement? = if (index < size()) get(index) else null
