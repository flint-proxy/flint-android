package io.github.oviron.flint.service

/**
 * Callback interface handed to [CoreAdapter.startTun] for platform socket
 * protection and connection-owner lookup.
 */
interface CoreTunBridge {
    fun protect(fd: Int): Boolean
    fun resolverProcess(
        protocol: Int,
        source: String,
        target: String,
        uid: Int,
    ): String
}

/**
 * Uniform seam between Flint's Android `:service` layer and a native proxy core
 * (`libmihomo`, `libconcord`, ...). Only one implementation is loaded per
 * `:remote` process lifetime.
 */
@Suppress("LongParameterList", "TooManyFunctions")
interface CoreAdapter {
    val label: String
    val coreSoName: String
    val requiredSo: List<String>
    val expectedBridgeAbi: Int

    fun load(dir: String)
    fun isLoaded(): Boolean
    fun loadFailureReason(): String
    fun invokeAction(data: String, callback: (String?) -> Unit)
    fun quickSetup(
        initParamsString: String,
        setupParamsString: String,
        callback: (String?) -> Unit,
    )
    fun startTun(
        fd: Int,
        bridge: CoreTunBridge,
        device: String,
        stack: String,
        address: String,
        dns: String,
        mtu: Int,
    ): String?
    fun stopTun()
    fun setEventListener(listener: ((String?) -> Unit)?)
    fun updateDns(dns: String)

    // The device moved to another network: connections over the old one are dead
    // or soon will be. A core that has nothing to do then leaves it as it is.
    fun networkChanged() = Unit
    fun forceGc()
    fun getTraffic(): String?

    // Names of the servers the core left out of the config in force because it
    // cannot run them. A core that refuses such a profile whole has none.
    fun skippedNodes(): List<String> = emptyList()
}

val ConcordAdapter: CoreAdapter = ConcordCoreAdapter(JniConcordTransport)

/**
 * Holds the single [CoreAdapter] selected for this process, as [LibraryLoader]
 * picked it: the engine the person chose, or [MihomoAdapter] when that one does
 * not load.
 */
object CoreRegistry {
    @Volatile
    private var active: CoreAdapter = MihomoAdapter

    val current: CoreAdapter
        get() = active

    fun use(adapter: CoreAdapter) {
        active = adapter
    }

    fun forLabel(label: String): CoreAdapter = when (label) {
        io.github.oviron.flint.common.ActiveLibs.CONCORD -> ConcordAdapter
        io.github.oviron.flint.common.ActiveLibs.MIHOMO -> MihomoAdapter
        else -> throw IllegalArgumentException("Unknown core label: $label")
    }

    fun resetForTest() {
        active = MihomoAdapter
    }
}
