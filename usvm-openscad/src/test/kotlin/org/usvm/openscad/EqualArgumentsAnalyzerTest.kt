package org.usvm.openscad

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EqualArgumentsAnalyzerTest {
    private fun function(variant: String): ScadStatement.Function {
        val json = requireNotNull(javaClass.getResource("/getMinRad.$variant.peg.json")).readText()
        return assertIs(PegAstReader.read(json, PegAstReader.PARSER_REVISION).statements.single())
    }

    private fun analyze(
        function: ScadStatement.Function,
        first: LongRange = 1L..96L,
        second: LongRange = 9L..64L,
    ) = EqualArgumentsAnalyzer.analyze(ScadProgram(listOf(function)), function.name.name, first, second)

    @Test
    fun findsHistoricalViolationAndAcceptsCorrectionInTheSameDomain() {
        val buggy = function("buggy")
        val counterexample = assertIs<EqualArgumentsResult.Candidate>(analyze(buggy))
        assertTrue(counterexample.first in 1L..96L)
        assertTrue(counterexample.second in 9L..64L)
        assertEquals(counterexample.first, counterexample.second)
        assertEquals(0L, counterexample.result)
        assertEquals(buggy.body.position, counterexample.position)
        assertEquals(EqualArgumentsResult.NoViolation, analyze(function("fixed")))
    }

    @Test
    fun respectsBothCallerDomainsAndBindsTheFunctionByPosition() {
        val buggy = function("buggy")
        val renamed = buggy.copy(name = buggy.name.copy(name = "anotherFunction"))
        val result = assertIs<EqualArgumentsResult.Candidate>(analyze(renamed, -100L..-98L, -98L..-90L))
        assertEquals(-98L, result.first)
        assertEquals(-98L, result.second)
        assertEquals(EqualArgumentsResult.NoViolation, analyze(renamed, 1L..8L, 9L..64L))
    }

    @Test
    fun rejectsUnsupportedExpressionsRatherThanReturningAnUnconditionalResult() {
        val buggy = function("buggy")
        val unsupported = ScadExpression.Unsupported("FutureOp", buggy.body.position)
        val result = assertIs<EqualArgumentsResult.Unsupported>(analyze(buggy.copy(body = unsupported)))
        assertEquals(unsupported.position, result.position)
        assertTrue(result.reason.contains("FutureOp"))
    }

    @Test
    fun checksThatTheInputsAndIntermediateSubtractionsFitTheExactProfile() {
        val exact = 1L shl 53
        val buggy = function("buggy")
        assertIs<EqualArgumentsResult.Unsupported>(analyze(buggy, 0L..(exact + 1), 0L..1L))
        val bounds = -exact..exact
        assertIs<EqualArgumentsResult.Unsupported>(analyze(buggy, bounds, bounds))
        assertIs<EqualArgumentsResult.Candidate>(analyze(buggy, exact..exact, exact..exact))
    }

    @Test
    fun rejectsProgramsOutsideTheIsolatedFunctionProfile() {
        val fixed = function("fixed")
        val program = ScadProgram(listOf(fixed, ScadStatement.Unsupported("IncludeStatement", fixed.position)))
        assertIs<EqualArgumentsResult.Unsupported>(EqualArgumentsAnalyzer.analyze(program, "getMinRad", 1L..2L, 1L..2L))
        assertIs<EqualArgumentsResult.Unsupported>(analyze(fixed.copy(parameters = fixed.parameters.take(1))))
        assertIs<EqualArgumentsResult.Unsupported>(analyze(fixed.copy(parameters = List(2) { fixed.parameters[0] })))
    }
}
