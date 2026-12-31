package io.github.oviron.flint.service

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.oviron.flint.common.Logger

/** The warnings Concord answers `config.apply` and `core.lastWarnings` with. */
internal object ConcordWarnings {
    private const val MAX_LOGGED = 10

    // A server the core cannot run. It stays in its groups and fails; up to
    // v0.1.1-flint.4 the core took it out of them, under the first code.
    private val NODE_UNUSABLE = setOf("proxy_quarantined", "proxy_unavailable")

    /** Names of the servers the core cannot run, each once. */
    fun skippedNodes(rawRpcResponse: String): List<String> = of(rawRpcResponse)
        .filter { it.text("code") in NODE_UNUSABLE }
        .mapNotNull { it.get("subject")?.asObject()?.text("name") }
        .distinct()

    fun log(rawRpcResponse: String) {
        val warnings = of(rawRpcResponse)
        if (warnings.isEmpty()) return
        // Do not print raw warning messages: fields such as ss-config/vmess-config can include URLs with secrets.
        val summary = warnings.take(MAX_LOGGED).joinToString(", ") { warning ->
            listOfNotNull(warning.text("code"), warning.text("key"), warning.text("path"))
                .filter { it.isNotEmpty() }.joinToString(":").ifEmpty { "warning" }
        }
        val suffix = if (warnings.size > MAX_LOGGED) ", ..." else ""
        Logger.w("ConcordAdapter", "config.apply warnings (${warnings.size}): [$summary$suffix]")
    }

    private fun of(rawRpcResponse: String): List<JsonObject> =
        runCatching { JsonParser.parseString(rawRpcResponse) }.getOrNull()?.asObject()
            ?.get("result")?.asObject()
            ?.get("warnings")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.asObject() }.orEmpty()

    private fun JsonElement.asObject(): JsonObject? = takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.text(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive }?.asString
}
