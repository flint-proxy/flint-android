package io.github.oviron.flint.service

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import io.github.oviron.flint.common.ActiveLibs
import io.github.oviron.flint.common.Logger
import io.github.oviron.libconcord.PlatformHost
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * [CoreAdapter] implementation backed by [ConcordTransport] (JNI `libconcord.so`
 * in production, fake in JVM unit tests) and [ConcordSessionClient].
 */
@Suppress("TooManyFunctions")
class ConcordCoreAdapter(
    private val transport: ConcordTransport,
    syncTimeoutSeconds: Long = 10L,
    private val delayRunTimeoutSeconds: Long = DELAY_RUN_TIMEOUT_S,
    clientVersion: String = "1.1.0",
) : CoreAdapter {
    override val label: String = ActiveLibs.CONCORD
    override val coreSoName: String = "libconcord.so"
    override val requiredSo: List<String> = ActiveLibs.CONCORD_SO
    override val expectedBridgeAbi: Int
        get() = transport.expectedBridgeAbi

    @Volatile
    private var initialized: Boolean = false

    // A stop and the start that ends a quickSetup go to the core in the order
    // they were decided in.
    private val runLock = Any()
    private var stops = 0L

    // Whether a config runs: a tunnel over none would carry nothing.
    @Volatile
    private var configured: Boolean = false

    @Volatile
    private var loadFailedReason: String? = null

    @Volatile
    private var eventListener: ((String?) -> Unit)? = null

    @Volatile
    private var lastGroupOrder: List<String> = emptyList()

    private val appliedGeneration = AtomicLong(0L)
    private val fencedGeneration = AtomicLong(0L)
    private val uidPackages = ConcurrentHashMap<Int, String>()

    // Serializes quickSetup, setupConfig, and fenceConfig so a fence always waits
    // for any in-flight config apply before returning the applied generation.
    private val configExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "concord-config-mutator").apply { isDaemon = true }
    }

    private val logSink = ConcordLogSink()

    private val client = ConcordSessionClient(
        transport = transport,
        syncTimeoutSeconds = syncTimeoutSeconds,
        clientVersion = clientVersion,
        onCoreEvent = { type, data -> emitCoreEvent(type, data) },
        wantBackgroundLogs = { logSink.wantsCoreLogs() },
        onBackgroundLog = { level, payload ->
            logSink.writeCoreLog(ConcordLogSink.levelFromName(level), payload)
        },
    )

    private val ipProbe = ConcordIpProbe(client)

    override fun load(dir: String) {
        loadFailedReason = null
        transport.load(dir)
        if (!transport.isLoaded()) {
            loadFailedReason = transport.loadFailureReason()
            return
        }
        if (client.ensureSession() == 0L) {
            loadFailedReason = client.lastSessionError ?: "concord session handshake failed"
        }
    }

    override fun isLoaded(): Boolean = transport.isLoaded() && loadFailedReason == null

    override fun loadFailureReason(): String = loadFailedReason ?: transport.loadFailureReason()

    override fun invokeAction(data: String, callback: (String?) -> Unit) {
        if (!isLoaded()) {
            callback(ConcordActionMapper.actionError("", "", loadFailureReason()))
            return
        }
        val actionObj = parseObject(data)
        val id = actionObj?.get("id")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val method = actionObj?.get("method")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val rawData = actionObj?.get("data")

        val localReply = ConcordActionMapper.payloadRefusal(method, rawData)
            ?.let { ConcordActionMapper.actionError(id, method, it) }
            ?: handleLocalAction(id, method, rawData)
        when {
            localReply != null -> callback(localReply)
            method == "getConnections" -> client.readConnections { connections ->
                callback(ConcordActionMapper.actionOk(id, method, JsonPrimitive(connections)))
            }
            method == "fenceConfig" -> handleFenceConfig(id, rawData, callback)
            method == "testGroups" -> handleDelayRun(id, rawData, callback)
            method == "probeCurrentProxyIp" -> ipProbe.run(id, rawData, callback)
            method == "deleteFile" -> handleDeleteFile(id, rawData, callback)
            method == "setupConfig" || method == "updateConfig" ->
                handleConfigMutation(id, method, data, rawData, callback)
            else -> dispatchMappedAction(id, method, data, rawData, callback)
        }
    }

    override fun quickSetup(
        initParamsString: String,
        setupParamsString: String,
        callback: (String?) -> Unit,
    ) {
        if (!isLoaded()) {
            callback(loadFailureReason())
            return
        }
        val stopsBefore = synchronized(runLock) { stops }
        configExecutor.execute {
            val setupElement = parseElement(setupParamsString)
            val initElement = parseElement(initParamsString)?.takeIf { it.isJsonObject }
            val unreadable = ConcordActionMapper.payloadRefusal("setupConfig", setupElement)
                ?: ConcordActionMapper.initRefusal(initElement)
            if (unreadable != null) {
                callback(unreadable)
                return@execute
            }
            val gen = extractGeneration(setupElement)
            val staleBeforeInit = gen?.let(::checkGenerationRefusal)
            if (staleBeforeInit != null) {
                callback(staleBeforeInit)
                return@execute
            }
            val initParams = ConcordActionMapper.mapInitParams(initElement)
            val initReq = ConcordActionMapper.buildRpc(
                client.nextId("quick-init"),
                "initClash",
                "core.init",
                initParams,
            )
            val initResp = client.sendRpcSync(initReq)
            if (initResp == null) {
                callback("core.init timed out")
                return@execute
            }
            val initError = ConcordActionMapper.extractRpcError(initResp)
            if (initError != null) {
                callback(initError)
                return@execute
            }
            initialized = true
            client.lastInitParams = initParams
            client.onCoreInitialized()

            val applyReq = ConcordActionMapper.buildRpc(
                client.nextId("quick-apply"),
                "setupConfig",
                "config.apply",
                ConcordActionMapper.mapSetupParams(setupElement, defaultConfigPath()),
            )
            val applied = applyNumbered(applyReq, gen) ?: return@execute
            val refusal = ConcordActionMapper.extractRpcError(applied)
            if (refusal == null) startAfterQuickSetup(stopsBefore)
            callback(refusal.orEmpty())
        }
    }

    override fun startTun(
        fd: Int,
        bridge: CoreTunBridge,
        device: String,
        stack: String,
        address: String,
        dns: String,
        mtu: Int,
    ): String? {
        val refusal = if (!isLoaded()) loadFailureReason() else NO_CONFIG.takeUnless { configured }
        if (refusal != null) {
            if (fd >= 0) runCatching { android.os.ParcelFileDescriptor.adoptFd(fd).close() }
            return refusal
        }
        val hostRc = installPlatformHost(bridge)
        if (hostRc != 0) {
            Logger.e("ConcordAdapter", "concord_set_platform_host returned $hostRc")
            if (fd >= 0) runCatching { android.os.ParcelFileDescriptor.adoptFd(fd).close() }
            return "concord_set_platform_host failed: $hostRc"
        }
        // The descriptor is the core's from here on, which closes one it does not take.
        val handle = transport.adoptFd(fd)
        if (handle == 0L) {
            clearPlatformHost()
            return "concord_adopt_fd failed"
        }
        val req = ConcordActionMapper.buildRpc(
            id = client.nextId("tun-start"),
            actionMethod = "tunStart",
            rpcMethod = "tun.start",
            params = ConcordActionMapper.buildTunStartParams(handle, mtu, address, dns),
        )
        val raw = client.sendRpcSync(req)
        val err = if (raw == null) {
            Logger.e("ConcordAdapter", "tun.start timed out; sending tun.stop")
            sendTunStopBestEffort()
            "tun.start timed out"
        } else {
            ConcordActionMapper.extractRpcError(raw)
        }
        if (err != null) {
            // One the core never came to run is still held there.
            if (raw != null) sendTunStopBestEffort()
            Logger.e("ConcordAdapter", "tun.start failed: $err")
            clearPlatformHost()
        } else {
            Logger.i("ConcordAdapter", "TUN started via libconcord: handle=$handle mtu=$mtu address=$address")
        }
        return err
    }

    override fun stopTun() {
        try {
            // Over a new session too: the tunnel outlives the one it was started over.
            synchronized(runLock) { stops++ }
            if (isLoaded() && configured) sendTunStopBestEffort()
        } finally {
            clearPlatformHost()
        }
    }

    override fun setEventListener(listener: ((String?) -> Unit)?) {
        eventListener = listener
    }

    override fun updateDns(dns: String) {
        if (!isLoaded() || client.sessionId == 0L) return
        val req = ConcordActionMapper.buildRpc(
            client.nextId("dns-update"),
            "updateDns",
            "network.update",
            ConcordActionMapper.buildNetworkUpdateParams(dns),
        )
        client.sendRpc(req) {}
    }

    override fun networkChanged() {
        if (!isLoaded() || client.sessionId == 0L) return
        val req = ConcordActionMapper.buildRpc(
            client.nextId("network-changed"),
            "networkChanged",
            "network.update",
            ConcordActionMapper.buildNetworkChangedParams(),
        )
        client.sendRpc(req) {}
    }

    override fun forceGc() {
        if (!isLoaded() || client.sessionId == 0L) return
        val req = ConcordActionMapper.buildRpc(client.nextId("gc"), "forceGc", "core.releaseMemory", JsonObject())
        client.sendRpc(req) {}
    }

    override fun getTraffic(): String = client.lastTrafficJson

    // A start without the app checks the port as soon as the config is taken.
    // Not once it was stopped meanwhile: the config may have taken minutes.
    private fun startAfterQuickSetup(stopsBefore: Long) {
        val request = ConcordActionMapper.buildRpc(
            client.nextId("quick-start"),
            "startListener",
            "engine.start",
            JsonObject(),
        )
        val answered = CountDownLatch(1)
        synchronized(runLock) {
            if (stops != stopsBefore) return
            client.sendRpc(request) { raw ->
                ConcordActionMapper.extractRpcError(raw)?.let {
                    Logger.w("ConcordAdapter", "engine.start after quickSetup: $it")
                }
                answered.countDown()
            }
        }
        // The session answers for a core that does not. A caller that gives up
        // meanwhile sends a stop, which comes after this start.
        answered.await()
    }

    private fun handleFenceConfig(id: String, rawData: JsonElement?, callback: (String?) -> Unit) {
        configExecutor.execute {
            val gen = extractGeneration(rawData)
                ?: return@execute callback(ConcordActionMapper.actionError(id, "fenceConfig", "no generation"))
            val req = ConcordActionMapper.buildRpc(
                id = client.nextId("fence"),
                actionMethod = "fenceConfig",
                rpcMethod = "config.fence",
                params = JsonObject().apply { addProperty("generation", gen) },
            )
            val raw = client.sendRpcSync(req)
            val rpcObj = raw?.let(::parseObject)
            val errorObj = rpcObj?.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
            val resultObj = rpcObj?.get("result")?.takeIf { it.isJsonObject }?.asJsonObject
            val applied = when {
                resultObj != null -> {
                    val coreApplied = resultObj.get("applied")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                        ?.let { runCatching { it.asLong }.getOrNull() }
                        ?: appliedGeneration.get()
                    val coreFenced = resultObj.get("fenced")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                        ?.let { runCatching { it.asLong }.getOrNull() }
                        ?: gen
                    appliedGeneration.set(coreApplied)
                    // The answer to the apply may have been lost, not the apply.
                    if (coreApplied > 0L) configured = true
                    fencedGeneration.accumulateAndGet(coreFenced, ::maxOf)
                    coreApplied
                }
                errorObj != null && isMethodNotFound(errorObj) -> {
                    fencedGeneration.accumulateAndGet(gen, ::maxOf)
                    appliedGeneration.get()
                }
                else -> {
                    val msg = errorObj?.get("message")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: "config.fence failed"
                    callback(ConcordActionMapper.actionError(id, "fenceConfig", msg))
                    return@execute
                }
            }
            val payload = JsonObject().apply { addProperty("applied", applied) }
            callback(ConcordActionMapper.actionOk(id, "fenceConfig", payload))
        }
    }

    private fun isMethodNotFound(errorObj: JsonObject): Boolean {
        val code = errorObj.get("code")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.let { runCatching { it.asInt }.getOrNull() }
        val message = errorObj.get("message")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        return code == JSON_RPC_METHOD_NOT_FOUND || message.contains("method not found", ignoreCase = true)
    }

    private fun handleConfigMutation(
        id: String,
        method: String,
        data: String,
        rawData: JsonElement?,
        callback: (String?) -> Unit,
    ) {
        configExecutor.execute {
            val gen = extractGeneration(rawData)
            val staleRefusal = gen?.let(::checkGenerationRefusal)
            if (staleRefusal != null) {
                callback(ConcordActionMapper.actionOk(id, method, JsonPrimitive(staleRefusal)))
                return@execute
            }
            val request = rpcFor(data)
                ?: return@execute callback(ConcordActionMapper.actionError(id, method, "invalid $method"))
            val raw = applyNumbered(request, gen) ?: return@execute
            callback(ConcordActionMapper.fromJsonRpcResponse(request, raw))
        }
    }

    // The answer to [request], a config or a change of it. The core may have taken
    // one whose answer was lost, and a refusal would have the app put the old
    // config back beside it: what runs is asked. Null when that is not known
    // either: no answer then, and the app settles it itself.
    private fun applyNumbered(request: ConcordActionMapper.RpcRequest, gen: Long?): String? {
        val answer = client.sendRpcSync(request) ?: return null
        val raw = if (gen != null && ConcordActionMapper.isTransportError(answer)) {
            val runs = runningGeneration(above = gen) ?: return null
            if (runs == gen) ConcordEventMapper.rpcOkJson(request.rpcId) else answer
        } else {
            answer
        }
        if (ConcordActionMapper.extractRpcError(raw) == null) {
            if (request.actionMethod == "setupConfig") {
                ConcordWarnings.log(raw)
                configured = true
            }
            if (gen != null) advanceAppliedGeneration(gen)
        }
        return raw
    }

    // The generation the core runs, once it is done with an apply it is still on;
    // none up to [above] comes into force later.
    private fun runningGeneration(above: Long): Long? {
        val request = ConcordActionMapper.buildRpc(
            client.nextId("fence-lost"),
            "setupConfig",
            "config.fence",
            JsonObject().apply { addProperty("generation", above + 1) },
        )
        val result = client.sendRpcSync(request)?.let(::parseObject)?.get("result")?.takeIf { it.isJsonObject }
        return result?.asJsonObject?.get("applied")?.takeIf { it.isJsonPrimitive }?.asLong
    }

    // Null for an action Concord has nothing for, and for one whose data cannot be read.
    private fun rpcFor(action: String): ConcordActionMapper.RpcRequest? =
        runCatching { ConcordActionMapper.toJsonRpc(action, defaultConfigPath()) }
            .onFailure { Logger.w("ConcordAdapter", "unreadable action: ${it.javaClass.simpleName}") }
            .getOrNull()

    private fun dispatchMappedAction(
        id: String,
        method: String,
        data: String,
        rawData: JsonElement?,
        callback: (String?) -> Unit,
    ) {
        val request = rpcFor(data)
            ?: return callback(ConcordActionMapper.actionError(id, method, "unsupported by concord: $method"))
        val send = { onRaw: (String) -> Unit ->
            if (method == "stopListener" || method == "shutdown") {
                synchronized(runLock) {
                    stops++
                    client.sendRpc(request, onRaw)
                }
            } else {
                client.sendRpc(request, onRaw)
            }
        }
        send { raw ->
            val err = ConcordActionMapper.extractRpcError(raw)
            if (err != null) {
                Logger.w("ConcordAdapter", "RPC $method failed: $err")
            }
            when (request.actionMethod) {
                "resetTraffic" -> if (err == null) client.zeroTraffic()
                "initClash" -> if (err == null) {
                    initialized = true
                    client.lastInitParams = ConcordActionMapper.mapInitParams(rawData)
                    client.runAsync { client.onCoreInitialized() }
                }
                "shutdown" -> {
                    initialized = false
                    configured = false
                    clearPlatformHost()
                    logSink.close()
                    client.runAsync { client.shutdownSession() }
                }
            }
            callback(
                ConcordActionMapper.fromJsonRpcResponse(request, raw) { order ->
                    lastGroupOrder = order
                },
            )
        }
    }

    private fun defaultConfigPath(): String {
        val home = client.lastInitParams?.get("home")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        return if (home.isNotEmpty()) "$home/config.yaml" else ""
    }

    // Asked of the core rather than kept from the last apply: the servers of a
    // proxy provider come after it.
    override fun skippedNodes(): List<String> {
        if (!isLoaded() || !initialized) return emptyList()
        val request = ConcordActionMapper.buildRpc(
            client.nextId("warnings"),
            "getWarnings",
            "core.lastWarnings",
            JsonObject(),
        )
        val answer = client.sendRpcSync(request, WARNINGS_TIMEOUT_SECONDS) ?: return emptyList()
        return ConcordWarnings.skippedNodes(answer)
    }

    private fun handleDelayRun(id: String, rawData: JsonElement?, callback: (String?) -> Unit) {
        val actionJson = JsonObject().apply {
            addProperty("id", id.ifEmpty { client.nextId("delay-run") })
            addProperty("method", "testGroups")
            if (rawData != null) add("data", rawData)
        }.toString()
        val req = ConcordActionMapper.toJsonRpc(actionJson)
            ?: return callback(ConcordActionMapper.actionOk(id, "testGroups", JsonPrimitive("[]")))
        val answer = { out: JsonArray ->
            callback(ConcordActionMapper.actionOk(id, "testGroups", JsonPrimitive(out.toString())))
        }
        val onOlderCore = {
            val groups = ConcordActionMapper.buildRpc(client.nextId("delay-groups"), "getProxies", "proxy.groups", JsonObject())
            client.sendRpc(groups) { raw ->
                val asked = parseObject(req.jsonRpc)?.getAsJsonObject("params") ?: JsonObject()
                val runs = ConcordDelayFallback.runs(asked, parseObject(raw)?.getAsJsonObject("result"))
                    .map { ConcordActionMapper.buildRpc(client.nextId("delay-run"), "testGroups", "delay.run", it) }
                client.runAsync { client.runDelayStreams(runs, delayRunTimeoutSeconds, answer) }
            }
        }
        client.runDelayStream(req, delayRunTimeoutSeconds, onOlderCore, answer)
    }

    @Suppress("CyclomaticComplexMethod")
    private fun handleLocalAction(id: String, method: String, rawData: JsonElement?): String? = when (method) {
        "getIsInit" -> ConcordActionMapper.actionOk(id, method, JsonPrimitive(initialized))
        "queryProxyGroupOrder" -> {
            val arr = JsonArray().apply { lastGroupOrder.forEach(::add) }
            ConcordActionMapper.actionOk(id, method, JsonPrimitive(arr.toString()))
        }
        "getTraffic" -> ConcordActionMapper.actionOk(id, method, JsonPrimitive(client.lastTrafficJson))
        "getTotalTraffic" -> ConcordActionMapper.actionOk(id, method, JsonPrimitive(client.lastTotalTrafficJson))
        "subscribeConnections" -> {
            client.subscribeConnections()
            ConcordActionMapper.actionOk(id, method, JsonPrimitive(true))
        }
        "unsubscribeConnections" -> {
            client.unsubscribeConnections()
            ConcordActionMapper.actionOk(id, method, JsonPrimitive(true))
        }
        "startLog" -> {
            client.subscribeLogs()
            ConcordActionMapper.actionOk(id, method, JsonPrimitive(true))
        }
        "stopLog" -> {
            client.unsubscribeLogs()
            ConcordActionMapper.actionOk(id, method, JsonPrimitive(true))
        }
        "getDnsQueries" -> ConcordActionMapper.actionOk(id, method, JsonPrimitive(client.getDnsQueriesJson()))
        "clearDnsQueries" -> {
            client.clearDnsQueries()
            ConcordActionMapper.actionOk(id, method, JsonPrimitive(true))
        }
        else -> logSink.answer(id, method, rawData)?.also {
            if (initialized) client.runAsync { client.refreshLogSubscription() }
        }
    }

    private fun installPlatformHost(bridge: CoreTunBridge): Int =
        transport.setPlatformHost(object : PlatformHost {
            override fun protect(fd: Int): Boolean = bridge.protect(fd)

            override fun resolveUid(protocol: Int, source: String, target: String): Int {
                val resolved = bridge.resolverProcess(protocol, source, target, -1)
                val uid = resolved.substringBefore('\n').toIntOrNull() ?: -1
                val pkg = resolved.substringAfter('\n', "")
                if (uid >= 0) {
                    if (pkg.isNotEmpty()) uidPackages[uid] = pkg else uidPackages.remove(uid)
                }
                return uid
            }

            override fun resolvePackage(uid: Int): String = uidPackages[uid].orEmpty()
        })

    private fun sendTunStopBestEffort() {
        repeat(TUN_STOP_TRIES) { i ->
            if (i > 0) Thread.sleep(TUN_STOP_RETRY_MS)
            val req = ConcordActionMapper.buildRpc(client.nextId("tun-stop"), "tunStop", "tun.stop", JsonObject())
            val raw = client.sendRpcSync(req, timeoutSeconds = TUN_STOP_TIMEOUT_SECONDS) ?: return
            if (ConcordActionMapper.extractRpcError(raw) == null) return
        }
    }

    private fun clearPlatformHost() {
        runCatching { transport.setPlatformHost(null) }
        uidPackages.clear()
    }

    private fun emitCoreEvent(type: String, data: JsonElement) {
        val listener = eventListener ?: return
        val coreEvent = JsonObject().apply {
            addProperty("type", type)
            add("data", data)
        }
        val payload = ConcordActionMapper.actionOk("", "message", coreEvent)
        runCatching { listener(payload) }
            .onFailure { err -> Logger.e("ConcordAdapter", "eventListener failed: ${err.javaClass.simpleName}") }
    }

    private fun checkGenerationRefusal(gen: Long): String? {
        // The fence first: the app asks again above the number it is told.
        val fenced = fencedGeneration.get()
        if (gen < fenced) return "stale generation $gen < $fenced (fenced)"
        val applied = appliedGeneration.get()
        if (gen <= applied) return "stale generation $gen ≤ $applied"
        return null
    }

    private fun advanceAppliedGeneration(gen: Long) {
        appliedGeneration.accumulateAndGet(gen, ::maxOf)
    }

    private fun handleDeleteFile(id: String, rawData: JsonElement?, callback: (String?) -> Unit) {
        val path = rawData?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        if (path.isEmpty()) {
            callback(ConcordActionMapper.actionError(id, "deleteFile", "empty path"))
            return
        }
        val err = runCatching {
            deleteTree(java.io.File(path))
            ""
        }.getOrElse { it.message ?: it.javaClass.simpleName }
        if (err.isEmpty()) {
            callback(ConcordActionMapper.actionOk(id, "deleteFile", JsonPrimitive("")))
        } else {
            callback(ConcordActionMapper.actionError(id, "deleteFile", err))
        }
    }

    private fun extractGeneration(rawData: JsonElement?): Long? {
        val obj = when {
            rawData == null -> null
            rawData.isJsonObject -> rawData.asJsonObject
            rawData.isJsonPrimitive && rawData.asJsonPrimitive.isString -> parseObject(rawData.asString)
            else -> null
        }
        return obj?.get("generation")?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asLong }.getOrNull() }
    }

    private fun parseElement(json: String) =
        runCatching { JsonParser.parseString(json) }.getOrNull()

    private fun parseObject(json: String): JsonObject? =
        parseElement(json)?.takeIf { it.isJsonObject }?.asJsonObject

    companion object {
        private const val NO_CONFIG = "no config applied: set up a config before starting the TUN"

        // Only for a run whose end is lost: groups in groups wait for each other.
        private const val DELAY_RUN_TIMEOUT_S = 60L
        private const val TUN_STOP_TRIES = 3
        private const val TUN_STOP_RETRY_MS = 200L
        private const val TUN_STOP_TIMEOUT_SECONDS = 3L
        private const val JSON_RPC_METHOD_NOT_FOUND = -32601
        // The settings wait for it.
        private const val WARNINGS_TIMEOUT_SECONDS = 2L
    }
}
