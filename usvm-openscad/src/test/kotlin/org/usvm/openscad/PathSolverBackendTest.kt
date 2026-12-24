package org.usvm.openscad

import io.ksmt.KContext
import org.usvm.approximation.TheoryAnswer
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class PathSolverBackendTest {
    private fun fixture(command: String, test: KContext.(String) -> Unit) {
        if (File.separator != "/") return
        val script = Files.createTempFile("path solver ", ".sh").toFile()
        try {
            script.writeText("#!/bin/sh\n$command\n")
            assertTrue(script.setExecutable(true))
            KContext(simplificationMode = KContext.SimplificationMode.NO_SIMPLIFY).use { it.test(script.path) }
        } finally {
            script.delete()
        }
    }

    @Test
    fun unsatRequiresIndependentConfirmationForEveryBackend() = fixture("echo unsat") { script ->
        val x = mkConst("x", realSort)
        val inputs = mapOf("x" to x)
        val one = mkRealNum(1)
        for (name in listOf("cvc5", "z3", "dreal")) {
            val oracle = PathSolverBackend(name, script)
            val feasible = listOf(x eq one)
            val impossible = feasible + (x gt one)
            assertEquals(TheoryAnswer.UNKNOWN, oracle.check(this, feasible, inputs, 10.seconds).status, name)
            assertEquals(TheoryAnswer.UNSAT, oracle.check(this, impossible, inputs, 10.seconds).status, name)
            assertEquals(TheoryAnswer.UNKNOWN, oracle.check(this, impossible, inputs, Duration.ZERO).status, name)
        }
    }

    @Test
    fun dRealBoxesSupplyOnlyDeltaSatHints() = fixture(
        "echo 'delta-sat with delta = 1e-06'\necho 'v0 : [1, 2]'",
    ) { script ->
        val x = mkConst("x", realSort)
        val oracle = PathSolverBackend("dreal", script)
        val answer = oracle.check(this, listOf(x gt mkRealNum(0)), mapOf("width" to x), 10.seconds)
        assertEquals(TheoryAnswer.DELTA_SAT, answer.status)
        assertEquals(mapOf("width" to 1.5), answer.candidate)
    }

    @Test
    fun linkedParametersUseOneJointModel() = fixture("echo sat") { script ->
        val x = mkConst("x", realSort)
        val y = mkConst("y", realSort)
        val constraints = listOf((x + y) eq mkRealNum(3), x eq mkRealNum(1))
        val oracle = PathSolverBackend("cvc5", script)
        val answer = oracle.check(this, constraints, mapOf("width" to x, "depth" to y), 10.seconds)
        assertEquals(TheoryAnswer.SAT, answer.status)
        assertEquals(mapOf("width" to 1.0, "depth" to 2.0), answer.candidate)
    }

    @Test
    fun rationalCandidateRequiresACompleteGetValueReply() = fixture(
        "echo sat\nif grep -q 'get-value' ; then echo '((v0 (/ 1 4)))' ; fi",
    ) { script ->
        val x = mkConst("x", realSort)
        val oracle = PathSolverBackend("z3", script)
        val constraints = listOf(x gt mkRealNum(0))
        val inputs = mapOf("width" to x)
        val answer = oracle.check(this, constraints, inputs, 10.seconds)
        assertEquals(TheoryAnswer.SAT, answer.status)
        assertEquals(mapOf("width" to 0.25), answer.candidate)
        File(script).writeText("#!/bin/sh\necho sat\n")
        val incomplete = oracle.check(this, constraints, inputs, 10.seconds)
        assertEquals(TheoryAnswer.UNKNOWN, incomplete.status)
        assertTrue(incomplete.candidate.isEmpty())
    }
}
