package io.github.oviron.flint.service

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure Kotlin translator between Flint's `Action` wire format
 * (`{"id": "...", "method": "...", "data": ...}`) and Concord's JSON-RPC 2.0
 * protocol (`schema/api.json`). Uses Gson so every mapping is unit-tested
 * directly on the JVM.
 */
@Suppress("TooManyFunctions")
object ConcordActionMapper {
    data class RpcRequest(
        val id: String,
        val actionMethod: String,
        val rpcMethod: String,
        val jsonRpc: String,
        // What the core is asked under. The id of an action is the caller's: it
        // may be empty or used twice at once.
        val rpcId: String = id,
    )

    private val rpcCounter = AtomicLong()

    data class ProxiesTranslation(
        val proxiesJson: String,
        val order: List<String>,
    )

    /**
     * Converts a Flint `Action` JSON string into a JSON-RPC 2.0 request matching
     * `concord/schema/api.json`. Returns `null` for actions handled locally by
     * [ConcordAdapter] or with no direct Concord RPC target.
     */
    @Suppress("CyclomaticComplexMethod")
    fun toJsonRpc(actionJson: String, defaultConfigPath: String = ""): RpcRequest? {
        val action = parseObject(actionJson) ?: return null
        val id = action.stringOrEmpty("id")
        val method = action.stringOrEmpty("method")
        val rawData = action.get("data")?.takeUnless { it.isJsonNull }

        val mapped: Pair<String, JsonObject>? = when (method) {
            "initClash" -> "core.init" to mapInitParams(rawData)
            "setupConfig" -> "config.apply" to mapSetupParams(rawData, defaultConfigPath)
            "updateConfig" -> "config.patch" to mapUpdateParams(rawData)
            "validateConfig" -> "config.validate" to mapValidateConfigParams(rawData)
            "validateFilter" -> "validate.filters" to mapValidateFilterParams(rawData)
            "getConfig" -> "profile.inspect" to mapGetConfigParams(rawData)
            "getProxies" -> "proxy.groups" to JsonObject()
            "changeProxy" -> "proxy.select" to mapChangeProxyParams(rawData)
            "testDelay" -> "delay.test" to mapDelayTestParams(rawData)
            "testGroups" -> "delay.runGroups" to mapDelayRunParams(rawData, "groups")
            "startListener" -> "engine.start" to JsonObject()
            "stopListener", "shutdown" -> "engine.stop" to JsonObject()
            "resetTraffic" -> "traffic.reset" to JsonObject()
            "resetConnections" -> "network.reset" to JsonObject()
            "closeConnection" -> "connection.close" to mapCloseConnectionParams(rawData)
            "closeAllConnections" -> "connection.close" to JsonObject().apply { addProperty("all", true) }
            "getMemory" -> "core.stats" to JsonObject()
            "queryExternalProviders" -> "provider.list" to JsonObject()
            "getExternalProvider" -> "provider.get" to mapProviderNameParams(rawData)
            "updateExternalProvider" -> "provider.update" to mapProviderNameParams(rawData)
            "sideLoadExternalProvider" -> "provider.sideLoad" to mapSideLoadParams(rawData)
            "updateGeoDatabases" -> "geo.updateUsed" to JsonObject()
            "crash" -> "debug.crash" to JsonObject()
            else -> null
        }

        val (rpcMethod, params) = mapped ?: return null
        return buildRpc(id, method, rpcMethod, params, rpcId = "$id~${rpcCounter.incrementAndGet()}")
    }

    /**
     * Why the payload of [method] is not one the core may be sent, null when
     * it is: what is read leniently here would do something nobody asked for.
     */
    fun payloadRefusal(method: String, rawData: JsonElement?): String? {
        if (method !in OBJECT_ACTIONS) return null
        val src = when {
            rawData == null -> null
            rawData.isJsonObject -> rawData.asJsonObject
            rawData.isJsonPrimitive && rawData.asJsonPrimitive.isString -> parseObject(rawData.asString)
            else -> null
        } ?: return "$method: not an object"
        val wrong = when (method) {
            // An absent name must not pass for an empty one, which lets go of the pick.
            "changeProxy" -> listOf("group-name", PROXY_NAME).firstOrNull { !src.isText(it) }
            "testGroups" -> "group-names".takeUnless { src.get(it)?.isJsonArray == true }
            "setupConfig", "updateConfig" -> GENERATION.takeUnless { src.get(it).isAbsentOrWhole() }
            else -> null
        } ?: "timeout".takeUnless { src.get(it).isAbsentOrWhole() }
        return wrong?.let { "$method: no valid $it" }
    }

