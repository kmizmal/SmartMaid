package com.oyxdsg.smartmaid.entity.ai.bridge

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.Strictness
import com.oyxdsg.smartmaid.SmartMaid
import com.oyxdsg.smartmaid.entity.ai.script.ScriptTask
import java.math.BigDecimal
import java.util.UUID

/** Validate external data before selecting a maid or invoking command business logic. */
internal object MaidBridgeInput {
    private val json = GsonBuilder().setStrictness(Strictness.STRICT).create()
    private val flags = setOf("cancel_previous", "persist", "queue", "long_term")
    private val labels = setOf("group", "group_label")
    private val wsFields = setOf("id", "cmd", "params", "priority") + flags + labels

    fun parseObject(raw: String): JsonObject? = try {
        json.fromJson(raw, JsonElement::class.java)?.takeIf { it.isJsonObject }?.asJsonObject
    } catch (_: JsonParseException) {
        null
    }

    fun string(value: JsonElement?): String? =
        value?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    fun integer(value: JsonElement?): Int? = try {
        MaidAIBridge.decimalParam(value)?.intValueExact()
    } catch (_: ArithmeticException) {
        null
    }

    fun maidSelector(msg: JsonObject): String? {
        if (!msg.has("maid")) return ""
        val selector = string(msg.get("maid")) ?: return null
        if (selector.isBlank()) return ""
        return try {
            selector.takeIf { UUID.fromString(it).toString().equals(it, ignoreCase = true) }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun formCommand(raw: String, action: (JsonObject) -> MaidCommandResult): MaidCommandResult {
        val request = parseObject(raw) ?: return MaidCommandResult.fail("?", "请求必须是合法 JSON 对象")
        val id = string(request.get("id")) ?: "cmd-${UUID.randomUUID()}"
        return invoke(request, id, action)
    }

    fun wsCommand(msg: JsonObject, action: (String, JsonObject) -> MaidCommandResult): MaidCommandResult? {
        val outerId = string(msg.get("id"))?.takeIf { it.isNotBlank() }
        val request = if (msg.has("json")) {
            val embedded = string(msg.get("json"))?.let(::parseObject)
                ?: return outerId?.let { MaidCommandResult.fail(it, "json 必须是包含指令对象的字符串") }
            embedded
        } else JsonObject().apply { for (key in wsFields) msg.get(key)?.let { add(key, it) } }
        val correlation = string(request.get("id"))?.takeIf { it.isNotBlank() } ?: outerId
        val select = maidSelector(msg)
        val envelopeError = when {
            msg.has("id") && outerId == null -> "id 必须是非空字符串"
            select == null -> "maid 必须是 UUID 或空字符串"
            msg.has("json") && (wsFields - "id").any(msg::has) -> "json 和结构化指令字段不能同时使用"
            else -> null
        }
        if (envelopeError != null) return correlation?.let { MaidCommandResult.fail(it, envelopeError) }
        val error = commandError(request)
        if (error != null) return correlation?.let { MaidCommandResult.fail(it, error) }
        val id = correlation ?: "ws-${UUID.randomUUID()}"
        if (!request.has("id")) request.addProperty("id", id)
        return runCommand(id) { action(requireNotNull(select), request) }
    }

    private fun invoke(request: JsonObject, id: String, action: (JsonObject) -> MaidCommandResult): MaidCommandResult {
        commandError(request)?.let { return MaidCommandResult.fail(id, it) }
        if (!request.has("id")) request.addProperty("id", id)
        return runCommand(id) { action(request) }
    }

    private inline fun runCommand(id: String, action: () -> MaidCommandResult): MaidCommandResult = try {
        action()
    } catch (e: Exception) {
        SmartMaid.LOGGER.warn("女仆指令执行失败 ({})", e.javaClass.simpleName)
        MaidCommandResult.fail(id, "指令执行失败")
    }

    private fun commandError(request: JsonObject): String? {
        if (request.has("id") && string(request.get("id")).isNullOrBlank()) return "id 必须是非空字符串"
        for (key in flags) {
            if (request.has(key) && !boolean(request.get(key))) return "$key 必须是布尔值"
        }
        if (request.has("priority") && string(request.get("priority")) == null) return "priority 必须是字符串"
        for (key in labels) {
            val raw = request.get(key) ?: continue
            if (!raw.isJsonNull && string(raw) == null) return "$key 必须是字符串或 null"
        }
        val cmd = string(request.get("cmd")) ?: return "cmd 必须是字符串"
        val raw = request.get("params")
        if (raw != null && !raw.isJsonObject) return "params 必须是对象"
        return parameterError(cmd, raw?.asJsonObject ?: JsonObject())
    }

    internal fun validateCommandParameters(cmd: String, p: JsonObject): String? = parameterError(cmd, p)

    private fun parameterError(cmd: String, p: JsonObject): String? {
        fun optional(key: String, check: (JsonElement) -> Boolean): String? =
            p.get(key)?.takeUnless(check)?.let { "params.$key 格式无效" }
        fun requiredString(key: String): String? =
            if (string(p.get(key)).isNullOrBlank()) "params.$key 必须是非空字符串" else null
        fun number(key: String) = optional(key) { MaidAIBridge.decimalParam(it) != null }
        fun pos() = if (position(p.get("pos"))) null else "params.pos 必须是三个坐标分量"
        return when (cmd) {
            "status", "cancel", "feed", "store", "sit", "stop" -> null
            "queue" -> queueError(p)
            "script" -> ScriptTask.validate(p)
            "attack" -> number("range") ?: optional("target") { it.isJsonNull || string(it) != null }
            "guard" -> number("range") ?: optional("defensive", ::boolean)
            "eat" -> optional("item") { string(it) != null }
            "mine" -> optional("pos", ::position) ?: number("range") ?: number("count")
            "farm" -> pos() ?: number("range")
            "build" -> pos() ?: number("height") ?: optional("blocks") {
                it.isJsonArray && it.asJsonArray.size() > 0 && it.asJsonArray.all(::position)
            }
            "collect", "pickup" -> number("range")
            "craft_check", "craft", "smelt" -> requiredString("item") ?: number("count")
            "transfer" -> requiredString("from") ?: requiredString("to") ?: number("count")
            "chestopen", "move", "look", "break", "place", "use" -> pos()
            "chestput", "drop" -> number("count")
            "chesttake" -> number("count") ?: number("slot")
            "cheststore" -> pos() ?: number("count")
            "equip" -> requiredString("item")
            else -> "未知指令"
        }
    }

    private fun queueError(p: JsonObject): String? {
        fun optionalString(key: String) = !p.has(key) || string(p.get(key)) != null
        if (!optionalString("op") || !optionalString("id") || !optionalString("group")) return "队列字段 op/id/group 必须是字符串"
        if (p.has("kind") && string(p.get("kind"))?.uppercase() !in setOf("SHORT", "LONG")) return "params.kind 必须是 SHORT 或 LONG"
        if (p.has("long_term") && !boolean(p.get("long_term"))) return "params.long_term 必须是布尔值"
        if (p.has("to") && MaidAIBridge.decimalParam(p.get("to")) == null) return "params.to 必须是数字"
        val op = string(p.get("op")) ?: "query"
        return when (op) {
            "query", "cancelCurrent", "pauseCurrent", "clear" -> null
            "stopGroup" -> if (string(p.get("group")).isNullOrBlank()) "缺少 params.group" else null
            "setLongTerm", "promote", "stop", "remove", "moveUp", "move", "resume" ->
                if (string(p.get("id")).isNullOrBlank()) "缺少 params.id" else null
            else -> "未知队列操作"
        }
    }

    private fun boolean(value: JsonElement?) = value?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean } == true

    private fun position(value: JsonElement?): Boolean {
        val array = value?.takeIf { it.isJsonArray }?.asJsonArray ?: return false
        return array.size() == 3 && (0..2).all { i ->
            val coordinate = array.get(i)
            val text = string(coordinate)
            if (text != null) {
                if (text.startsWith('~')) text.drop(1).trim().let { it.isEmpty() || it.toIntOrNull() != null }
                else text.toIntOrNull() != null
            } else MaidAIBridge.decimalParam(coordinate)?.let { it >= MIN_COORD && it <= MAX_COORD } == true
        }
    }

    private val MIN_COORD = BigDecimal.valueOf(Int.MIN_VALUE.toLong())
    private val MAX_COORD = BigDecimal.valueOf(Int.MAX_VALUE.toLong())
}
