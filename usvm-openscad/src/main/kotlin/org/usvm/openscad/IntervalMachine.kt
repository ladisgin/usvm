package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.usvm.approximation.IntervalAssessment
import org.usvm.approximation.IntervalDecision
import org.usvm.approximation.IntervalSearch
import org.usvm.approximation.IntervalSearchStatus
import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import java.math.BigInteger

internal data class IntervalRun(val report: JsonObject, val candidateBounds: Map<String, RealInterval>)

private class IntervalStepLimit : RuntimeException()

/** Every abstract evaluation uses the same instructions and finite choice diagrams as
 * an ordinary execution. Only a subsequent concrete execution can supply a witness. */
internal fun analyzeIntervals(
    program: JsonObject,
    execute: (Map<String, Any>, Boolean, Int, GeometryExecution) -> IntervalRun,
): JsonObject {
    val inputs = program.getAsJsonObject("inputs")
    require(program["continuousInputs"].isJsonObject) { "continuousInputs must be an object" }
    val bounds = program.getAsJsonObject("continuousInputs").entrySet().associate { (name, value) ->
        val input = inputs[name]
        require(input != null && input.asJsonArray.size() == 1 && input.asJsonArray[0].isJsonPrimitive &&
                input.asJsonArray[0].asJsonPrimitive.isNumber) { "Expected one numeric placeholder for $name" }
        require(value.isJsonArray && value.asJsonArray.size() == 2) { "Expected two interval endpoints for $name" }
        val exact = value.asJsonArray.map {
            require(it.isJsonPrimitive && it.asJsonPrimitive.isNumber) { "Expected numeric endpoints for $name" }
            it.asBigDecimal
        }
        require(exact[0] <= exact[1]) { "Reversed real interval for $name" }
        val endpoints = exact.mapIndexed { index, decimal ->
            // BigDecimal validates the spelling but has no representation for negative zero.
            val binary = value.asJsonArray[index].asDouble
            require(binary.isFinite() && (binary != 0.0 || decimal.signum() == 0) &&
                    (decimal.stripTrailingZeros().scale() > 0 || BigDecimal(binary).compareTo(decimal) == 0)) {
                "Real endpoint out of binary64 range or inexact integer for $name"
            }
            binary
        }
        require(exact[0].compareTo(exact[1]) == 0 || endpoints[0] < endpoints[1]) {
            "Distinct real endpoints collapse to one binary64 value for $name"
        }
        require(endpoints[0] != 0.0 || endpoints[1] != 0.0 ||
                endpoints[0].toRawBits() == endpoints[1].toRawBits()) {
            "A zero singleton must have matching endpoint signs for $name"
        }
        name to RealInterval(endpoints[0], endpoints[1])
    }
    require(bounds.isNotEmpty()) { "continuousInputs must contain at least one interval" }

    val maxBoxes = program["intervalMaxBoxes"]?.let {
        require(it.isJsonPrimitive && it.asJsonPrimitive.isNumber) { "intervalMaxBoxes must be a positive integer" }
        requireNotNull(it.asString.toIntOrNull()?.takeIf { count -> count > 0 }) { "intervalMaxBoxes must be a positive integer" }
    } ?: 1024
    val traceLimit = program["intervalTraceLimit"]?.let {
        require(it.isJsonPrimitive && it.asJsonPrimitive.isNumber) { "intervalTraceLimit must be a positive integer" }
        requireNotNull(it.asString.toIntOrNull()?.takeIf { limit -> limit > 0 }) { "intervalTraceLimit must be a positive integer" }
    } ?: 0
    val ideal = program.has("idealZContract") || program.has("idealCsgContract")
    val batchSplits = program["batchSplits"]?.asBoolean == true
    val trace = JsonArray()
    val limits = program.getAsJsonObject("limits")
    val maxSteps = limits?.get("maxSteps")?.asInt ?: 1_000_000
    val geometry = GeometryExecution(limits?.get("maxNodes")?.asInt ?: 150_000, limits?.get("maxGeometryEvaluations")?.asInt ?: 512, readDxfAssets(program), continuousSearch = true)

    var steps = 0
    var forks = 0L
    var assertions = 0L
    var peakNodes = 0
    var peakDepth = 0
    var boxes = 0
    var points = 0L
    var solverBoxes = 0
    var unresolved: JsonObject? = null

    // Neither the affine abstraction nor midpoint arithmetic preserves signed
    // zero. Only replace axes fixed at zero in the original input domain.
    val fixedZeros = bounds.filterValues { it.lower == 0.0 && it.upper == 0.0 }.mapValues { it.value.lower }

    fun evaluate(region: Map<String, Any>, intervalEvaluation: Boolean, solverBox: Boolean = false): IntervalRun {
        val values = if (ideal || fixedZeros.isEmpty()) region else region + fixedZeros
        if (steps >= maxSteps) throw IntervalStepLimit()
        if (solverBox) solverBoxes++ else if (intervalEvaluation) boxes++ else points++
        var idealZ: JsonObject? = null
        if (!ideal && trace.size() < traceLimit) geometry.onUnresolvedZ = { if (idealZ == null) idealZ = it }
        val run = try {
            if (ideal) DiscreteRangeHints.withTracking(if (batchSplits) maxBoxes - boxes - 1 else 1) {
                execute(values, intervalEvaluation, maxSteps - steps, geometry)
            } else execute(values, intervalEvaluation, maxSteps - steps, geometry)
        } finally {
            geometry.onUnresolvedZ = null
        }
        val report = run.report
        val metrics = report.getAsJsonObject("metrics")
        if (trace.size() < traceLimit) trace.add(JsonObject().apply {
            addProperty("kind", if (solverBox) "solver_box" else if (intervalEvaluation) "box" else "point")
            add("inputs", JsonObject().apply {
                val traceInputs = if (intervalEvaluation) region else values
                for ((name, value) in traceInputs) {
                    if (value is AffineValue) add(name, JsonArray().apply {
                        add(value.bounds.lower)
                        add(value.bounds.upper)
                    }) else addProperty(name, value as Double)
                }
            })
            for (key in listOf("status", "reason", "source", "idealCsgZ", "idealCsg", "intervalSplit")) report[key]?.let { add(key, it) }
            idealZ?.let { add("idealCsgZ", it) }
            add("steps", metrics["steps"])
        })
        steps += metrics["steps"].asInt
        forks += metrics["forks"].asLong
        assertions += metrics["assertionChecks"].asLong
        peakNodes = maxOf(peakNodes, metrics["diagramNodes"].asInt)
        peakDepth = maxOf(peakDepth, metrics["maxCallDepth"].asInt)
        return run
    }

    fun outcome(status: String, reason: String) = JsonObject().apply {
        addProperty("status", status)
        addProperty("reason", reason)
    }

    val result = if (ideal) {
        val solver = program.getAsJsonObject("idealSolver")
        val solverName = solver?.get("solver")?.asString
        var tree: IdealSolverTree? = null
        val paths = if (solverName in setOf("cvc5", "z3", "dreal")) IdealSolverRegions() else null
        // dReal can reuse a single tree for the entire domain. Child trees
        // are reconstructed separately with their own parameter bounds.
        val coverage = coverIdealDomain(bounds, maxBoxes, hasSteps = { steps < maxSteps },
            spatial = program.has("idealCsgContract"), resolution = program["idealResolution"]?.asDouble) { box ->
            if (solverName == "dreal" && boxes == 0 && box == bounds) {
                geometry.onIdealTree = { roots, contract -> tree = IdealSolverTree(roots, contract) }
            }
            try {
                val observed = evaluate(box.mapValues { (name, span) -> AffineValue.input(name, span) }, true).report
                val status = observed["status"].asString
                if (geometry.onIdealTree != null && status != "ideal_observed") tree = null
                paths?.observe(box == bounds, box.values.single(), status)
                observed
            } finally {
                geometry.onIdealTree = null
            }
        }
        // The real formula omits intermediate rounding. Keep its result
        // separate from coverage, even on a verified real UNSAT answer.
        if (solver != null) {
            val (name, domain) = bounds.entries.single()
            fun replay(point: Double) =
                if (steps >= maxSteps) null else evaluate(mapOf(name to point), false).report
            fun query(span: RealInterval, pathBudget: IdealSolverBudget? = null): JsonObject {
                val guarded = pathBudget != null
                val dreal = solverName == "dreal"
                fun replayInRegion(point: Double) =
                    if (point in span.lower..span.upper) replay(point) else null
                if (dreal && !guarded) {
                    // The ordinary tree suffices for simple expressions. If
                    // provenance was lost, try one tracked pass before giving up.
                    val direct = checkIdealSolver(tree, name, span, solver["precision"].asDouble, null,
                        exhausted = tree == null && steps >= maxSteps, ::replayInRegion)
                    if (tree == null || direct["status"].asString != "unsupported") return direct
                }
                var selected: IdealSolverTree? = null
                var exhausted = steps >= maxSteps
                if (!exhausted) {
                    // Trigonometric provenance can distinguish diagram leaves with
                    // equal enclosures. Record it separately to preserve coverage.
                    geometry.onIdealTree = { roots, contract -> selected = IdealSolverTree(roots, contract) }
                    try {
                        fun record() = evaluate(mapOf(name to AffineValue.input(name, span)), true, solverBox = true).report
                        val observed = IdealTrigOrigins.withTracking { record() }
                        exhausted = observed["status"].asString == "budget_exhausted"
                        if (observed["status"].asString != "ideal_observed") selected = null
                    } finally {
                        geometry.onIdealTree = null
                    }
                }
                return when (solverName) {
                    "dreal" -> checkIdealSolver(selected, name, span, solver["precision"].asDouble,
                        pathBudget, exhausted, ::replayInRegion)
                    "mathsat" -> checkIdealMathSat(selected, name, span, exhausted, ::replayInRegion)
                    else -> checkIdealRealSolver(requireNotNull(solverName), selected, name, span, exhausted,
                        pathBudget, ::replayInRegion)
                }
            }
            val answer = paths?.search(solver, name, { steps < maxSteps }, ::query) ?: query(domain)
            coverage.add("idealSolver", answer)
        }
        coverage
    } else try {
        val search = IntervalSearch.searchGuided(bounds, maxBoxes, assess = { region ->
            val (assessment, narrowed) = evaluate(region.mapValues { (name, bounds) -> AffineValue.input(name, bounds) }, true)
            val decision = when (assessment["status"].asString) {
                "no_violation" -> IntervalDecision.SATISFIED
                "refine", "candidate" -> IntervalDecision.REFINE
                else -> {
                    if (unresolved == null) unresolved = assessment
                    IntervalDecision.UNKNOWN
                }
            }
            IntervalAssessment(decision, narrowed)
        }, witnessAt = { point ->
            evaluate(point, false).report.takeIf { it["status"].asString == "candidate" }
        })
        when (search.status) {
            IntervalSearchStatus.WITNESS -> requireNotNull(search.witness)
            IntervalSearchStatus.SATISFIED -> outcome("no_violation", "Interval enclosures cover the entire input domain")
            IntervalSearchStatus.BUDGET_EXHAUSTED -> outcome("budget_exhausted", "Interval box budget exceeded")
            IntervalSearchStatus.INCONCLUSIVE -> unresolved ?: outcome("inconclusive", "Could not resolve an interval condition")
        }
    } catch (_: IntervalStepLimit) {
        outcome("budget_exhausted", "Total interval instruction budget exceeded")
    }

    if (program.has("idealCsgContract")) geometry.reportIdealWarnings(result, program.has("idealDefaultMirror"))
    if (traceLimit > 0) result.add("intervalTrace", trace)
    result.add("metrics", JsonObject().apply {
        addProperty("boxesChecked", boxes)
        if (solverBoxes > 0) addProperty("solverBoxChecks", solverBoxes)
        addProperty("pointsChecked", points)
        addProperty("steps", steps)
        addProperty("forks", forks)
        addProperty("assertionChecks", assertions)
        addProperty("peakDiagramNodes", peakNodes)
        addProperty("maxCallDepth", peakDepth)
        addProperty("geometryNodes", geometry.nodeCount)
        addProperty("geometryEvaluations", geometry.evaluations)
        addProperty("geometryBoxChecks", geometry.boxChecks)
        addProperty("geometryBoundsChecks", geometry.boundsChecks)
        addProperty("geometrySectionEvaluations", geometry.sectionEvaluations)
        addProperty("geometryPointDecisions", geometry.pointDecisions)
        addProperty("geometryCacheHits", geometry.cacheHits)
        addProperty("finiteCombinations", inputs.entrySet().fold(BigInteger.ONE) { count, (name, values) ->
            if (name in bounds) count else count * values.asJsonArray.size().toBigInteger()
        })
    })
    return result
}
