package io.github.oviron.flint.service

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/** Answers [method] when it is one of the log sinks' own actions; null for any other. */
internal fun ConcordLogSink.answer(id: String, method: String, data: JsonElement?): String? {
    val value = data?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
    val level = value?.takeIf { it.isNumber }?.asInt ?: ConcordLogSink.LEVEL_INFO
    var refusal = ""
    when (method) {
        "setLogFilePath" -> refusal = setLogFilePath(value?.asString.orEmpty())
        "setLogcatLevel" -> setLogcatLevel(level)
        "setFileLevel" -> setFileLevel(level)
        "setFileEnabled" -> setFileEnabled(value?.takeIf { it.isBoolean }?.asBoolean ?: false)
        "forwardHostLog" -> forward(data)
        else -> return null
    }
    return if (refusal.isEmpty()) {
        ConcordActionMapper.actionOk(id, method, JsonPrimitive(true))
    } else {
        ConcordActionMapper.actionError(id, method, refusal)
    }
}

private fun ConcordLogSink.forward(data: JsonElement?) {
    val obj = asObject(data) ?: return
    val tag = obj.get("tag")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } ?: "host"
    val payload = obj.get("payload")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
    // Matches Dart's LogLevel index (0=debug, 1=info, 2=warning, 3=error, 4=silent).
    // Logger.kt already wrote this line to logcat, so write to the file sink only.
    val level = obj.get("level")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 1
    writeHostLog(level, tag, payload)
}

private fun asObject(data: JsonElement?): JsonObject? = when {
    data == null -> null
    data.isJsonObject -> data.asJsonObject
    data.isJsonPrimitive && data.asJsonPrimitive.isString ->
        runCatching { JsonParser.parseString(data.asString) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
    else -> null
}
