package io.whozoss.agentos.plugins.http.web

import io.whozoss.agentos.plugins.http.net.HttpClientHolder
import io.whozoss.agentos.plugins.http.net.OutboundUrlPolicy
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** A resolver scripted per test: [answer] gets the host name and the number of the lookup of that name (1 for the first). */
class StubDns(private val answer: (host: String, call: Int) -> List<InetAddress>) : Dns {
    private val calls = ConcurrentHashMap<String, AtomicInteger>()

    override fun lookup(hostname: String): List<InetAddress> {
        val call = calls.computeIfAbsent(hostname) { AtomicInteger() }.incrementAndGet()
        return answer(hostname, call)
    }

    fun lookups(host: String): Int = calls[host]?.get() ?: 0
}

/**
 * The production policy, except that a loopback address is connectable, so that a local [MockWebServer] can stand for a
 * public site. Only the client of the tests uses it: the fetcher under test validates every URL with the strict policy.
 */
class LoopbackReachablePolicy : OutboundUrlPolicy() {
    override fun isDisallowedAddress(address: InetAddress): Boolean =
        !address.isLoopbackAddress && super.isDisallowedAddress(address)
}

/** The address every test server listens on: the IPv4 loopback literal, never a name that could resolve elsewhere. */
val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

/** A [MockWebServer] bound to [LOOPBACK] on a free port. */
fun loopbackServer(): MockWebServer = MockWebServer().apply { start(LOOPBACK, 0) }

fun MockWebServer.address(): InetAddress = LOOPBACK

fun redirectTo(location: String, status: Int = 302): MockResponse =
    MockResponse().setResponseCode(status).addHeader("Location", location)

fun page(body: String, contentType: String = "text/html; charset=utf-8"): MockResponse =
    MockResponse().setResponseCode(200).addHeader("Content-Type", contentType).setBody(body)

/**
 * A [WebFetcher] over a client that resolves through [dns] and the production address rules (loopback excepted), keeps no
 * idle connection, and validates URLs with the strict policy (plain http allowed, as the mock servers speak it).
 */
class WebFetchHarness(
    val dns: StubDns,
    val config: WebFetchConfig = WebFetchConfig(),
    integrationDomains: DomainAllowlist = DomainAllowlist.ANY,
    platformDomains: DomainAllowlist = DomainAllowlist.ANY,
    tweak: (OkHttpClient) -> OkHttpClient = { it },
) : AutoCloseable {
    private val holder = HttpClientHolder(LoopbackReachablePolicy(), dns = dns, reuseConnections = false)

    val fetcher = WebFetcher(
        client = tweak(holder.client),
        policy = OutboundUrlPolicy(allowPlainHttp = true),
        config = config,
        integrationDomains = integrationDomains,
        platformDomains = platformDomains,
    )

    override fun close() = holder.shutdown()
}
