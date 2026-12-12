package org.usvm.openscad

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SharedBindingsTest {
    private fun checkBoth(source: String, expected: String = "no_violation") {
        val ir = JsonParser.parseString(source).asJsonObject
        val baseline = CorpusMachine.analyze(ir)
        assertEquals(expected, baseline["status"].asString)
        ir.addProperty("shareBindings", true)
        assertEquals(baseline, CorpusMachine.analyze(ir))
        ir.addProperty("shareBindings", "true")
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(ir) }
    }

    @Test
    fun closureKeepsLexicalSnapshotAndReadsDynamicCallerOnEachPath() {
        checkBoth("""{
            "inputs":{"x":[0,1,2]},
            "functions":{"f":{"params":[],"body":["op","+",["var","n"],["dynamic","${'$'}value"]]}},
            "goal":["let",[["n",["lit",4]],["f",["closure","f"]],["n",["lit",5]],
                           ["${'$'}value",["if",["var","x"],["lit",2],["lit",1]]]],
                ["op","==",["invoke",["var","f"],[]],["op","+",["lit",4],["var","${'$'}value"]]]]
        }""")
    }

    @Test
    fun defaultsRunEvenWhenOverriddenAndFormalsDoNotLeak() {
        checkBoth("""{
            "inputs":{"x":[0,1]},
            "functions":{"f":{"params":[["a",["assert",["var","x"],["lit",2]]]],"body":["var","a"]}},
            "goal":["call","f",[["a",["lit",3]]]]
        }""", "candidate")
    }

    @Test
    fun fileSlotsRemainPathLocalAndIterationRestoresTheCaller() {
        checkBoth("""{
            "inputs":{"x":[0,1]},
            "goal":["file",[["$#global:n",["if",["var","x"],["lit",1],["lit",0]]]],
              ["let",[["i",["lit",4]],["xs",["for","i",["lit",[2,3]],["var","i"]]]],
                ["op","==",["vec",["var","$#global:n"],["var","i"],["var","xs"]],
                           ["vec",["var","x"],["lit",4],["lit",[2,3]]]]]]
        }""")
    }
}
