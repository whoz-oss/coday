package io.whozoss.agentos.plugins.http.web

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.IsolationMode
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.whozoss.agentos.plugins.http.HttpApiErrors
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import java.net.UnknownHostException

class WebFetcherUnitSpec : StringSpec({
    isolationMode = IsolationMode.InstancePerLeaf

    val site = loopbackServer()
    val target = loopbackServer()
    val private = InetAddress.getByName("10.0.0.5")
    val opened = mutableListOf<AutoCloseable>()
    afterSpec {
        site.shutdown()
        target.shutdown()
        opened.forEach { it.close() }
    }

    /** Every listed name resolves to the mock `site`. */
    fun siteDns(vararg names: String) =
        StubDns { host, _ -> if (host in names) listOf(site.address()) else throw UnknownHostException("unknown test host") }

    fun harness(
        dns: StubDns,
        config: WebFetchConfig = WebFetchConfig(),
        integration: DomainAllowlist = DomainAllowlist.ANY,
        platform: DomainAllowlist = DomainAllowlist.ANY,
    ): WebFetchHarness = WebFetchHarness(dns, config, integration, platform).also(opened::add)

    fun siteUrl(path: String = "/", host: String = "public.test") = "http://$host:${site.port}$path"

    fun WebFetchResult.refusal(): WebFetchResult.Refused = shouldBeInstanceOf<WebFetchResult.Refused>()

    // --- redirects ---

    "follows a relative redirect and reports the hops" {
        site.enqueue(redirectTo("/final"))
        site.enqueue(page("<p>done</p>"))
        val result = harness(siteDns("public.test")).fetcher.fetch(siteUrl("/start"))
        val body = result.shouldBeInstanceOf<WebFetchResult.Page>()
        body.redirects shouldBe 1
        body.host shouldBe "public.test"
        String(body.bytes) shouldBe "<p>done</p>"
        site.takeRequest().path shouldBe "/start"
        site.takeRequest().path shouldBe "/final"
    }

    "refuses a redirect to a loopback address and never sends a request there" {
        site.enqueue(redirectTo("http://127.0.0.1:${target.port}/private"))
        val result = harness(siteDns("public.test")).fetcher.fetch(siteUrl())
        result.refusal().errorType shouldBe HttpApiErrors.URL_POLICY_REJECTED
        target.requestCount shouldBe 0
    }

    "refuses a redirect to a private https address" {
        site.enqueue(redirectTo("https://10.0.0.5/admin"))
        val result = harness(siteDns("public.test")).fetcher.fetch(siteUrl())
        result.refusal().errorType shouldBe HttpApiErrors.URL_POLICY_REJECTED
        site.requestCount shouldBe 1
    }

    "refuses a redirect to a host name that resolves to a private address" {
        val dns = StubDns { host, _ ->
            if (host == "public.test") listOf(site.address()) else listOf(private)
        }
        site.enqueue(redirectTo("http://private.test:${target.port}/x"))
        val result = harness(dns).fetcher.fetch(siteUrl())
        val refused = result.refusal()
        refused.errorType shouldBe HttpApiErrors.URL_POLICY_REJECTED
        refused.message shouldContain "address that is not allowed"
        (dns.lookups("private.test") >= 1) shouldBe true
        target.requestCount shouldBe 0
    }

    "refuses a redirect to an internal host name without looking it up" {
        val dns = siteDns("public.test")
        site.enqueue(redirectTo("http://metadata.google.internal/latest"))
        val result = harness(dns).fetcher.fetch(siteUrl())
        result.refusal().errorType shouldBe HttpApiErrors.URL_POLICY_REJECTED
        dns.lookups("metadata.google.internal") shouldBe 0
    }

    "refuses a redirect beyond the cap" {
        site.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = redirectTo("/loop")
        }
        val result = harness(siteDns("public.test"), WebFetchConfig(maxRedirects = 3)).fetcher.fetch(siteUrl())
        result.refusal().message shouldContain "more than 3 redirects"
        site.requestCount shouldBe 4
    }

    "a cap of zero refuses the first redirect" {
        site.enqueue(redirectTo("/next"))
        val result = harness(siteDns("public.test"), WebFetchConfig(maxRedirects = 0)).fetcher.fetch(siteUrl())
        result.refusal().message shouldContain "more than 0 redirects"
        site.requestCount shouldBe 1
    }

    "refuses a redirect without a target" {
        site.enqueue(MockResponse().setResponseCode(302))
        val result = harness(siteDns("public.test")).fetcher.fetch(siteUrl())
        result.refusal().errorType shouldBe WebFetchErrors.REDIRECT_REFUSED
    }

    "refuses a redirect from https to http" {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("secure.test").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val secure = MockWebServer().apply {
            useHttps(serverTls.sslSocketFactory(), false)
            start(LOOPBACK, 0)
        }
        try {
            secure.enqueue(redirectTo("http://public.test:${site.port}/plain"))
            val dns = StubDns { _, _ -> listOf(secure.address()) }
            val tlsHarness = WebFetchHarness(dns) { client ->
                client.newBuilder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).build()
            }.also(opened::add)
            val result = tlsHarness.fetcher.fetch("https://secure.test:${secure.port}/")
            result.refusal().errorType shouldBe WebFetchErrors.REDIRECT_REFUSED
            result.refusal().message shouldContain "https to http"
            site.requestCount shouldBe 0
        } finally {
            secure.shutdown()
        }
    }

    // --- name resolution ---

    "refuses a name whose address changes to a private one at the second lookup" {
        val dns = StubDns { _, call -> if (call == 1) listOf(site.address()) else listOf(private) }
        site.enqueue(page("first", "text/plain"))
        val fetcher = harness(dns).fetcher
        fetcher.fetch(siteUrl(host = "rebind.test")).shouldBeInstanceOf<WebFetchResult.Page>()
        val second = fetcher.fetch(siteUrl(host = "rebind.test"))
        second.refusal().errorType shouldBe HttpApiErrors.URL_POLICY_REJECTED
        site.requestCount shouldBe 1
    }

    "refuses a redirect back to the same name once it resolves to a private address" {
        val dns = StubDns { _, call -> if (call == 1) listOf(site.address()) else listOf(private) }
        site.enqueue(redirectTo("http://rebind.test:${site.port}/again"))
        val result = harness(dns).fetcher.fetch(siteUrl(host = "rebind.test"))
        result.refusal().errorType shouldBe HttpApiErrors.URL_POLICY_REJECTED
        site.requestCount shouldBe 1
        (dns.lookups("rebind.test") >= 2) shouldBe true
    }

    "refuses a URL that is not acceptable before any lookup" {
        val dns = siteDns("public.test")
        listOf("ftp://public.test/x", "http://user:pw@public.test/", "http://127.0.0.1/", "http://[::1]/", "not a url")
            .forEach { url ->
                harness(dns).fetcher.fetch(url).refusal().errorType shouldBe HttpApiErrors.URL_POLICY_REJECTED
            }
        dns.lookups("public.test") shouldBe 0
    }

    // --- body, content type, time ---

    "cuts the body at the byte cap and says so" {
        site.enqueue(page("x".repeat(10_000), "text/plain"))
        val result = harness(siteDns("public.test"), WebFetchConfig(maxResponseBytes = 1024)).fetcher.fetch(siteUrl())
        val body = result.shouldBeInstanceOf<WebFetchResult.Page>()
        body.bytes.size shouldBe 1024
        body.truncated shouldBe true
    }

    "does not flag a body that fits the cap" {
        site.enqueue(page("small", "text/plain"))
        val body = harness(siteDns("public.test")).fetcher.fetch(siteUrl()).shouldBeInstanceOf<WebFetchResult.Page>()
        body.truncated shouldBe false
    }

    listOf("image/png", "application/pdf", "application/octet-stream", "audio/mpeg", "application/zip").forEach { type ->
        "refuses the content type $type" {
            site.enqueue(page("binary", type))
            val refused = harness(siteDns("public.test")).fetcher.fetch(siteUrl()).refusal()
            refused.errorType shouldBe WebFetchErrors.CONTENT_TYPE_REFUSED
            refused.message shouldContain type
        }
    }

    listOf("text/html", "text/plain", "application/json", "application/xml", "application/ld+json", "application/atom+xml")
        .forEach { type ->
            "accepts the content type $type" {
                site.enqueue(page("content", type))
                harness(siteDns("public.test")).fetcher.fetch(siteUrl()).shouldBeInstanceOf<WebFetchResult.Page>()
            }
        }

    "answers a client error without the body" {
        site.enqueue(MockResponse().setResponseCode(404).setBody("body-that-must-not-be-echoed"))
        val refused = harness(siteDns("public.test")).fetcher.fetch(siteUrl()).refusal()
        refused.errorType shouldBe HttpApiErrors.HTTP_CLIENT_ERROR
        refused.message shouldContain "404"
        refused.message shouldNotContain "body-that-must"
    }

    "gives up when the server stops answering" {
        site.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val config = WebFetchConfig(readTimeoutSeconds = 1, timeoutSeconds = 10)
        val refused = harness(siteDns("public.test"), config).fetcher.fetch(siteUrl()).refusal()
        refused.errorType shouldBe WebFetchErrors.TIMEOUT
    }

    "gives up when the whole fetch exceeds its budget" {
        site.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val config = WebFetchConfig(readTimeoutSeconds = 30, timeoutSeconds = 1)
        val refused = harness(siteDns("public.test"), config).fetcher.fetch(siteUrl()).refusal()
        refused.errorType shouldBe WebFetchErrors.TIMEOUT
    }

    "reports a host that cannot be resolved without naming the URL" {
        val refused = harness(siteDns("public.test")).fetcher.fetch("http://nowhere.test/secret?token=abc123").refusal()
        refused.errorType shouldBe HttpApiErrors.TRANSPORT_ERROR
        refused.message shouldNotContain "abc123"
        refused.message shouldNotContain "secret"
    }

    // --- allowed domains ---

    "reaches a host of the allowlist and refuses the others before any lookup" {
        val dns = siteDns("allowed.test", "other.test")
        val allowed = DomainAllowlist.of(listOf("allowed.test"))
        site.enqueue(page("ok", "text/plain"))
        val fetcher = harness(dns, integration = allowed).fetcher
        fetcher.fetch(siteUrl(host = "allowed.test")).shouldBeInstanceOf<WebFetchResult.Page>()
        val refused = fetcher.fetch(siteUrl(host = "other.test")).refusal()
        refused.errorType shouldBe WebFetchErrors.DOMAIN_NOT_ALLOWED
        refused.message shouldContain "other.test"
        dns.lookups("other.test") shouldBe 0
    }

    "matches a wildcard below the domain and not the domain itself" {
        val dns = siteDns("docs.example.test", "example.test")
        val wildcard = DomainAllowlist.of(listOf("*.example.test"))
        site.enqueue(page("ok", "text/plain"))
        val fetcher = harness(dns, integration = wildcard).fetcher
        fetcher.fetch(siteUrl(host = "docs.example.test")).shouldBeInstanceOf<WebFetchResult.Page>()
        fetcher.fetch(siteUrl(host = "example.test")).refusal().errorType shouldBe WebFetchErrors.DOMAIN_NOT_ALLOWED
    }

    "refuses a redirect that leaves the allowlist" {
        val dns = siteDns("allowed.test", "other.test")
        site.enqueue(redirectTo("http://other.test:${target.port}/x"))
        val result = harness(dns, integration = DomainAllowlist.of(listOf("allowed.test"))).fetcher
            .fetch(siteUrl(host = "allowed.test"))
        result.refusal().errorType shouldBe WebFetchErrors.DOMAIN_NOT_ALLOWED
        dns.lookups("other.test") shouldBe 0
        target.requestCount shouldBe 0
    }

    "the platform list applies on top of the integration list" {
        val dns = siteDns("allowed.test", "wide.test")
        val integration = DomainAllowlist.of(listOf("allowed.test", "wide.test"))
        val platform = DomainAllowlist.of(listOf("allowed.test"))
        site.enqueue(page("ok", "text/plain"))
        val fetcher = harness(dns, integration = integration, platform = platform).fetcher
        fetcher.fetch(siteUrl(host = "allowed.test")).shouldBeInstanceOf<WebFetchResult.Page>()
        fetcher.fetch(siteUrl(host = "wide.test")).refusal().errorType shouldBe WebFetchErrors.DOMAIN_NOT_ALLOWED
    }

    "an empty allowlist restricts nothing and the fail-closed list permits nothing" {
        val dns = siteDns("public.test")
        site.enqueue(page("ok", "text/plain"))
        harness(dns).fetcher.fetch(siteUrl()).shouldBeInstanceOf<WebFetchResult.Page>()
        harness(dns, platform = DomainAllowlist.NONE).fetcher.fetch(siteUrl()).refusal().errorType shouldBe
            WebFetchErrors.DOMAIN_NOT_ALLOWED
    }

    "rejects an allowlist entry it cannot read" {
        shouldThrow<IllegalArgumentException> { DomainAllowlist.of(listOf("not a host")) }
    }
})
