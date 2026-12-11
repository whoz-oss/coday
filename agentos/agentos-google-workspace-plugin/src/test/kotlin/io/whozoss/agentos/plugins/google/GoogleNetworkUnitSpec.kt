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
import okio.Buffer

class GoogleNetworkUnitSpec : StringSpec({
    // The origin is a parameter of the transport (it comes from the platform connection policy), not a constant.
    val origin = "https://www.googleapis.com:443"
    fun ok(chain: Interceptor.Chain, body: String = "{}", code: Int = 200) = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
        .code(code).message("OK").header("Content-Type", "application/json").body(body.toResponseBody("application/json".toMediaType())).build()

    "synthetic interceptor exercises fixed Google origin auth and no redirects" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            val client = holder.client.newBuilder().addInterceptor(Interceptor { chain ->
                chain.request().url.host shouldBe "www.googleapis.com"
                chain.request().url.scheme shouldBe "https"
                chain.request().url.port shouldBe 443
                chain.request().method shouldBe "GET"
                chain.request().header("Authorization") shouldBe "Bearer synthetic-token"
                ok(chain)
            }).build()
            GoogleHttpTransport(client, origin).send(GoogleRequest("/drive/v3/files/good"), "synthetic-token").text shouldBe "{}"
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
                shouldThrow<Refusal> { GoogleHttpTransport(client, origin).send(GoogleRequest(it), "synthetic-token") }.code shouldBe "UNSUPPORTED"
            }
        } finally { holder.shutdown() }
    }
    "a POST reaches the two write routes only: never a send, an update, a delete or a read route" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            val client = holder.client.newBuilder().addInterceptor { error("Unexpected network attempt") }.build()
            val transport = GoogleHttpTransport(client, origin)
            listOf(
                "/gmail/v1/users/me/drafts/d1/send", "/gmail/v1/users/me/drafts/send", "/gmail/v1/users/me/messages/send",
                "/gmail/v1/users/me/messages", "/gmail/v1/users/me/drafts/d1", "/calendar/v3/calendars/primary/events/e1",
                "/calendar/v3/calendars/primary/events/import", "/calendar/v3/calendars/primary/events/quickAdd", "/drive/v3/files",
                "/calendar/v3/calendars/../events",
            ).forEach { path ->
                shouldThrow<Refusal> { transport.send(GoogleRequest(path, method = GoogleMethod.POST, jsonBody = "{}"), "synthetic-token") }.code shouldBe "UNSUPPORTED"
            }
            // A write route is readable only as the drafts list, and a write never goes without its body nor as a file download.
            shouldThrow<Refusal> { transport.send(GoogleRequest("/gmail/v1/users/me/drafts/d1/send"), "synthetic-token") }.code shouldBe "UNSUPPORTED"
            shouldThrow<Refusal> { transport.send(GoogleRequest("/gmail/v1/users/me/drafts", method = GoogleMethod.POST), "synthetic-token") }.code shouldBe "UNSUPPORTED"
            shouldThrow<Refusal> { transport.send(GoogleRequest("/drive/v3/files/good", jsonBody = "{}"), "synthetic-token") }.code shouldBe "UNSUPPORTED"
            shouldThrow<Refusal> {
                transport.send(GoogleRequest("/gmail/v1/users/me/drafts", content = true, method = GoogleMethod.POST, jsonBody = "{}"), "synthetic-token")
            }.code shouldBe "UNSUPPORTED"
            shouldThrow<Refusal> {
                transport.send(GoogleRequest("/gmail/v1/users/me/drafts", method = GoogleMethod.POST, jsonBody = "x".repeat(GoogleRequest.MAX_REQUEST_BODY_BYTES + 1)), "synthetic-token")
            }.code shouldBe "LIMIT_EXCEEDED"
        } finally { holder.shutdown() }
    }
    "a write is sent once, as JSON, and a refusal of Google gives only its status" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            var calls = 0
            val bodies = mutableListOf<String>()
            val client = holder.client.newBuilder().addInterceptor(Interceptor { chain ->
                calls++
                chain.request().method shouldBe "POST"
                chain.request().body!!.contentType().toString() shouldBe "application/json; charset=utf-8"
                bodies.add(Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8())
                if (calls == 1) ok(chain, """{"id":"d1"}""") else ok(chain, "SECRET", code = 503)
            }).build()
            val transport = GoogleHttpTransport(client, origin)
            val draft = GoogleRequest("/gmail/v1/users/me/drafts", method = GoogleMethod.POST, jsonBody = """{"message":{"raw":"abc"}}""")
            transport.send(draft, "synthetic-token").text shouldBe """{"id":"d1"}"""
            val failed = transport.send(GoogleRequest("/calendar/v3/calendars/primary/events", method = GoogleMethod.POST, jsonBody = "{}"), "synthetic-token")
            failed.status shouldBe 503
            failed.body.size shouldBe 0
            calls shouldBe 2
            bodies shouldBe listOf("""{"message":{"raw":"abc"}}""", "{}")
        } finally { holder.shutdown() }
    }
    "a Drive upload reaches the create and update routes only, as multipart, with a fixed query" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            val client = holder.client.newBuilder().addInterceptor { error("Unexpected network attempt") }.build()
            val transport = GoogleHttpTransport(client, origin)
            val body = GoogleUpload("multipart/related; boundary=agentos-abc", "x".toByteArray())
            val query = mapOf("uploadType" to "multipart", "supportsAllDrives" to "true")
            listOf(
                GoogleRequest("/upload/drive/v3/files/f1", query, method = GoogleMethod.POST, upload = body),
                GoogleRequest("/upload/drive/v3/files", query, method = GoogleMethod.PATCH, upload = body),
                GoogleRequest("/upload/drive/v3/files", query, upload = body),
                GoogleRequest("/drive/v3/files/f1", query, method = GoogleMethod.PATCH, upload = body),
                GoogleRequest("/drive/v3/files/f1/copy", query, method = GoogleMethod.POST, upload = body),
                GoogleRequest("/upload/drive/v3/files/f1/permissions", query, method = GoogleMethod.PATCH, upload = body),
                GoogleRequest("/upload/drive/v3/files/f1", query + ("addParents" to "other"), method = GoogleMethod.PATCH, upload = body),
                GoogleRequest("/upload/drive/v3/files/f1", query + ("removeParents" to "DRIVE_B"), method = GoogleMethod.PATCH, upload = body),
                GoogleRequest("/upload/drive/v3/files", mapOf("uploadType" to "resumable"), method = GoogleMethod.POST, upload = body),
                GoogleRequest("/upload/drive/v3/files", query, method = GoogleMethod.POST, upload = GoogleUpload("application/json", "{}".toByteArray())),
                GoogleRequest("/upload/drive/v3/files", query, method = GoogleMethod.POST, jsonBody = "{}", upload = body),
                GoogleRequest("/upload/drive/v3/files", query, method = GoogleMethod.POST, jsonBody = "{}"),
                GoogleRequest("/calendar/v3/calendars/primary/events", method = GoogleMethod.PATCH, jsonBody = "{}"),
            ).forEach { request ->
                shouldThrow<Refusal> { transport.send(request, "synthetic-token") }.code shouldBe "UNSUPPORTED"
            }
            shouldThrow<Refusal> {
                transport.send(GoogleRequest("/upload/drive/v3/files", query, method = GoogleMethod.POST,
                    upload = GoogleUpload(body.contentType, ByteArray(GoogleRequest.MAX_UPLOAD_REQUEST_BYTES + 1))), "synthetic-token")
            }.code shouldBe "LIMIT_EXCEEDED"
        } finally { holder.shutdown() }
    }
    "a Drive upload and a Drive update are sent once, with the multipart body as it was built" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            val seen = mutableListOf<Triple<String, String, String>>()
            val client = holder.client.newBuilder().addInterceptor(Interceptor { chain ->
                val request = chain.request()
                seen.add(Triple(request.method, request.url.encodedPath, request.body!!.contentType().toString()))
                Buffer().also { request.body!!.writeTo(it) }.readUtf8() shouldBe "--agentos-abc\r\nbody"
                ok(chain, """{"id":"f1"}""")
            }).build()
            val transport = GoogleHttpTransport(client, origin)
            val body = GoogleUpload("multipart/related; boundary=agentos-abc", "--agentos-abc\r\nbody".toByteArray())
            val query = mapOf("uploadType" to "multipart", "supportsAllDrives" to "true", "fields" to "id")
            transport.send(GoogleRequest("/upload/drive/v3/files", query, method = GoogleMethod.POST, upload = body), "synthetic-token").status shouldBe 200
            transport.send(GoogleRequest("/upload/drive/v3/files/f1", query, method = GoogleMethod.PATCH, upload = body), "synthetic-token").status shouldBe 200
            seen shouldBe listOf(
                Triple("POST", "/upload/drive/v3/files", "multipart/related; boundary=agentos-abc"),
                Triple("PATCH", "/upload/drive/v3/files/f1", "multipart/related; boundary=agentos-abc"),
            )
        } finally { holder.shutdown() }
    }
    "transport talks to the origin it was given and to nothing else" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            var host: String? = null
            val client = holder.client.newBuilder().addInterceptor(Interceptor { chain ->
                host = chain.request().url.host
                ok(chain)
            }).build()
            GoogleHttpTransport(client, "https://oauth2.googleapis.com:443").send(GoogleRequest("/drive/v3/files/good"), "synthetic-token")
            host shouldBe "oauth2.googleapis.com"
        } finally { holder.shutdown() }
    }
    "transport refuses an origin that is not a plain https origin" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            val client = holder.client.newBuilder().addInterceptor { error("Unexpected network attempt") }.build()
            listOf("http://www.googleapis.com", "https://www.googleapis.com/some/path", "https://user:pass@www.googleapis.com", "not a url", "").forEach {
                shouldThrow<Refusal> { GoogleHttpTransport(client, it).send(GoogleRequest("/drive/v3/files/good"), "synthetic-token") }.code shouldBe "UPSTREAM_ERROR"
            }
        } finally { holder.shutdown() }
    }
    "an MCP refusal of the token keeps only its codes and the scopes Google names, never its message" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            val client = holder.client.newBuilder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden")
                    .header("WWW-Authenticate", "Bearer realm=\"https://accounts.google.com/\", error=\"insufficient_scope\", " +
                        "scope=\"https://www.googleapis.com/auth/calendar.events SECRET\"")
                    .body("""{"error":{"message":"SECRET detail","status":"PERMISSION_DENIED","details":[{"reason":"ACCESS_TOKEN_SCOPE_INSUFFICIENT"}]}}"""
                        .toResponseBody("application/json".toMediaType())).build()
            }.build()
            val answer = GoogleMcpHttpTransport(client, "https://calendarmcp.googleapis.com/mcp/v1self").post("{}", "synthetic-token", 1024, false)
            answer.status shouldBe 403
            answer.body.size shouldBe 0
            answer.refusalDetail shouldBe "insufficient_scope, ACCESS_TOKEN_SCOPE_INSUFFICIENT, needs https://www.googleapis.com/auth/calendar.events"
        } finally { holder.shutdown() }
    }
    "an MCP refusal of a request keeps its status and the fields Google names, never their description" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            val client = holder.client.newBuilder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(400).message("Bad Request")
                    .body("""{"error":{"code":400,"message":"SECRET","status":"INVALID_ARGUMENT","details":[{"fieldViolations":[{"field":"startTime","description":"SECRET"}]}]}}"""
                        .toResponseBody("application/json".toMediaType())).build()
            }.build()
            val answer = GoogleMcpHttpTransport(client, "https://calendarmcp.googleapis.com/mcp/v1self").post("{}", "synthetic-token", 1024, false)
            answer.status shouldBe 400
            answer.refusalDetail shouldBe "INVALID_ARGUMENT, fields startTime"
        } finally { holder.shutdown() }
    }
    "an MCP server refusing the message itself keeps its JSON-RPC code, never its message" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            val client = holder.client.newBuilder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(400).message("Bad Request")
                    .body("""{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"SECRET invalid params"}}"""
                        .toResponseBody("application/json".toMediaType())).build()
            }.build()
            val answer = GoogleMcpHttpTransport(client, "https://calendarmcp.googleapis.com/mcp/v1self").post("{}", "synthetic-token", 1024, false)
            answer.status shouldBe 400
            answer.refusalDetail shouldBe "MCP -32602"
        } finally { holder.shutdown() }
    }
    "transport refuses oversized bodies using reused bounded reader" {
        val holder = HttpClientHolder(OutboundUrlPolicy())
        try {
            val client = holder.client.newBuilder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("x".repeat(262145).toResponseBody("text/plain".toMediaType())).build()
            }.build()
            shouldThrow<Refusal> { GoogleHttpTransport(client, origin).send(GoogleRequest("/drive/v3/files/good"), "synthetic-token") }.code shouldBe "LIMIT_EXCEEDED"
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
            transport.send(big, "synthetic-token").body.toList() shouldBe pdf.toList()
            val small = big.copy(maxBytes = 3)
            shouldThrow<Refusal> { transport.send(small, "synthetic-token") }.code shouldBe "LIMIT_EXCEEDED"
            transport.send(GoogleRequest("/drive/v3/files/good"), "synthetic-token")
            accepts shouldBe listOf("*/*", "*/*", "application/json")
        } finally { holder.shutdown() }
    }
})
