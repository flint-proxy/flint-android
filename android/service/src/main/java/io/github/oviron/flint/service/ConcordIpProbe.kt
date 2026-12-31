package io.github.oviron.flint.service

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive

/** `probeCurrentProxyIp` on Concord: the address the traffic of a mode leaves by. */
internal class ConcordIpProbe(private val client: ConcordSessionClient) {
    fun run(
        id: String,
        rawData: JsonElement?,
        callback: (String?) -> Unit,
    ) {
        val modeHint = rawData
            ?.takeIf { it.isJsonPrimitive }
            ?.asString
            ?.trim()
            ?.lowercase()
            .orEmpty()
        when (modeHint) {
            "direct" -> sendOutboundIpProbe(id, "DIRECT", callback)
            "global" -> sendOutboundIpProbe(id, "GLOBAL", callback)
            "" -> resolveModeThenProbeAsync(id, callback)
            else -> resolveMatchTargetAsync(id, callback)
        }
    }

    private fun resolveModeThenProbeAsync(id: String, callback: (String?) -> Unit) {
        val req = ConcordActionMapper.buildRpc(
            client.nextId("general"),
            "probeCurrentProxyIp",
            "config.general",
            JsonObject(),
        )
        client.sendRpc(req) { raw ->
            val mode = raw
                .takeIf { ConcordActionMapper.extractRpcError(it) == null }
                ?.let(ConcordEventMapper::parseObject)
                ?.getAsJsonObject("result")
                ?.get("mode")
                ?.takeIf { it.isJsonPrimitive }
                ?.asString
                ?.trim()
                ?.lowercase()
            when (mode) {
                "direct" -> sendOutboundIpProbe(id, "DIRECT", callback)
                "global" -> sendOutboundIpProbe(id, "GLOBAL", callback)
                "rule" -> resolveMatchTargetAsync(id, callback)
                else -> callback(ConcordActionMapper.actionOk(id, "probeCurrentProxyIp", JsonPrimitive("")))
            }
        }
    }

    /**
     * Intentionally resolves only the top-level `MATCH` rule target (mirroring
     * `probe.go` in `libmihomo-android`): this probes the exit route, bypassing
     * narrower domain/IP rules. When `rule.list` fails or cannot be parsed,
     * returns an empty body so Dart falls back cleanly instead of showing REJECT.
     */
    private fun resolveMatchTargetAsync(id: String, callback: (String?) -> Unit) {
        val req = ConcordActionMapper.buildRpc(
            client.nextId("rule-list"),
            "probeCurrentProxyIp",
            "rule.list",
            JsonObject(),
        )
        client.sendRpc(req) { raw ->
            val rules = raw
                .takeIf { ConcordActionMapper.extractRpcError(it) == null }
                ?.let(ConcordEventMapper::parseObject)
                ?.get("result")
                ?.takeIf { it.isJsonObject }
                ?.asJsonObject
                ?.get("rules")
                ?.takeIf { it.isJsonArray }
                ?.asJsonArray
            if (rules == null) {
                callback(ConcordActionMapper.actionOk(id, "probeCurrentProxyIp", JsonPrimitive("")))
                return@sendRpc
            }
            val matchTarget = rules
                .asSequence()
                .mapNotNull { el -> el.takeIf { it.isJsonObject }?.asJsonObject }
                .firstOrNull { rule ->
                    rule.get("type")?.takeIf { it.isJsonPrimitive }?.asString.equals("MATCH", ignoreCase = true)
                }
                ?.get("target")
                ?.takeIf { it.isJsonPrimitive }
                ?.asString
                ?.takeIf { it.isNotBlank() }
            if (matchTarget == null || matchTarget.equals("REJECT", ignoreCase = true)) {
                callback(ConcordActionMapper.actionOk(id, "probeCurrentProxyIp", JsonPrimitive(REJECTED_PROBE_BODY)))
            } else {
                sendOutboundIpProbe(id, matchTarget, callback)
            }
        }
    }

    private fun sendOutboundIpProbe(
        id: String,
        target: String,
        callback: (String?) -> Unit,
    ) {
        val params = JsonObject().apply {
            addProperty("proxy", target)
            add("urls", JsonArray().apply { add(PROBE_URL) })
            addProperty("timeout", PROBE_TIMEOUT_MS)
        }
        val req = ConcordActionMapper.buildRpc(
            client.nextId("probe-ip"),
            "probeCurrentProxyIp",
            "probe.outboundIp",
            params,
        )
        client.sendRpc(req) { raw ->
            callback(ConcordActionMapper.actionOk(id, "probeCurrentProxyIp", JsonPrimitive(extractProbeBody(raw))))
        }
    }

    private fun extractProbeBody(raw: String): String {
        if (ConcordActionMapper.extractRpcError(raw) != null) return ""
        val result = ConcordEventMapper.parseObject(raw)?.getAsJsonObject("result") ?: return ""
        val err = result.get("error")?.takeIf { it.isJsonPrimitive }?.asString
        if (!err.isNullOrEmpty()) return ""
        return result.get("body")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
    }

    companion object {
        private const val PROBE_URL = "https://ipinfo.io/json"
        private const val PROBE_TIMEOUT_MS = 8_000L
        private const val REJECTED_PROBE_BODY = """{"status":"REJECT"}"""
    }
}
