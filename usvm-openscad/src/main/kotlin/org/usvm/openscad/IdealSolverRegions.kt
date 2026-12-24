package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** Bound the whole path search, including retries, instead of granting five seconds to each leaf. */
internal class IdealSolverBudget {
    private val start = System.nanoTime()
    fun remaining() = 5.seconds - (System.nanoTime() - start).nanoseconds
}

/**
 * A successful interval execution returns one tree valid on its whole input span.
 * Retain only these guards, not the trees (which can be large). The coverage walk
 * visits children left to right. If an already observed region is subdivided for
 * a spatial proof, its descendants need no further solver queries.
 */
internal class IdealSolverRegions {
    private val guards = mutableListOf<RealInterval>()
    private var split = false

    fun observe(root: Boolean, domain: RealInterval, status: String) {
        if (root) {
            split = status == "refine"
        } else if (split && status == "ideal_observed" &&
            (guards.isEmpty() || domain.lower > guards.last().upper)) {
            guards.add(domain)
        }
    }

    fun search(
        solver: JsonObject, parameter: String, hasSteps: () -> Boolean,
        query: (RealInterval, IdealSolverBudget) -> JsonObject,
    ): JsonObject? {
        if (guards.isEmpty()) return null
        val budget = IdealSolverBudget()
        val regions = JsonArray()
        val result = JsonObject().apply {
            add("solver", solver["solver"])
            solver["precision"]?.let { add("precision", it) }
            addProperty("parameter", parameter)
            addProperty("regionsAvailable", guards.size)
            add("regions", regions)
        }
        var checks = 0
        var stopped = false
        for (domain in guards) {
            if (!hasSteps() || !budget.remaining().isPositive()) {
                stopped = true
                break
            }
            val answer = query(domain, budget)
            checks += answer["checks"]?.asInt ?: 0
            answer.add("domain", JsonArray().apply { add(domain.lower); add(domain.upper) })
            regions.add(answer)
            if (answer.has("witness")) {
                for (key in listOf("status", "reason", "witness", "observation", "point")) {
                    result.add(key, answer[key])
                }
                break
            }
        }
        result.addProperty("checks", checks)
        if (!result.has("witness")) {
            // Even a complete partition of binary64 has gaps over the reals.
            // Never promote a local UNSAT to a statement over the original domain.
            result.addProperty("status", "unknown")
            result.addProperty("reason", if (stopped) "Path query budget exhausted"
                else "No confirmed violation in the observed path regions")
        }
        return result
    }
}
