package com.oyxdsg.smartmaid.entity.ai.bridge

import com.google.gson.JsonParser
import com.oyxdsg.smartmaid.network.ModNetworking
import com.oyxdsg.smartmaid.entity.SmartMaidEntity
import com.oyxdsg.smartmaid.entity.ai.maidtask.MaidAITask
import com.oyxdsg.smartmaid.entity.ai.script.ScriptTask
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MaidBridgeInputTest {
    private class SuspendProbe : MaidAITask("suspend-probe") {
        var suspends = 0
        override fun canStart(maid: SmartMaidEntity) = true
        override fun start(maid: SmartMaidEntity) = Unit
        override fun tick(maid: SmartMaidEntity) = Unit
        override fun isDone() = false
        override fun result() = "ok"
        override fun onSuspend() { suspends++ }
    }

    @Test
    fun `suspending a script propagates to its active subtask`() {
        val script = ScriptTask(com.google.gson.JsonObject())
        val subtask = SuspendProbe()
        val current = ScriptTask::class.java.getDeclaredField("current").apply { isAccessible = true }
        current.set(script, subtask)

        script.onSuspend()

        assertEquals(1, subtask.suspends)
    }
    @Test
    fun `invalid form fields do not reach the command handler and later commands still run`() {
        var calls = 0
        fun dispatch(json: String) = JsonParser.parseString(MaidAIBridge.withCommandInput(json) { request ->
            calls++
            MaidCommandResult.ok(request.get("id").asString, "done", "queried", null)
        }.toJson()).asJsonObject

        for (json in listOf(
            """{"id":"form","cmd":"status","params":null}""",
            """{"id":"form","cmd":"collect","params":{"range":"8"}}""",
            """{"id":"form","cmd":"status","queue":"true"}""",
            """{"id":"form","cmd":"status","priority":1}""",
            """{"id":"form","cmd":"queue","params":{"long_term":1}}""",
            """{"id":"form","cmd":"unrecognized"}""",
            """{"id":"form","cmd":"move","params":{"pos":[1,null,3]}}""",
            """{"id":"form","cmd":"build","params":{"pos":[0,0,0],"blocks":[[0,0,0],[1,2]]}}""",
            """{"id":"form","cmd":"move","params":{"pos":[1,2,3,4]}}""",
            """{"id":"form","cmd":"queue","params":{"op":"remove","kind":"other","id":"item"}}""",
            """{"id":"form","cmd":"script","params":{"steps":[false]}}""",
        )) {
            val reply = dispatch(json)
            assertFalse(reply.get("ok").asBoolean, json)
            assertEquals("form", reply.get("id").asString)
            assertEquals("failed", reply.get("state").asString)
            assertEquals("rejected", reply.get("step").asString)
            assertTrue(reply.getAsJsonObject("result").has("error"))
        }
        assertEquals(0, calls)
        assertTrue(dispatch("""{"id":"form","cmd":"status"}""").get("ok").asBoolean)
        assertTrue(dispatch("""{"id":"form","cmd":"move","params":{"pos":["~","~5","-64"]},"group":null}""").get("ok").asBoolean)
        assertEquals(2, calls)
    }

    @Test
    fun `id-less form commands receive distinct correlation ids`() {
        fun dispatch() = MaidAIBridge.withCommandInput("""{"cmd":"status"}""") { request ->
            MaidCommandResult.ok(request.get("id").asString, "done", "queried", null)
        }.id

        assertNotEquals(dispatch(), dispatch())
    }

    @Test
    fun `id-less websocket commands receive distinct correlation ids`() {
        fun dispatch() = MaidBridgeInput.wsCommand(JsonParser.parseString("""{"type":"command","cmd":"status"}""").asJsonObject) { _, request ->
            MaidCommandResult.ok(request.get("id").asString, "done", "queried", null)
        }!!.id

        assertNotEquals(dispatch(), dispatch())
    }

    @Test
    fun `menu parser rejects malformed JSON rather than normalizing it`() {
        assertNull(ModNetworking.parseParams("{cmd:'status'}"))
        assertNull(ModNetworking.parseParams("{\"cmd\":\"status\"} trailing"))
        assertNotNull(ModNetworking.parseParams("{\"cmd\":\"status\"}"))
    }

    @Test
    fun `resolved script step arguments use strict command parameter validation`() {
        val invalid = com.google.gson.JsonObject().apply { addProperty("defensive", "true") }
        assertNotNull(MaidBridgeInput.validateCommandParameters("guard", invalid))
        val valid = com.google.gson.JsonObject().apply { addProperty("defensive", true) }
        assertNull(MaidBridgeInput.validateCommandParameters("guard", valid))
    }

    @Test
    fun `structured and legacy websocket commands use the same validation before dispatch`() {
        var calls = 0
        fun dispatch(json: String) = MaidBridgeInput.wsCommand(JsonParser.parseString(json).asJsonObject) { maid, request ->
            calls++
            assertEquals("", maid)
            MaidCommandResult.ok(request.get("id").asString, "done", "queried", null)
        }
        val bad = listOf(
            """{"type":"command","id":"q","cmd":"status","maid":{},"params":{}}""",
            """{"type":"command","id":"q","cmd":"status","maid":"not-a-uuid"}""",
            """{"type":"command","id":"q","cmd":"status","params":null}""",
            """{"type":"command","id":"q","json":true}""",
            """{"type":"command","id":"q","json":"{\"cmd\":\"status\",\"params\":null}"}""",
        )
        for (json in bad) {
            val result = JsonParser.parseString(requireNotNull(dispatch(json)).toJson()).asJsonObject
            assertEquals("q", result.get("id").asString)
            assertFalse(result.get("ok").asBoolean)
            assertEquals("rejected", result.get("step").asString)
        }
        assertNull(dispatch("""{"type":"command","id":[],"cmd":"status"}"""))
        assertNull(dispatch("""{"type":"command","json":"[]"}"""))
        assertEquals(0, calls)
        assertNotNull(dispatch("""{"type":"command","cmd":"status","id":"q"}"""))
        assertNotNull(dispatch("""{"type":"command","json":"{\"cmd\":\"status\",\"id\":\"q\"}"}"""))
        assertEquals(2, calls)
    }

    @Test
    fun `strict JSON rejects nonobjects and nonstandard syntax`() {
        for (raw in listOf("null", "[]", "{cmd:'status'}", "{} {}")) {
            val rejected = MaidAIBridge.withCommandInput(raw) { error("must not dispatch") }
            assertFalse(JsonParser.parseString(rejected.toJson()).asJsonObject.get("ok").asBoolean)
        }
    }
}
