package io.github.oviron.flint.service.contract

import java.io.DataInputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")

fun freePort(): Int = ServerSocket(0, 1, LOOPBACK).use { it.localPort }

private fun accepting(server: ServerSocket, serve: (Socket) -> Unit) {
    thread(isDaemon = true) {
        while (!server.isClosed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            thread(isDaemon = true) { runCatching { socket.use(serve) } }
        }
    }
}

private fun InputStream.line(): String {
    val out = StringBuilder()
    while (true) {
        val c = read()
        if (c < 0 || c == '\n'.code) break
        if (c != '\r'.code) out.append(c.toChar())
    }
    return out.toString()
}

/** Answers by path; `/generate_204` with 204. A path set to hold waits for its time first. */
class HttpServer : AutoCloseable {
    class Page(val body: ByteArray, val status: Int = 200, val headers: Map<String, String> = emptyMap(), val delayMs: Long = 0)

    val pages = ConcurrentHashMap<String, Page>()
    val asked = CopyOnWriteArrayList<String>()
    val headers = ConcurrentHashMap<String, Map<String, String>>()
    private val server = ServerSocket(0, 64, LOOPBACK)
    val port: Int = server.localPort
    val url = "http://127.0.0.1:$port"

    init {
        pages["/generate_204"] = Page(ByteArray(0), 204)
        accepting(server) { socket ->
            val input = socket.getInputStream().buffered()
            while (true) {
                val request = input.line()
                if (request.isEmpty()) break
                val path = request.split(' ')[1].removePrefix("http://127.0.0.1:$port")
                val head = generateSequence { input.line().takeIf { it.isNotEmpty() } }
                    .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                asked.add(path)
                headers[path] = head
                val page = pages[path] ?: Page("no page".toByteArray(), 404)
                if (page.delayMs > 0) Thread.sleep(page.delayMs)
                val out = socket.getOutputStream()
                val lines = mutableListOf("HTTP/1.1 ${page.status} X")
                if (page.status != 204) lines += "Content-Length: ${page.body.size}"
                page.headers.forEach { (k, v) -> lines += "$k: $v" }
                out.write((lines.joinToString("\r\n") + "\r\n\r\n").toByteArray())
                if (!request.startsWith("HEAD")) out.write(page.body)
                out.flush()
            }
        }
    }

    fun page(path: String, body: String, status: Int = 200, headers: Map<String, String> = emptyMap(), delayMs: Long = 0) {
        pages[path] = Page(body.toByteArray(), status, headers, delayMs)
    }

    override fun close() = server.close()
}

/** A SOCKS5 proxy without a password: the servers of the tests' profiles. */
class SocksServer(private val delayMs: Long = 0) : AutoCloseable {
    private val server = ServerSocket(0, 64, LOOPBACK)
    val port: Int = server.localPort
    val targets = CopyOnWriteArrayList<String>()

    @Volatile
    var refusing = false

    init {
        accepting(server) { client ->
            if (refusing) return@accepting
            val input = DataInputStream(client.getInputStream())
            val out = client.getOutputStream()
            input.readByte()
            input.readFully(ByteArray(input.readUnsignedByte()))
            out.write(byteArrayOf(5, 0))
            input.readFully(ByteArray(3))
            val host = when (input.readUnsignedByte()) {
                1 -> InetAddress.getByAddress(ByteArray(4).also(input::readFully)).hostAddress
                3 -> String(ByteArray(input.readUnsignedByte()).also(input::readFully))
                else -> InetAddress.getByAddress(ByteArray(16).also(input::readFully)).hostAddress
            }
            val port = input.readUnsignedShort()
            targets.add("$host:$port")
            if (delayMs > 0) Thread.sleep(delayMs)
            // Names of the tests lead home.
            Socket().use { far ->
                far.connect(InetSocketAddress(LOOPBACK, port), 3000)
                out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                val back = thread(isDaemon = true) {
                    runCatching { far.getInputStream().copyTo(out) }
                    runCatching { client.shutdownOutput() }
                }
                runCatching { input.copyTo(far.getOutputStream()) }
                runCatching { far.shutdownOutput() }
                back.join()
            }
        }
    }

