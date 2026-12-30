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

    /** A tunnel that takes [route] and its own resolver alone: the tests' other traffic stays out. */
    fun tun(route: String, prefix: Int): ParcelFileDescriptor = Builder()
        .setSession("contract")
        .setMtu(1400)
        .addAddress("172.19.0.1", 30)
        .addRoute(route, prefix)
        .addRoute(DNS, 32)
        .addDnsServer(DNS)
        .setBlocking(false)
        .establish()?.also { awaitRoutes() } ?: error("no TUN")

    // The system sends this process into the TUN a moment after it is up.
    private fun awaitRoutes() = CoreRig.until("the routes of the TUN") {
        DatagramSocket().use {
            it.connect(InetSocketAddress(DNS, 53))
            it.localAddress.hostAddress == "172.19.0.1"
        }
    }

    companion object {
        const val DNS = "172.19.0.2"
        private val ready = CompletableFuture<TestVpnService>()

        fun get(context: android.content.Context): TestVpnService {
            // Given by the appop, but the system still has to hear who asks.
            check(prepare(context) == null) { "no VPN consent: appops set ${context.packageName} ACTIVATE_VPN allow" }
            context.startService(Intent(context, TestVpnService::class.java))
            return ready.get(10, TimeUnit.SECONDS)
        }
    }
}
