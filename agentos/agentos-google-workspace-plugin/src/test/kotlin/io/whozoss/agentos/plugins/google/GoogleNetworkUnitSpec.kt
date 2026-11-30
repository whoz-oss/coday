package io.whozoss.agentos.plugins.google

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.assertions.throwables.shouldThrow
import io.whozoss.agentos.plugins.http.net.HttpClientHolder
import io.whozoss.agentos.plugins.http.net.OutboundUrlPolicy
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType

class GoogleNetworkUnitSpec : StringSpec({
    // The origin is a parameter of the transport (it comes from the platform connection policy), not a constant.
    val origin = "https://www.googleapis.com:443"

    "synthetic interceptor exercises fixed Google origin auth and no redirects" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            val client = holder.client.newBuilder().addInterceptor(Interceptor { chain ->
                chain.request().url.host shouldBe "www.googleapis.com"
                chain.request().url.scheme shouldBe "https"
                chain.request().url.port shouldBe 443
                chain.request().method shouldBe "GET"
                chain.request().header("Authorization") shouldBe "Bearer synthetic-token"
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", "application/json").body("{}".toResponseBody("application/json".toMediaType())).build()
            }).build()
            GoogleHttpTransport(client, origin).get(GoogleRequest("/drive/v3/files/good"), "synthetic-token").text shouldBe "{}"
            client.followRedirects shouldBe false
            client.followSslRedirects shouldBe false
            client.retryOnConnectionFailure shouldBe false
        } finally { holder.shutdown() }
    }
    "transport refuses arbitrary paths even under allowed Google prefixes" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            val client = holder.client.newBuilder().addInterceptor { error("Unexpected network attempt") }.build()
            listOf("/drive/v3/files/good/permissions", "/gmail/v1/users/me/settings", "/calendar/v3/calendars/team/acl", "/drive/v3/files/../secret", "https://evil.test").forEach {
                shouldThrow<Refusal> { GoogleHttpTransport(client, origin).get(GoogleRequest(it), "synthetic-token") }.code shouldBe "UNSUPPORTED"
            }
        } finally { holder.shutdown() }
    }
    "transport talks to the origin it was given and to nothing else" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            var host: String? = null
            val client = holder.client.newBuilder().addInterceptor(Interceptor { chain ->
                host = chain.request().url.host
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", "application/json").body("{}".toResponseBody("application/json".toMediaType())).build()
            }).build()
            GoogleHttpTransport(client, "https://oauth2.googleapis.com:443").get(GoogleRequest("/drive/v3/files/good"), "synthetic-token")
            host shouldBe "oauth2.googleapis.com"
        } finally { holder.shutdown() }
    }
    "transport refuses an origin that is not a plain https origin" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            val client = holder.client.newBuilder().addInterceptor { error("Unexpected network attempt") }.build()
            listOf("http://www.googleapis.com", "https://www.googleapis.com/some/path", "https://user:pass@www.googleapis.com", "not a url", "").forEach {
                shouldThrow<Refusal> { GoogleHttpTransport(client, it).get(GoogleRequest("/drive/v3/files/good"), "synthetic-token") }.code shouldBe "UPSTREAM_ERROR"
            }
        } finally { holder.shutdown() }
    }
    "transport refuses oversized bodies using reused bounded reader" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            val client = holder.client.newBuilder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("x".repeat(262145).toResponseBody("text/plain".toMediaType())).build()
            }.build()
            shouldThrow<Refusal> { GoogleHttpTransport(client, origin).get(GoogleRequest("/drive/v3/files/good"), "synthetic-token") }.code shouldBe "LIMIT_EXCEEDED"
        } finally { holder.shutdown() }
    }
    "a content request accepts any type, keeps the bytes as they are and is capped at its own limit" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            val pdf = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x00, 0xFF.toByte(), 0x0A)
            val accepts = mutableListOf<String?>()
            val client = holder.client.newBuilder().addInterceptor { chain ->
                accepts.add(chain.request().header("Accept"))
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", "application/pdf").body(pdf.toResponseBody("application/pdf".toMediaType())).build()
            }.build()
            val transport = GoogleHttpTransport(client, origin)
            val big = GoogleRequest("/drive/v3/files/good", mapOf("alt" to "media"), content = true, maxBytes = 1024)
            transport.get(big, "synthetic-token").body.toList() shouldBe pdf.toList()
            val small = big.copy(maxBytes = 3)
            shouldThrow<Refusal> { transport.get(small, "synthetic-token") }.code shouldBe "LIMIT_EXCEEDED"
            transport.get(GoogleRequest("/drive/v3/files/good"), "synthetic-token")
            accepts shouldBe listOf("*/*", "*/*", "application/json")
        } finally { holder.shutdown() }
    }
})
