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

internal data class IntervalRun(
    val report: JsonObject, val candidateBounds: Map<String, RealInterval>, val guardCut: IntervalSplitHint? = null,
)

private class IntervalStepLimit : RuntimeException()

/** Every abstract evaluation uses the same instructions and finite choice diagrams as
 * an ordinary execution. Only a subsequent concrete execution can supply a witness. */
internal fun analyzeIntervals(
    program: JsonObject,
    execute: (Map<String, Any>, Boolean, Int, GeometryExecution) -> IntervalRun,
): JsonObject {
    val start = if (program.has("idealSolverTiming")) System.nanoTime() else null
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
        val name = if (solver != null) bounds.keys.single() else null
        val timing = start?.let { IdealSolverTiming(it) { boxes } }

        fun executeBox(box: Map<String, RealInterval>, capture: Boolean, tracked: Boolean = false): IdealExecution {
            var tree: IdealSolverTree? = null
            if (capture) geometry.onIdealTree = { roots, contract -> tree = IdealSolverTree(roots, contract) }
            val run = try {
                fun read() = evaluate(box.mapValues { (key, span) -> AffineValue.input(key, span) },
                    intervalEvaluation = true, solverBox = tracked)
                if (tracked) IdealTrigOrigins.withTracking { read() } else read()
            } finally {
                // A concrete replay must not replace the captured symbolic tree.
                geometry.onIdealTree = null
            }
            val selected = tree.takeIf { run.report["status"].asString == "ideal_observed" }
            return IdealExecution(run.report, selected, run.guardCut)
        }

        fun record(span: RealInterval) = executeBox(mapOf(requireNotNull(name) to span), capture = true, tracked = true)

        fun query(span: RealInterval, tree: IdealSolverTree?, budget: IdealSolverBudget?, exhausted: Boolean): JsonObject {
            val parameter = requireNotNull(name)
            fun replay(point: Double): JsonObject? {
                if (steps >= maxSteps || point !in span.lower..span.upper) return null
                return evaluate(mapOf(parameter to point), false).report
            }
            val answer = when (solverName) {
                "dreal" -> checkIdealSolver(tree, parameter, span, requireNotNull(solver)["precision"].asDouble,
                    budget, exhausted, timing, ::replay)
                "mathsat" -> checkIdealMathSat(tree, parameter, span, exhausted, ::replay)
                else -> checkIdealRealSolver(requireNotNull(solverName), tree, parameter, span, exhausted,
                    budget, timing, ::replay)
            }
            if (answer.has("witness")) timing?.witness(steps)
            return answer
        }

        val early = if (program.has("idealSolverEarly")) {
            EarlyIdealSolver(requireNotNull(solver), requireNotNull(name), { steps < maxSteps }, ::record) {
                span, tree, budget -> query(span, tree, budget, exhausted = false)
            }
        } else null
        val paths = if (early == null && solverName in setOf("cvc5", "z3", "dreal")) IdealSolverRegions() else null
        var rootTree: IdealSolverTree? = null
        val coverage = coverIdealDomain(bounds, maxBoxes, hasSteps = { steps < maxSteps },
            spatial = program.has("idealCsgContract"), resolution = program["idealResolution"]?.asDouble) { box ->
            val root = boxes == 0 && box == bounds
            val execution = executeBox(box, capture = early != null || solverName == "dreal" && root)
            if (root && early == null) rootTree = execution.tree
            paths?.observe(root, box.values.single(), execution.report["status"].asString)
            early?.observe(box.values.single(), execution, boxes)
            execution.report
        }
        // Keep solver answers separate from the interval observations, including
        // real UNSAT answers that omit intermediate binary64 rounding.
        if (solver != null) {
            fun late(span: RealInterval, budget: IdealSolverBudget? = null): JsonObject {
                if (solverName == "dreal" && budget == null) {
                    val direct = query(span, rootTree, null, rootTree == null && steps >= maxSteps)
                    if (rootTree == null || direct["status"].asString != "unsupported") return direct
                }
                val recorded = if (steps < maxSteps) record(span) else null
                val exhausted = recorded == null || recorded.report["status"].asString == "budget_exhausted"
                return query(span, recorded?.tree, budget, exhausted)
            }
            val answer = early?.report()
                ?: paths?.search(solver, requireNotNull(name), { steps < maxSteps }, ::late)
                ?: late(bounds.values.single())
            timing?.attach(answer)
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
