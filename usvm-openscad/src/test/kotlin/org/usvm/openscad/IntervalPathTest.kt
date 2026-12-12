package org.usvm.openscad

import com.google.gson.JsonParser
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class IntervalPathTest {
    private val contact = """["op","<",["var","hole"],["var","outer"]]"""

    @Test
    fun `use narrowed paths for postconditions and assertions with independent dimensions`() {
        for (mode in listOf("interval", "taylor")) {
            for (atTop in listOf(false, true)) {
                val predicate = if (atTop) """["op","||",["op","<",["var","h"],["lit",8]],$contact]""" else contact
                for (assertion in listOf(false, true)) {
                    val goal = if (assertion) """["assert",$predicate,["lit",true]]""" else predicate
                    val program = JsonParser.parseString("""{
                        "inputs":{"h":[0],"outer":[0],"hole":[0],"w":[0]},
                        "continuousInputs":{"h":[4,8],"outer":[2.1,3],"hole":[1,2.1],"w":[10,20]},
                        "trigMode":"$mode","intervalMaxBoxes":1,"goal":$goal}""").asJsonObject
                    val report = CorpusMachine.analyze(program)
                    assertEquals("candidate", report["status"].asString, report.toString())
                    assertEquals(if (assertion) "assertion" else "postcondition", report["reason"].asString)
                    val inputs = report["inputs"].asJsonObject
                    assertEquals(2.1, inputs["hole"].asDouble)
                    assertEquals(2.1, inputs["outer"].asDouble)
                    assertEquals(if (atTop) 8.0 else 6.0, inputs["h"].asDouble)
                    assertEquals(15.0, inputs["w"].asDouble)
                    assertEquals(4, report["metrics"].asJsonObject["pointsChecked"].asInt)
                }
            }
        }
    }
}
