package io.whozoss.agentos.chatbridge

import com.fasterxml.jackson.databind.JsonNode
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
 * [HttpChatBridgeMessageClient] against a JDK HTTP server on a random port: what the bridge receives on `/product/messages` and
 * `/product/messages/status`, how each answer of the bridge is read, and that no failure of the bridge ever reaches the caller.
 */
class HttpChatBridgeMessageClientUnitSpec :
    StringSpec({
        val secret = "client-test-signing-secret-0123456789"
        val objectMapper: ObjectMapper = ObjectMapperConfiguration().jacksonObjectMapper(Jackson2ObjectMapperBuilder())
        val fixedNow = Instant.parse("2026-01-01T09:00:00Z")
        val clock = Clock.fixed(fixedNow, ZoneOffset.UTC)

        class Received(
            val path: String,
            val method: String,
            val headers: Map<String, String>,
            val body: ByteArray,
        )

        /** A bridge that answers each path with a status and a body. */
        class Bridge(
            private val sendStatus: Int = 202,
            private val statusStatus: Int = 200,
            private val statusBody: String = """{"messageId":"m","recipients":[{"index":0,"status":"SENT","channel":"SLACK","conversationId":"D1","threadId":"1797426563.881159","attempts":1}]}""",
        ) {
            val received = CopyOnWriteArrayList<Received>()
            private val server: HttpServer =
                HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                    fun record(
                        exchange: com.sun.net.httpserver.HttpExchange,
                        status: Int,
                        body: String,
                    ) {
                        received +=
                            Received(
                                path = exchange.requestURI.path,
                                method = exchange.requestMethod,
                                headers = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() },
                                body = exchange.requestBody.readAllBytes(),
                            )
                        val bytes = body.toByteArray()
                        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                        if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
                        exchange.close()
                    }
                    createContext("/product/messages/status") { record(it, statusStatus, statusBody) }
                    createContext("/product/messages") { if (it.requestURI.path == "/product/messages") record(it, sendStatus, """{"messageId":"m"}""") }
                    start()
                }

            val answerUrl: String = "http://127.0.0.1:${server.address.port}/product/answers"

            fun stop() = server.stop(0)
        }

        fun clientFor(
            answerUrl: String,
            signature: ChatBridgeProperties.SignatureScheme = ChatBridgeProperties.SignatureScheme(),
            timeoutMs: Long = 2_000,
        ) =
            HttpChatBridgeMessageClient(
                properties =
                    ChatBridgeProperties(
                        enabled = true,
                        inboundToken = "t",
                        signingSecret = secret,
                        answerUrl = answerUrl,
                        conversationPerMessageChannels = listOf("SLACK"),
                        signature = signature,
                        answerTimeoutMs = timeoutMs,
                    ),
                objectMapper = objectMapper,
                clock = clock,
            )

        fun send(
            client: HttpChatBridgeMessageClient,
            channel: String = "SLACK",
        ) = client.send("agentos-case-1", "acme-42", "jane@acme.com", channel, "case-1", "[Astra] Three missions: é — 日本")

        fun json(received: Received): JsonNode = objectMapper.readTree(received.body)

        "a message is a signed POST to /product/messages with the body of the contract, and the bridge can verify the signature over the bytes it got" {
            val bridge = Bridge()
            try {
                val result = send(clientFor(bridge.answerUrl))

                result shouldBe ProactiveResult.Accepted()
                val request = bridge.received.single()
                request.path shouldBe "/product/messages"
                request.method shouldBe "POST"
                request.headers["content-type"] shouldBe "application/json; charset=UTF-8"
                request.headers["x-lumisdata-timestamp"] shouldBe fixedNow.epochSecond.toString()
                request.headers.containsKey("authorization") shouldBe false
                ChatBridgeSignature.verify(
                    scheme = ChatBridgeProperties.SignatureScheme(),
                    secret = secret,
                    timestampHeader = request.headers["x-lumisdata-timestamp"],
                    signatureHeader = request.headers["x-lumisdata-signature"],
                    rawBody = request.body,
                    now = fixedNow,
                    toleranceSeconds = 300,
                ) shouldBe true
                val body = json(request)
                body["messageId"].asText() shouldBe "agentos-case-1"
                body["tenant"].asText() shouldBe "acme-42"
                body["to"].single()["email"].asText() shouldBe "jane@acme.com"
                body["channels"].map { it.asText() } shouldBe listOf("SLACK")
                body["answers"].single()["answerId"].asText() shouldBe "case-1"
                body["answers"].single()["markdown"].asText() shouldBe "[Astra] Three missions: é — 日本"
            } finally {
                bridge.stop()
            }
        }

        "a status request is a signed POST to /product/messages/status with the message id only" {
            val bridge = Bridge()
            try {
                clientFor(bridge.answerUrl).status("agentos-case-1")

                val request = bridge.received.single()
                request.path shouldBe "/product/messages/status"
                json(request).fieldNames().asSequence().toList() shouldBe listOf("messageId")
                json(request)["messageId"].asText() shouldBe "agentos-case-1"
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

        "the requests are sent under the configured header names, signed with the configured scheme" {
            val custom = ChatBridgeProperties.SignatureScheme("v1", "HmacSHA512", "X-Bridge-Time", "X-Bridge-Sig")
            val bridge = Bridge()
            try {
                send(clientFor(bridge.answerUrl, custom))

                val request = bridge.received.single()
                request.headers.containsKey("x-bridge-sig") shouldBe true
                request.headers.containsKey("x-lumisdata-signature") shouldBe false
                ChatBridgeSignature.verify(custom, secret, request.headers["x-bridge-time"], request.headers["x-bridge-sig"], request.body, fixedNow, 300) shouldBe true
            } finally {
                bridge.stop()
            }
        }

        "a 202 is accepted, a 409 is a conflict (the message already exists), other statuses are rejected with their class" {
            listOf(202 to ProactiveResult.Accepted(), 409 to ProactiveResult.Conflict, 400 to ProactiveResult.Rejected("status=400"), 401 to ProactiveResult.Rejected("status=401"),
                403 to ProactiveResult.Rejected("status=403"), 404 to ProactiveResult.Rejected("status=404"), 413 to ProactiveResult.Rejected("status=413"),
                500 to ProactiveResult.Rejected("status=500"), 503 to ProactiveResult.Rejected("status=503"), 200 to ProactiveResult.Rejected("status=200")).forEach { (status, expected) ->
                val bridge = Bridge(sendStatus = status)
                try {
                    send(clientFor(bridge.answerUrl)) shouldBe expected
                } finally {
                    bridge.stop()
                }
            }
        }

        "a status of SENT carries its thread id, as the bridge says it" {
            val bridge = Bridge()
            try {
                clientFor(bridge.answerUrl).status("m") shouldBe ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426563.881159"))
            } finally {
                bridge.stop()
            }
        }

        "QUEUED, RETRYING and FAILED are read as they are, with no thread id when there is none" {
            ProactiveState.entries.filter { it != ProactiveState.SENT && it != ProactiveState.UNKNOWN }.forEach { state ->
                val bridge = Bridge(statusBody = """{"messageId":"m","recipients":[{"index":0,"status":"${state.name}","channel":"SLACK","attempts":1,"code":"X"}]}""")
                try {
                    clientFor(bridge.answerUrl).status("m") shouldBe ProactiveResult.Accepted(ProactiveStatus(state, null, "X"))
                } finally {
                    bridge.stop()
                }
            }
        }

        "a status the bridge does not document, or none, is UNKNOWN: it is never an error" {
            listOf(
                """{"recipients":[{"status":"EXPIRED","code":"X"}]}""",
                """{"recipients":[{"status":"sent"}]}""",
                """{"recipients":[{"threadId":"1797426563.881159"}]}""",
            ).forEach { body ->
                val bridge = Bridge(statusBody = body)
                try {
                    (clientFor(bridge.answerUrl).status("m") as ProactiveResult.Accepted).status?.status shouldBe ProactiveState.UNKNOWN
                } finally {
                    bridge.stop()
                }
            }
        }

        "the reason of a failure is read from the status, and the thread id of a sent message with it" {
            val bridge = Bridge(statusBody = """{"recipients":[{"status":"FAILED","code":"NO_INSTALLATION"}]}""")
            try {
                clientFor(bridge.answerUrl).status("m") shouldBe ProactiveResult.Accepted(ProactiveStatus(ProactiveState.FAILED, null, "NO_INSTALLATION"))
            } finally {
                bridge.stop()
            }
        }

        "a status call has a short timeout of its own, never more than the timeout of an answer: a slow bridge is cut after about a second" {
            val slow =
                HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                    createContext("/") {
                        Thread.sleep(3_500)
                        it.sendResponseHeaders(200, -1)
                        it.close()
                    }
                    start()
                }
            try {
                val started = System.nanoTime()
                val result = clientFor("http://127.0.0.1:${slow.address.port}/product/answers", timeoutMs = 5_000).status("m")

                (result as ProactiveResult.Rejected).reason shouldBe "HttpTimeoutException"
                ((System.nanoTime() - started) / 1_000_000 < 2_500) shouldBe true
            } finally {
                slow.stop(0)
            }
        }

        "a 404 on a status is an unknown message, other statuses are rejected" {
            listOf(404 to ProactiveResult.Unknown, 500 to ProactiveResult.Rejected("status=500"), 401 to ProactiveResult.Rejected("status=401")).forEach { (status, expected) ->
                val bridge = Bridge(statusStatus = status, statusBody = "")
                try {
                    clientFor(bridge.answerUrl).status("m") shouldBe expected
                } finally {
                    bridge.stop()
                }
            }
        }

        "an unreadable or empty status body is an accepted status that says nothing: no thread, never an exception" {
            listOf("", "not json", "{}", """{"recipients":[]}""").forEach { body ->
                val bridge = Bridge(statusBody = body)
                try {
                    val result = clientFor(bridge.answerUrl).status("m")

                    result shouldBe ProactiveResult.Accepted(null)
                } finally {
                    bridge.stop()
                }
            }
        }

        "an unreachable bridge, a refused connection and a timeout are rejections with the class of the failure, never an exception" {
            val closedPort = ServerSocket(0).use { it.localPort }
            val unreachable = clientFor("http://127.0.0.1:$closedPort/product/answers")

            (send(unreachable) as ProactiveResult.Rejected).reason.isNotBlank() shouldBe true
            (unreachable.status("m") as ProactiveResult.Rejected).reason.isNotBlank() shouldBe true

            val slow =
                HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                    createContext("/") {
                        Thread.sleep(1_500)
                        it.sendResponseHeaders(202, -1)
                        it.close()
                    }
                    start()
                }
            try {
                val result = send(clientFor("http://127.0.0.1:${slow.address.port}/product/answers", timeoutMs = 200))

                (result as ProactiveResult.Rejected).reason shouldBe "HttpTimeoutException"
            } finally {
                slow.stop(0)
            }
        }

        "a redirect is never followed: the signed body goes nowhere but the configured url" {
            val target = Bridge()
            val redirecting =
                HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                    createContext("/") {
                        it.responseHeaders.add("Location", "http://127.0.0.1:${target.answerUrl.substringAfter("127.0.0.1:").substringBefore("/")}/product/messages")
                        it.sendResponseHeaders(307, -1)
                        it.close()
                    }
                    start()
                }
            try {
                val result = send(clientFor("http://127.0.0.1:${redirecting.address.port}/product/answers"))

                result shouldBe ProactiveResult.Rejected("status=307")
                target.received.size shouldBe 0
            } finally {
                redirecting.stop(0)
                target.stop()
            }
        }

        "an empty answers list serialises as an empty array, so that an event can be closed without a visible message" {
            val body = String(objectMapper.writeValueAsBytes(AnswerCallback(eventId = "e1", answers = emptyList())))

            body shouldBe """{"eventId":"e1","sequence":0,"last":true,"answers":[]}"""
        }
    })