    override fun close() = server.close()
}

/** Answers A queries with [address], AAAA with nothing, and `nx.*` with NXDOMAIN. */
class DnsServer(private val address: String = "127.0.0.1") : AutoCloseable {
    private val socket = DatagramSocket(InetSocketAddress(LOOPBACK, 0))
    val port: Int = socket.localPort
    val asked = CopyOnWriteArrayList<String>()

    init {
        thread(isDaemon = true) {
            val buffer = ByteArray(1500)
            while (!socket.isClosed) {
                val packet = DatagramPacket(buffer, buffer.size)
                if (runCatching { socket.receive(packet) }.isFailure) break
                runCatching {
                    val answer = answer(buffer.copyOf(packet.length))
                    socket.send(DatagramPacket(answer, answer.size, packet.socketAddress))
                }
            }
        }
    }

    private fun answer(query: ByteArray): ByteArray {
        var at = 12
        val labels = mutableListOf<String>()
        while (query[at].toInt() != 0) {
            val length = query[at].toInt()
            labels += String(query, at + 1, length)
            at += length + 1
        }
        val name = labels.joinToString(".")
        val type = ByteBuffer.wrap(query, at + 1, 2).short.toInt()
        val question = query.copyOfRange(12, at + 5)
        asked.add(name)
        val missing = name.startsWith("nx.")
        val known = !missing && type == 1
        val head = ByteBuffer.allocate(12).put(query, 0, 2).putShort((if (missing) 0x8183 else 0x8180).toShort())
            .putShort(1).putShort(if (known) 1 else 0).putShort(0).putShort(0).array()
        if (!known) return head + question
        val record = ByteBuffer.allocate(16).putShort(0xC00C.toShort()).putShort(1).putShort(1).putInt(60).putShort(4)
            .put(InetAddress.getByName(address).address).array()
        return head + question + record
    }

    override fun close() = socket.close()
}

/** Accepts and holds: a connection that stays open until someone closes it. */
class HoldServer : AutoCloseable {
    private val server = ServerSocket(0, 64, LOOPBACK)
    val port: Int = server.localPort
    val closed = CopyOnWriteArrayList<Int>()

    init {
        accepting(server) { socket ->
            val input = socket.getInputStream()
            while (true) {
                val n = input.read()
                if (n < 0) break
                socket.getOutputStream().write(n)
            }
            closed.add(socket.port)
        }
    }

    override fun close() = server.close()
}

/** One HTTP request through the core's port; the status, or an exception. */
fun viaProxy(port: Int, target: String, host: String, user: String? = null): String =
    Socket().use { socket ->
        socket.connect(InetSocketAddress(LOOPBACK, port), 3000)
        socket.soTimeout = 10_000
        val auth = user?.let {
            "Proxy-Authorization: Basic " + android.util.Base64.encodeToString(it.toByteArray(), android.util.Base64.NO_WRAP) + "\r\n"
        }.orEmpty()
        socket.getOutputStream().write("GET http://$host$target HTTP/1.1\r\nHost: $host\r\n${auth}Connection: close\r\n\r\n".toByteArray())
        socket.getInputStream().buffered().line()
    }

/** A tunnel through the core's port with CONNECT, left open. */
fun tunnel(port: Int, host: String, targetPort: Int): Socket {
    val socket = Socket()
    socket.connect(InetSocketAddress(LOOPBACK, port), 3000)
    socket.soTimeout = 10_000
    socket.getOutputStream().write("CONNECT $host:$targetPort HTTP/1.1\r\nHost: $host:$targetPort\r\n\r\n".toByteArray())
    val input = socket.getInputStream()
    check(input.line().contains(" 200")) { "CONNECT refused" }
    while (input.line().isNotEmpty()) Unit
    return socket
}
