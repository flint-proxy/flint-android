package io.github.oviron.flint.service.contract

import io.github.oviron.flint.service.CoreTunBridge
import java.net.InetSocketAddress
import java.net.Socket

/** The items of a list the core may leave out or give as null, which the app reads as none. */
fun com.google.gson.JsonObject.items(name: String): List<com.google.gson.JsonObject> =
    get(name)?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asJsonObject }.orEmpty()

object NoBridge : CoreTunBridge {
    override fun protect(fd: Int): Boolean = true
    override fun resolverProcess(protocol: Int, source: String, target: String, uid: Int): String = ""
}

fun open(port: Int): Boolean = runCatching {
    Socket().use { it.connect(InetSocketAddress(LOOPBACK, port), 500) }
}.isSuccess
