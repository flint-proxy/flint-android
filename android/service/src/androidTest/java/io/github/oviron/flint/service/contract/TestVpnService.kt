package io.github.oviron.flint.service.contract

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Only to build a TUN and protect sockets, in the process of the tests. */
class TestVpnService : VpnService() {
    override fun onCreate() {
        super.onCreate()
        ready.complete(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    /**
     * A tunnel that takes [route] and its own resolver alone: the tests' other traffic
     * stays out. Android still removing the one before may take this one down with it,
     * as both are its tun0; then another is made.
     */
    fun tun(route: String, prefix: Int): ParcelFileDescriptor {
        repeat(TRIES) {
            val tun = Builder()
                .setSession("contract")
                .setMtu(1400)
                .addAddress(ADDRESS, 30)
                .addRoute(route, prefix)
                .addRoute(DNS, 32)
                .addDnsServer(DNS)
                .setBlocking(false)
                .establish() ?: error("no TUN")
            if (routed()) return tun
            tun.close()
            Thread.sleep(SETTLE_MS)
        }
        error("Android did not send this process into the TUN")
    }

    // The system does so a moment after the TUN is up.
    private fun routed(): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ROUTES_MS)
        while (System.nanoTime() < deadline) {
            // Between the routes of two TUNs there is no way there at all.
            val local = runCatching {
                DatagramSocket().use {
                    it.connect(InetSocketAddress(DNS, 53))
                    it.localAddress.hostAddress
                }
            }.getOrNull()
            if (local == ADDRESS) return true
            Thread.sleep(50)
        }
        return false
    }

    companion object {
        const val DNS = "172.19.0.2"
        private const val ADDRESS = "172.19.0.1"
        private const val TRIES = 4
        private const val ROUTES_MS = 3_000L
        private const val SETTLE_MS = 500L
        private val ready = CompletableFuture<TestVpnService>()

        fun get(context: android.content.Context): TestVpnService {
            // Given by the appop, but the system still has to hear who asks.
            check(prepare(context) == null) { "no VPN consent: appops set ${context.packageName} ACTIVATE_VPN allow" }
            context.startService(Intent(context, TestVpnService::class.java))
            return ready.get(10, TimeUnit.SECONDS)
        }
    }
}