    private fun JsonObject.isText(key: String): Boolean =
        get(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive?.isString == true

    private fun JsonElement?.isAbsentOrWhole(): Boolean =
        this == null || isJsonNull ||
            (isJsonPrimitive && asJsonPrimitive.isNumber && runCatching { asBigDecimal.longValueExact() }.isSuccess)

    /** As [payloadRefusal], of the params a quickSetup starts the core with. */
    fun initRefusal(params: JsonElement?): String? = when {
        params?.isJsonObject != true -> "initClash: not an object"
        !params.asJsonObject.get("version").isAbsentOrWhole() -> "initClash: no valid version"
        else -> null
    }

    /** Whether the core never got the request or its answer was lost; an answer of its own is not that. */
    fun isTransportError(rpcResponseJson: String): Boolean =
        parseObject(rpcResponseJson)?.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("code")?.takeIf { it.isJsonPrimitive }?.asInt == TRANSPORT_ERROR

    fun buildRpc(
        id: String,
        actionMethod: String,
        rpcMethod: String,
        params: JsonObject,
        rpcId: String = id,
    ): RpcRequest {
        val rpc = JsonObject().apply {
            addProperty("jsonrpc", "2.0")
            addProperty("id", rpcId)
            addProperty("method", rpcMethod)
            add("params", params)
        }.toString()
        return RpcRequest(
            id = id,
            actionMethod = actionMethod,
            rpcMethod = rpcMethod,
            jsonRpc = rpc,
            rpcId = rpcId,
        )
    }

    fun buildTunStartParams(
        handle: Long,
        mtu: Int,
        address: String,
        dns: String,
    ): JsonObject = JsonObject().apply {
        add(
            "source",
            JsonObject().apply {
                addProperty("kind", "inherited")
                addProperty("handle", handle)
            },
        )
        addProperty("mtu", mtu)
        add("address", splitCsvToJsonArray(address))
        add("dns", splitCsvToJsonArray(dns))
    }

    fun buildNetworkUpdateParams(dns: String): JsonObject = JsonObject().apply {
        add("dnsServers", splitCsvToJsonArray(dns))
        addProperty("interfaceChanged", false)
    }

    // Without dnsServers the core keeps the ones it has; it closes every
    // connection and the nodes' sessions, and tests its groups again.
    fun buildNetworkChangedParams(): JsonObject = JsonObject().apply {
        addProperty("interfaceChanged", true)
    }

    fun buildTrafficWatchParams(): JsonObject = JsonObject()

    /** How long to wait for the answer of [actionMethod]; null for the usual time. */
    fun timeoutSeconds(actionMethod: String): Long? = when (actionMethod) {
        "updateGeoDatabases", "updateExternalProvider" -> DOWNLOAD_TIMEOUT_SECONDS
        "setupConfig", "updateConfig" -> CONFIG_TIMEOUT_SECONDS
        else -> null
    }

    /**
     * Wraps a JSON-RPC 2.0 response into Flint's `ActionResult` envelope
     * (`{"id": "...", "method": "...", "code": 0|-1, "data": ...}`).
     *
     * When [request.actionMethod] is `getProxies`, [onGroupOrder] receives the
     * declared group order so `queryProxyGroupOrder` can return it verbatim.
     */
    @Suppress("CyclomaticComplexMethod")
    fun fromJsonRpcResponse(
        request: RpcRequest,
        rpcResponseJson: String,
        onGroupOrder: ((List<String>) -> Unit)? = null,
    ): String {
        val resp = parseObject(rpcResponseJson)
            ?: return actionError(request.id, request.actionMethod, "invalid JSON-RPC response from concord")
        val error = resp.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
        if (error != null) {
            val message = error.stringOrDefault("message", "concord RPC error")
            return when (request.actionMethod) {
                "initClash", "startListener", "stopListener", "shutdown",
                "resetConnections", "closeConnection", "closeAllConnections",
                -> actionEnvelope(request.id, request.actionMethod, -1, JsonPrimitive(false))
                // Why not is the answer itself, as on mihomo.
                "setupConfig", "updateConfig" -> actionOk(request.id, request.actionMethod, JsonPrimitive(message))
                "testDelay" -> actionEnvelope(request.id, request.actionMethod, -1, JsonPrimitive(-1))
                "getMemory" -> actionEnvelope(request.id, request.actionMethod, -1, JsonPrimitive("0"))
                "queryExternalProviders" -> actionEnvelope(request.id, request.actionMethod, -1, JsonPrimitive("[]"))
                "getExternalProvider" -> actionOk(request.id, request.actionMethod, JsonPrimitive(""))
                "crash" -> actionEnvelope(request.id, request.actionMethod, -1, JsonPrimitive(false))
                "updateGeoDatabases" -> actionError(request.id, request.actionMethod, geoUpdateError(error, message))
                else -> actionError(request.id, request.actionMethod, message)
            }
        }
        val result = resp.get("result")
        return when (request.actionMethod) {
            "initClash", "startListener", "stopListener", "shutdown",
            "resetConnections", "closeConnection", "closeAllConnections",
            -> actionOk(request.id, request.actionMethod, JsonPrimitive(true))

            "setupConfig", "updateConfig", "changeProxy" ->
                actionOk(request.id, request.actionMethod, JsonPrimitive(""))

            "validateConfig", "validateFilter" -> {
                val issues = result?.takeIf { it.isJsonObject }?.asJsonObject?.get("issues")
                if (issues == null || !issues.isJsonArray) {
                    actionError(request.id, request.actionMethod, "invalid validation response from concord")
                } else {
                    actionOk(request.id, request.actionMethod, JsonPrimitive(issuesMessage(result)))
                }
            }

            "getProxies" -> mapProxiesResponse(request, result, onGroupOrder)

            "testDelay" -> {
                val value = result?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("value")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt
                actionOk(request.id, request.actionMethod, JsonPrimitive(ConcordEventMapper.toDelay(value)))
            }

            "getMemory" -> {
                val rss = result?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("rss")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                    ?.let { runCatching { it.asLong }.getOrNull() } ?: 0L
                actionOk(request.id, request.actionMethod, JsonPrimitive(rss.toString()))
            }

            "getConfig" -> mapGetConfigResponse(request, result)

            "resetTraffic" -> actionOk(request.id, request.actionMethod, JsonPrimitive(true))

            "updateExternalProvider", "sideLoadExternalProvider" ->
                actionOk(request.id, request.actionMethod, JsonPrimitive(""))

            "queryExternalProviders" ->
                actionOk(request.id, request.actionMethod, JsonPrimitive(translateProvidersArray(result)))

            "getExternalProvider" -> {
                val obj = result?.takeIf { it.isJsonObject }?.asJsonObject
                val payload = if (obj != null) translateExternalProvider(obj).toString() else ""
                actionOk(request.id, request.actionMethod, JsonPrimitive(payload))
            }

            "updateGeoDatabases" -> mapGeoUpdateResponse(request, result)

            "testGroups" -> actionOk(request.id, request.actionMethod, JsonPrimitive("[]"))

            else -> {
                val data = when {
                    result == null || result.isJsonNull -> JsonPrimitive("")
                    result.isJsonPrimitive -> result
                    else -> JsonPrimitive(result.toString())
                }
                actionOk(request.id, request.actionMethod, data)
            }
        }
    }

    // Concord up to v0.1.1-flint.1 has no such method, and stays on the phone
    // until the person updates it.
    private fun geoUpdateError(error: JsonObject, message: String): String =
        if (isMethodNotFound(error)) CORE_TOO_OLD else message

    /** Whether the core answered that it has no such method: it is older than the app. */
    fun isMethodNotFound(rpcResponseJson: String): Boolean =
        parseObject(rpcResponseJson)?.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.let(::isMethodNotFound) ?: false

    private fun isMethodNotFound(error: JsonObject): Boolean =
        error.get("code")?.takeIf { it.isJsonPrimitive }?.asInt == METHOD_NOT_FOUND

    // The results as they come: the app takes anything but a list for success.
    private fun mapGeoUpdateResponse(request: RpcRequest, result: JsonElement?): String {
        val files = result?.takeIf { it.isJsonObject }?.asJsonObject?.get("files")?.takeIf { it.isJsonArray }
        val valid = files?.asJsonArray?.all {
            it.isJsonObject && it.asJsonObject.has("type") && it.asJsonObject.has("updated")
        }
        return if (files != null && valid == true) {
            actionOk(request.id, request.actionMethod, files)
        } else {
            actionError(request.id, request.actionMethod, "invalid geo update response from concord")
        }
    }

    /**
     * Translates Concord's `ProxyGroups` (`{order, groups, nodes}`) into
     * mihomo's `/proxies` JSON object (`{"proxies": {"<name>": {...}}}`).
     */
    fun translateProxyGroups(result: JsonElement?): ProxiesTranslation {
        val obj = result?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return ProxiesTranslation("""{"proxies":{}}""", emptyList())
        val order = obj.get("order")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { el -> el.isJsonPrimitive }?.asString }
            .orEmpty()
        val proxies = JsonObject()
        obj.get("nodes")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
            val node = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val name = node.stringOrEmpty("name")
            if (name.isEmpty()) return@forEach
            proxies.add(
                name,
                JsonObject().apply {
                    addProperty("name", name)
                    addProperty("type", node.stringOrEmpty("type"))
                    node.get("provider")?.takeUnless { it.isJsonNull }?.let { add("provider-name", it) }
                },
            )
        }
        val ownGlobal = builtinGlobal(obj, order)
        obj.get("groups")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
            val grp = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val name = grp.stringOrEmpty("name")
            if (name.isNotEmpty()) proxies.add(name, translateGroup(grp, name, shown = ownGlobal && name == GLOBAL))
        }
        val root = JsonObject().apply { add("proxies", proxies) }
        return ProxiesTranslation(root.toString(), if (ownGlobal) order.drop(1) else order)
    }

    // [shown]: whatever Concord says of it, the app decides when it is seen.
    private fun translateGroup(grp: JsonObject, name: String, shown: Boolean) = JsonObject().apply {
        val hidden = grp.get("hidden")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
        addProperty("name", name)
        addProperty("type", normalizeGroupType(grp.stringOrEmpty("type")))
        grp.get("now")?.takeUnless { it.isJsonNull }?.let { add("now", it) }
        add("all", grp.get("all")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray())
        addProperty("hidden", hidden && !shown)
        addProperty("icon", grp.stringOrEmpty("icon"))
        addProperty("testUrl", grp.stringOrEmpty("testUrl"))
        grp.get("expectedStatus")?.takeUnless { it.isJsonNull }?.let { add("expectedStatus", it) }
        grp.get("fixed")?.takeUnless { it.isJsonNull }?.let { add("fixed", it) }
    }

    // The GLOBAL Concord makes itself: hidden, and first. mihomo names only the
    // groups of the profile, and the app puts its GLOBAL after them.
    private fun builtinGlobal(groups: JsonObject, order: List<String>): Boolean =
        order.firstOrNull() == GLOBAL && groups.getAsJsonArray("groups").orEmpty().any {
            it.isJsonObject && it.asJsonObject.stringOrEmpty("name") == GLOBAL &&
                it.asJsonObject.get("hidden")?.takeIf { hidden -> hidden.isJsonPrimitive }?.asBoolean == true
        }

    private fun JsonArray?.orEmpty(): List<JsonElement> = this?.toList() ?: emptyList()

    /** Extracts a human-readable error message from a JSON-RPC response, or null on success. */
    fun extractRpcError(rpcResponseJson: String): String? {
        val resp = parseObject(rpcResponseJson) ?: return "invalid JSON-RPC response from concord"
        val error = resp.get("error")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return error.stringOrDefault("message", "concord RPC error")
    }

    fun actionOk(id: String, method: String, data: JsonElement = JsonPrimitive("")): String =
        actionEnvelope(id, method, 0, data)

    fun actionError(id: String, method: String, message: String): String =
        actionEnvelope(id, method, -1, JsonPrimitive(message))

    fun actionEnvelope(id: String, method: String, code: Int, data: JsonElement): String =
        JsonObject().apply {
            addProperty("id", id)
            addProperty("method", method)
            addProperty("code", code)
            add("data", data)
        }.toString()

    internal fun mapInitParams(rawData: JsonElement?): JsonObject {
        val src = asObject(rawData)
        return JsonObject().apply {
            val home = src.stringOrDefault("home-dir", src.stringOrEmpty("home"))
            addProperty("home", home)
            val sdk = listOf("version", "sdkInt").firstNotNullOfOrNull { key ->
                src.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt
            }
            if (sdk != null) addProperty("sdkInt", sdk)
        }
    }

    internal fun mapSetupParams(rawData: JsonElement?, defaultConfigPath: String = ""): JsonObject {
        val src = asObject(rawData)
        val selection = src.get("selected-map")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: src.get("selection")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: JsonObject()
        val testUrl = src.stringOrDefault("test-url", src.stringOrEmpty("testUrl"))
        val explicitPath = src.stringOrEmpty("path")
        val configPath = explicitPath.ifEmpty { defaultConfigPath }
        val setup = JsonObject().apply {
            add("selection", selection)
            add(
                "options",
                JsonObject().apply {
                    addProperty("testUrl", testUrl)
                },
            )
        }
        return JsonObject().apply {
            if (configPath.isNotEmpty()) {
                setup.addProperty("path", configPath)
                add("source", JsonObject().apply { add("whole", setup) })
            } else {
                add("source", JsonObject().apply { add("replay", JsonObject()) })
            }
            // As mihomo does. Left to itself Concord would run its built-in config
            // instead, which refuses every connection.
            addProperty("keepOnReject", true)
            copyGeneration(src)
        }
    }

    private fun mapUpdateParams(rawData: JsonElement?): JsonObject {
        val src = asObject(rawData)
        return JsonObject().apply {
            copyInt(src, "mixed-port", "mixedPort")
            copyBool(src, "allow-lan", "allowLan")
            copyString(src, "find-process-mode", "findProcessMode")
            copyString(src, "mode", "mode")
            copyString(src, "log-level", "logLevel")
            copyBool(src, "ipv6", "ipv6")
            copyBool(src, "tcp-concurrent", "tcpConcurrent")
            copyGeneration(src)
        }
    }

    private fun JsonObject.copyGeneration(src: JsonObject) {
        val el = src.get("generation") ?: return
        if (el.isJsonPrimitive && el.asJsonPrimitive.isNumber) {
            val gen = runCatching { el.asLong }.getOrNull()
            if (gen != null && gen > 0L) addProperty("generation", gen)
        }
    }

    private fun mapValidateConfigParams(rawData: JsonElement?): JsonObject {
        val path = asString(rawData)
        return JsonObject().apply {
            add("profile", JsonObject().apply { addProperty("path", path) })
        }
    }

    private fun mapValidateFilterParams(rawData: JsonElement?): JsonObject {
        val filter = asString(rawData)
        return JsonObject().apply {
            add("filters", JsonArray().apply { add(filter) })
        }
    }

    private fun mapGetConfigParams(rawData: JsonElement?): JsonObject {
        val path = asString(rawData)
        return JsonObject().apply {
            add("profile", JsonObject().apply { addProperty("path", path) })
            addProperty("full", true)
        }
    }

    private fun mapChangeProxyParams(rawData: JsonElement?): JsonObject {
        val src = asObject(rawData)
        return JsonObject().apply {
            addProperty("group", src.stringOrDefault("group-name", src.stringOrEmpty("group")))
            addProperty("proxy", src.stringOrDefault("proxy-name", src.stringOrEmpty("proxy")))
        }
    }

    private fun mapDelayTestParams(rawData: JsonElement?): JsonObject {
        val src = asObject(rawData)
        return JsonObject().apply {
            addProperty("proxy", src.stringOrDefault("proxy-name", src.stringOrEmpty("proxy")))
            val url = src.stringOrDefault("test-url", src.stringOrEmpty("url"))
            if (url.isNotEmpty()) addProperty("url", url)
            val timeout = src.get("timeout")?.takeIf { it.isJsonPrimitive }?.asLong
            if (timeout != null && timeout > 0L) addProperty("timeout", timeout)
        }
    }

    /**
     * What an older Concord, one without `delay.runGroups`, is asked instead:
     * a `delay.run` for each URL. It answers under the names it is given, so
     * [groups] (its `proxy.groups`) are opened down to their servers, each
     * tested at the URL of the group that holds it: that is where the app
     * looks for the delay of a server and of every group that leads to it.
     */
    internal fun delayRunsOfGroups(nextId: () -> String, rawData: JsonElement?, groups: JsonElement?): List<RpcRequest> {
        val src = mapDelayRunParams(rawData, "groups")
        val known = groups?.takeIf { it.isJsonObject }?.asJsonObject?.getAsJsonArray("groups").orEmpty()
            .mapNotNull { it.takeIf { el -> el.isJsonObject }?.asJsonObject }
            .associateBy { it.stringOrEmpty("name") }
        val shared = src.stringOrEmpty("url")
        val byUrl = LinkedHashMap<String, LinkedHashSet<String>>()
        val open = ArrayDeque(src.getAsJsonArray("groups").map { it.asString })
        val seen = HashSet<String>()
        while (open.isNotEmpty()) {
            val name = open.removeFirst()
            val group = known[name] ?: continue
            if (!seen.add(name)) continue
            val names = byUrl.getOrPut(group.stringOrEmpty("testUrl").ifEmpty { shared }) { LinkedHashSet() }
            group.get("all")?.takeIf { it.isJsonArray }?.asJsonArray.orEmpty().forEach { member ->
                val inside = known[member.asString]
                if (inside != null) open.add(member.asString)
                // Load balancing leads to no one server, so it has a delay of its own.
                if (inside == null || inside.stringOrEmpty("now").isEmpty()) names.add(member.asString)
            }
        }
        return byUrl.filterValues { it.isNotEmpty() }.map { (url, names) ->
            val params = JsonObject().apply {
                add("proxies", JsonArray().apply { names.forEach(::add) })
                if (url.isNotEmpty()) addProperty("url", url)
                src.get("timeout")?.let { add("timeout", it) }
            }
            buildRpc(nextId(), "testGroups", "delay.run", params)
        }
    }

    private fun mapDelayRunParams(rawData: JsonElement?, names: String): JsonObject {
        val src = asObject(rawData)
        return JsonObject().apply {
            add(names, src.getAsJsonArray("group-names") ?: src.getAsJsonArray("proxies") ?: JsonArray())
            val url = src.stringOrDefault("test-url", src.stringOrEmpty("url"))
            if (url.isNotEmpty()) addProperty("url", url)
            val timeout = src.get("timeout")?.takeIf { it.isJsonPrimitive }?.asLong
            if (timeout != null && timeout > 0L) addProperty("timeout", timeout)
        }
    }

    private fun mapCloseConnectionParams(rawData: JsonElement?): JsonObject {
        val id = asString(rawData).toLongOrNull()
        return JsonObject().apply {
            if (id != null) {
                add("ids", JsonArray().apply { add(id) })
            } else {
                addProperty("all", false)
            }
        }
    }

    private fun translateProvidersArray(result: JsonElement?): String {
        val arr = when {
            result == null || result.isJsonNull -> JsonArray()
            result.isJsonArray -> result.asJsonArray
            result.isJsonObject -> result.asJsonObject.getAsJsonArray("providers") ?: JsonArray()
            else -> JsonArray()
        }
        return JsonArray().apply {
            arr.forEach { el ->
                el.takeIf { it.isJsonObject }?.asJsonObject?.let { add(translateExternalProvider(it)) }
            }
        }.toString()
    }

    private fun mapProviderNameParams(rawData: JsonElement?): JsonObject {
        val src = asObject(rawData)
        return JsonObject().apply {
            addProperty("name", src.stringOrDefault("external-provider-name", src.stringOrEmpty("name")))
            // A proxy and a rule provider may share a name.
            src.stringOrEmpty("type").lowercase().takeIf { it.isNotEmpty() }?.let { addProperty("type", it) }
        }
    }

    private fun translateExternalProvider(raw: JsonObject): JsonObject {
        val rawType = raw.stringOrEmpty("type")
        val type = when (rawType.lowercase()) {
            "proxy" -> "Proxy"
            "rule" -> "Rule"
            else -> rawType
        }
        return JsonObject().apply {
            addProperty("name", raw.stringOrEmpty("name"))
            addProperty("type", type)
            addProperty("vehicle-type", raw.stringOrDefault("vehicleType", raw.stringOrEmpty("vehicle-type")))
            addProperty("count", raw.get("count")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0)
            addProperty("path", raw.stringOrEmpty("path"))
            addProperty("update-at", formatProviderTimestamp(raw.get("updatedAt") ?: raw.get("update-at")))
            val sub = (raw.get("subscriptionInfo") ?: raw.get("subscription-info"))
                ?.takeIf { it.isJsonObject }?.asJsonObject
            if (sub != null) {
                add(
                    "subscription-info",
                    JsonObject().apply {
                        addProperty("Upload", sub.longOrDefault("upload", sub.longOrDefault("Upload", 0L)))
                        addProperty("Download", sub.longOrDefault("download", sub.longOrDefault("Download", 0L)))
                        addProperty("Total", sub.longOrDefault("total", sub.longOrDefault("Total", 0L)))
                        addProperty("Expire", sub.longOrDefault("expire", sub.longOrDefault("Expire", 0L)))
                    },
                )
            }
        }
    }

    private fun formatProviderTimestamp(updatedEl: JsonElement?): String = when {
        updatedEl != null && updatedEl.isJsonPrimitive && updatedEl.asJsonPrimitive.isNumber -> {
            val v = updatedEl.asLong
            when {
                v <= 0L -> ZERO_TIMESTAMP
                v < MILLIS_THRESHOLD -> Instant.ofEpochSecond(v).toString()
                else -> Instant.ofEpochMilli(v).toString()
            }
        }
        updatedEl != null && updatedEl.isJsonPrimitive && updatedEl.asJsonPrimitive.isString &&
            updatedEl.asString.isNotEmpty() -> updatedEl.asString
        else -> ZERO_TIMESTAMP
    }

    private fun mapProxiesResponse(
        request: RpcRequest,
        result: JsonElement?,
        onGroupOrder: ((List<String>) -> Unit)?,
    ): String {
        val obj = result?.takeIf { it.isJsonObject }?.asJsonObject
        return if (obj == null || (!obj.has("groups") && !obj.has("nodes"))) {
            actionError(request.id, request.actionMethod, "invalid proxy.groups response from concord")
        } else {
            val translated = translateProxyGroups(result)
            onGroupOrder?.invoke(translated.order)
            actionOk(request.id, request.actionMethod, JsonPrimitive(translated.proxiesJson))
        }
    }

    private fun mapGetConfigResponse(request: RpcRequest, result: JsonElement?): String {
        val resObj = result?.takeIf { it.isJsonObject }?.asJsonObject
        val cfg = resObj?.get("config")?.takeIf { it.isJsonObject }?.asJsonObject
        return when {
            cfg == null ->
                actionError(request.id, request.actionMethod, "invalid profile.inspect response from concord")
            isTruncatedInspectResponse(resObj, cfg) -> actionError(
                request.id,
                request.actionMethod,
                "profile.inspect omitted proxies/groups/rules; core does not support full=true",
            )
            else -> {
                // Flint's Dart layer reads `data['rule']` while Concord returns `config.rules`.
                if (cfg.has("rules") && !cfg.has("rule")) {
                    cfg.add("rule", cfg.get("rules"))
                }
                actionOk(request.id, request.actionMethod, cfg)
            }
        }
    }

    private fun isTruncatedInspectResponse(result: JsonObject, config: JsonObject): Boolean {
        fun missingArray(key: String, altKey: String? = null): Boolean {
            val el = config.get(key) ?: altKey?.let(config::get)
            return el == null || !el.isJsonArray
        }
        val proxiesCount = result.longOrDefault("proxies", 0L)
        val groupsCount = result.longOrDefault("proxyGroups", 0L)
        val rulesCount = result.longOrDefault("rules", 0L)
        return (proxiesCount > 0L && missingArray("proxies")) ||
            (groupsCount > 0L && missingArray("proxy-groups")) ||
            (rulesCount > 0L && missingArray("rule", "rules"))
    }

    private fun JsonObject.longOrDefault(key: String, default: Long): Long {
        val el = get(key) ?: return default
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isNumber) el.asLong else default
    }

    private fun mapSideLoadParams(rawData: JsonElement?): JsonObject {
        val src = asObject(rawData)
        return JsonObject().apply {
            addProperty("name", src.stringOrDefault("providerName", src.stringOrEmpty("name")))
            addProperty("type", "proxy")
            addProperty("data", src.stringOrEmpty("data"))
        }
    }

    private fun issuesMessage(result: JsonElement?): String {
        val issues = result?.takeIf { it.isJsonObject }?.asJsonObject?.getAsJsonArray("issues")
            ?: return ""
        if (issues.size() == 0) return ""
        return issues.mapNotNull { el ->
            el.takeIf { it.isJsonObject }?.asJsonObject?.stringOrDefault("message", el.toString())
        }.joinToString("; ")
    }

    private fun normalizeGroupType(raw: String): String = when (raw.lowercase()) {
        "select", "selector" -> "Selector"
        "url-test", "urltest" -> "URLTest"
        "fallback" -> "Fallback"
        "load-balance", "loadbalance" -> "LoadBalance"
        "relay" -> "Relay"
        else -> raw
    }

    private fun splitCsvToJsonArray(csv: String): JsonArray = JsonArray().apply {
        csv.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach(::add)
    }

    private fun JsonObject.copyInt(src: JsonObject, from: String, to: String) {
        val el = src.get(from) ?: src.get(to) ?: return
        if (el.isJsonPrimitive && el.asJsonPrimitive.isNumber) addProperty(to, el.asInt)
    }

    private fun JsonObject.copyBool(src: JsonObject, from: String, to: String) {
        val el = src.get(from) ?: src.get(to) ?: return
        if (el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) addProperty(to, el.asBoolean)
    }

    private fun JsonObject.copyString(src: JsonObject, from: String, to: String) {
        val el = src.get(from) ?: src.get(to) ?: return
        if (el.isJsonPrimitive && el.asJsonPrimitive.isString) addProperty(to, el.asString)
    }

    private fun asObject(rawData: JsonElement?): JsonObject = when {
        rawData == null || rawData is JsonNull -> JsonObject()
        rawData.isJsonObject -> rawData.asJsonObject
        rawData.isJsonPrimitive && rawData.asJsonPrimitive.isString -> {
            parseObject(rawData.asString) ?: JsonObject()
        }
        else -> JsonObject()
    }

    private fun asString(rawData: JsonElement?): String = when {
        rawData == null || rawData is JsonNull -> ""
        rawData.isJsonPrimitive -> rawData.asString
        else -> rawData.toString()
    }

    private fun parseObject(json: String): JsonObject? =
        runCatching { JsonParser.parseString(json) }
            .getOrNull()
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject

    private fun JsonObject.stringOrEmpty(key: String): String = stringOrDefault(key, "")

    private fun JsonObject.stringOrDefault(key: String, default: String): String {
        val el = get(key) ?: return default
        return if (el.isJsonPrimitive) el.asString else default
    }

    private const val METHOD_NOT_FOUND = -32601

    private const val GLOBAL = "GLOBAL"
    // What ConcordEventMapper.rpcErrorJson makes up for the core.
    private const val TRANSPORT_ERROR = -1
    private const val GENERATION = "generation"
    private const val PROXY_NAME = "proxy-name"
    private val OBJECT_ACTIONS = setOf("setupConfig", "updateConfig", "changeProxy", "testDelay", "testGroups")

    // The app knows this answer by its text: coreTooOld in lib/core/interface.dart.
    private const val CORE_TOO_OLD = "core too old"

    // Concord answers these once a download has ended, which it gives up to
    // 90 seconds; the app itself waits three minutes.
    private const val DOWNLOAD_TIMEOUT_SECONDS = 150L

    // A config may load its providers first. Past what the app waits
    // (CoreConfigApplier.REPLY_TIMEOUT_MS): an apply given up here would pass
    // for a refused one and still come into force later.
    private const val CONFIG_TIMEOUT_SECONDS = 330L

    private const val ZERO_TIMESTAMP = "0001-01-01T00:00:00Z"
    private const val MILLIS_THRESHOLD = 1_000_000_000_000L
}
