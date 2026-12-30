package io.github.oviron.flint.service.contract

const val EMOJI = "🇳🇱 Амстердам 1"

/** Servers and a profile over them, as the app writes one for the core. */
class Net : AutoCloseable {
    val http = HttpServer()
    val fast = SocksServer()
    val slow = SocksServer(delayMs = 400)
    val dead = SocksServer().apply { refusing = true }
    val dns = DnsServer()
    val hold = HoldServer()
    val port = freePort()
    val probe = "${http.url}/generate_204"

    fun config(
        port: Int = this.port,
        general: String = "",
        groups: String = GROUPS,
        rules: List<String> = listOf("DOMAIN,direct.test,DIRECT", "DOMAIN,blocked.test,REJECT", "MATCH,PROXY"),
        providers: String = "",
        proxies: String = "",
        mode: String = "rule",
    ): String = """
        |mixed-port: $port
        |allow-lan: false
        |mode: $mode
        |log-level: debug
        |ipv6: false
        |external-controller: ''
        |tcp-concurrent: true
        |profile: {store-selected: false, store-fake-ip: false}
        |dns:
        |  enable: true
        |  ipv6: false
        |  enhanced-mode: redir-host
        |  nameserver: ['udp://127.0.0.1:${dns.port}']
        |${general.trimIndent()}
        |proxies:
        |  - {name: fast, type: socks5, server: 127.0.0.1, port: ${fast.port}}
        |  - {name: slow, type: socks5, server: 127.0.0.1, port: ${slow.port}}
        |  - {name: dead, type: socks5, server: 127.0.0.1, port: ${dead.port}}
        |  - {name: "$EMOJI", type: socks5, server: 127.0.0.1, port: ${fast.port}}
        |${proxies.trimIndent().prependIndent("  ")}
        |proxy-groups:
        |${groups.replace("PROBE", probe).trimIndent().prependIndent("  ")}
        |${providers.trimIndent()}
        |rules:
        |${rules.joinToString("\n") { "  - $it" }}
    """.trimMargin()

    override fun close() = listOf(http, fast, slow, dead, dns, hold).forEach { it.close() }

    companion object {
        const val GROUPS = """
            - {name: PROXY, type: select, proxies: [fast, slow, dead, "🇳🇱 Амстердам 1", AUTO, FALL, DIRECT]}
            - {name: AUTO, type: url-test, proxies: [slow, fast], url: 'PROBE', interval: 3600, tolerance: 50}
            - {name: FALL, type: fallback, proxies: [dead, fast, slow], url: 'PROBE', interval: 3600}
            - {name: BAL, type: load-balance, proxies: [fast, slow], url: 'PROBE', interval: 3600, hidden: true, icon: 'https://icons.test/b.png'}
        """
    }
}
