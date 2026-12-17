package io.whozoss.agentos.chatbridge

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.config.ObjectMapperConfiguration
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [HttpChatBridgeAnswerClient] against a JDK HTTP server on a random port: what the bridge receives, and that no
 * failure of the bridge ever reaches the caller.
 */
class HttpChatBridgeAnswerClientUnitSpec :
    StringSpec({
        val secret = "client-test-signing-secret-0123456789"
        val objectMapper: ObjectMapper = ObjectMapperConfiguration().jacksonObjectMapper(Jackson2ObjectMapperBuilder())
        val fixedNow = Instant.parse("2026-01-01T09:00:00Z")
        val clock = Clock.fixed(fixedNow, ZoneOffset.UTC)

        class Received(
            val method: String,
            val headers: Map<String, String>,
            val body: ByteArray,
        )

        class Bridge(
            private val status: Int,
        ) {
            val received = CopyOnWriteArrayList<Received>()
            private val server: HttpServer =
                HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                    createContext("/product/answers") { exchange ->
                        received +=
                            Received(
                                method = exchange.requestMethod,
                                headers = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() },
                                body = exchange.requestBody.readAllBytes(),
                            )
                        exchange.sendResponseHeaders(status, -1)
                        exchange.close()
                    }
                    start()
                }

            val url: String = "http://127.0.0.1:${server.address.port}/product/answers"

            fun stop() = server.stop(0)
        }

        fun clientFor(
            url: String,
            signature: ChatBridgeProperties.SignatureScheme = ChatBridgeProperties.SignatureScheme(),
        ) =
            HttpChatBridgeAnswerClient(
                properties =
                    ChatBridgeProperties(
                        enabled = true,
                        inboundToken = "t",
                        signingSecret = secret,
                        answerUrl = url,
                        signature = signature,
                        answerTimeoutMs = 2_000,
                    ),
                objectMapper = objectMapper,
                clock = clock,
            )

        val callback =
            AnswerCallback(
                eventId = "6f1c2a9e",
                answers = listOf(AnswerCallback.Answer(answerId = "case-1", markdown = "Three missions: é — 日本")),
            )

        "the answer is a signed POST the bridge can verify over the bytes it received" {
            val bridge = Bridge(200)
            try {
                clientFor(bridge.url).post(callback)

                val request = bridge.received.single()
                request.method shouldBe "POST"
                request.headers["content-type"] shouldBe "application/json; charset=UTF-8"
                request.headers["x-lumisdata-timestamp"] shouldBe fixedNow.epochSecond.toString()
                ChatBridgeSignature.verify(
                    scheme = ChatBridgeProperties.SignatureScheme(),
                    secret = secret,
                    timestampHeader = request.headers["x-lumisdata-timestamp"],
                    signatureHeader = request.headers["x-lumisdata-signature"],
                    rawBody = request.body,
                    now = fixedNow,
                    toleranceSeconds = 300,
                ) shouldBe true
            } finally {
                bridge.stop()
            }
        }

        "the answer is sent under the configured header names, signed with the configured scheme" {
            val custom = ChatBridgeProperties.SignatureScheme("v1", "HmacSHA512", "X-Bridge-Time", "X-Bridge-Sig")
            val bridge = Bridge(200)
            try {
                clientFor(bridge.url, custom).post(callback)

                val request = bridge.received.single()
                request.headers.keys.none { it.startsWith("x-lumisdata") } shouldBe true
                ChatBridgeSignature.verify(
                    custom, secret, request.headers["x-bridge-time"], request.headers["x-bridge-sig"], request.body, fixedNow, 300,
                ) shouldBe true
            } finally {
                bridge.stop()
            }
        }

        "the body is the contract: event id, sequence, last and the answers, with the case id as answer id" {
            val bridge = Bridge(200)
            try {
                clientFor(bridge.url).post(callback)

                val json = objectMapper.readTree(bridge.received.single().body)
                json["eventId"].asText() shouldBe "6f1c2a9e"
                json["sequence"].asInt() shouldBe 0
                json["last"].asBoolean() shouldBe true
                json["answers"].single()["answerId"].asText() shouldBe "case-1"
                json["answers"].single()["markdown"].asText() shouldBe "Three missions: é — 日本"
            } finally {
                bridge.stop()
            }
        }

        "a signature made with another secret is not accepted by the bridge" {
            val bridge = Bridge(200)
            try {
                clientFor(bridge.url).post(callback)

                val request = bridge.received.single()
                ChatBridgeSignature.verify(
                    scheme = ChatBridgeProperties.SignatureScheme(),
                    secret = "another-secret-0123456789-0123456789",
                    timestampHeader = request.headers["x-lumisdata-timestamp"],
                    signatureHeader = request.headers["x-lumisdata-signature"],
                    rawBody = request.body,
                    now = fixedNow,
                    toleranceSeconds = 300,
                ) shouldBe false
            } finally {
                bridge.stop()
            }
        }

        "a 500 from the bridge does not throw, and is not retried" {
            val bridge = Bridge(500)
            try {
                clientFor(bridge.url).post(callback)

                bridge.received.size shouldBe 1
            } finally {
                bridge.stop()
            }
        }

        "a 404 from the bridge (event unknown or expired) does not throw, and is not retried" {
            val bridge = Bridge(404)
            try {
                clientFor(bridge.url).post(callback)

                bridge.received.size shouldBe 1
            } finally {
                bridge.stop()
            }
        }

        "a bridge that cannot be reached does not throw" {
            val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

            clientFor("http://127.0.0.1:$closedPort/product/answers").post(callback)
        }

        "postDelivered says whether the bridge took the callback: true on a 2xx, false on a refusal, a server error and an unreachable bridge" {
            listOf(200 to true, 204 to true, 404 to false, 401 to false, 500 to false).forEach { (status, expected) ->
                val bridge = Bridge(status)
                try {
                    clientFor(bridge.url).postDelivered(callback) shouldBe expected
                } finally {
                    bridge.stop()
                }
            }
            val closedPort = ServerSocket(0).use { it.localPort }

            clientFor("http://127.0.0.1:$closedPort/product/answers").postDelivered(callback) shouldBe false
        }
    })
