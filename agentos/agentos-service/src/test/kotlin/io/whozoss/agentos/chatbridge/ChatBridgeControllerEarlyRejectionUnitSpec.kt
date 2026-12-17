package io.whozoss.agentos.chatbridge

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.config.ObjectMapperConfiguration
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import org.springframework.http.MediaType
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.io.ByteArrayInputStream
import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * What the controller does BEFORE it reads the body: a wrong token, or a declared length over the cap, is refused without
 * touching the input stream. The stream of these requests throws when read, so a read cannot go unnoticed.
 */
class ChatBridgeControllerEarlyRejectionUnitSpec :
    StringSpec({
        val properties =
            ChatBridgeProperties(
                enabled = true,
                inboundToken = "test-inbound-token",
                signingSecret = "test-signing-secret-0123456789abcdef",
                answerUrl = "http://localhost:9/product/answers",
            )
        val processor = mockk<ChatBridgeEventProcessor> { every { accept(any()) } returns true }
        val mockMvc =
            MockMvcBuilders
                .standaloneSetup(
                    ChatBridgeController(
                        properties,
                        processor,
                        ObjectMapperConfiguration().jacksonObjectMapper(Jackson2ObjectMapperBuilder()),
                        Clock.systemUTC(),
                    ),
                ).build()
        val scheme = properties.signature
        val body = """{"eventId":"e1","type":"MESSAGE","input":{"type":"TEXT","text":"hi"}}"""
        val bytes = body.toByteArray(Charsets.UTF_8)
        val overCap = (ChatBridgeController.MAX_BODY_BYTES + 1).toLong()

        /** A request whose declared length is [declared], and whose stream counts the reads, or throws on them when [failOnRead]. */
        fun request(
            token: String? = properties.inboundToken,
            declared: Long = bytes.size.toLong(),
            signedBody: ByteArray = bytes,
            failOnRead: Boolean = false,
            reads: AtomicInteger = AtomicInteger(),
        ): MockHttpServletRequest {
            val timestamp = Instant.now().epochSecond.toString()
            val real = ByteArrayInputStream(signedBody)
            val stream =
                object : ServletInputStream() {
                    override fun read(): Int = counted { real.read() }

                    override fun read(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ): Int = counted { real.read(b, off, len) }

                    private fun <T> counted(action: () -> T): T {
                        reads.incrementAndGet()
                        check(!failOnRead) { "the body was read" }
                        return action()
                    }

                    override fun isFinished() = real.available() == 0

                    override fun isReady() = true

                    override fun setReadListener(listener: ReadListener?) = Unit
                }
            return object : MockHttpServletRequest("POST", ChatBridgePaths.EVENTS_PATH) {
                override fun getInputStream(): ServletInputStream = stream

                override fun getContentLengthLong(): Long = declared
            }.apply {
                contentType = MediaType.APPLICATION_JSON_VALUE
                token?.let { addHeader("Authorization", "Bearer $it") }
                addHeader(scheme.timestampHeader, timestamp)
                addHeader(scheme.signatureHeader, ChatBridgeSignature.sign(scheme, properties.signingSecret, timestamp, signedBody))
            }
        }

        fun send(request: MockHttpServletRequest) = mockMvc.perform { request }

        "a wrong token with a huge declared length is a 401 with an empty body, and the stream is never read" {
            val reads = AtomicInteger()

            val response = send(request(token = "not-the-token", declared = Long.MAX_VALUE, failOnRead = true, reads = reads)).andExpect(status().isUnauthorized).andReturn().response

            response.contentAsString shouldBe ""
            reads.get() shouldBe 0
            verify(exactly = 0) { processor.accept(any()) }
        }

        "a missing token is refused before the body is read as well" {
            val reads = AtomicInteger()

            send(request(token = null, failOnRead = true, reads = reads)).andExpect(status().isUnauthorized)

            reads.get() shouldBe 0
        }

        "a right token with a declared length over the cap is a 401 with an empty body, and the stream is never read" {
            val reads = AtomicInteger()

            val response = send(request(declared = overCap, failOnRead = true, reads = reads)).andExpect(status().isUnauthorized).andReturn().response

            response.contentAsString shouldBe ""
            reads.get() shouldBe 0
            verify(exactly = 0) { processor.accept(any()) }
        }

        "a declared length exactly at the cap is read, then judged by the signature" {
            val reads = AtomicInteger()

            send(request(declared = ChatBridgeController.MAX_BODY_BYTES.toLong(), reads = reads)).andExpect(status().isAccepted)

            (reads.get() > 0) shouldBe true
        }

        "a right token and a bad signature is still a 401 with an empty body: the body is read and the signature checked on it" {
            val reads = AtomicInteger()
            val tampered = request(reads = reads, signedBody = """{"eventId":"other"}""".toByteArray(Charsets.UTF_8), declared = bytes.size.toLong())

            // The signature header was made over another body than the one the stream carries.
            val forged =
                object : MockHttpServletRequest("POST", ChatBridgePaths.EVENTS_PATH) {
                    override fun getInputStream(): ServletInputStream = tampered.inputStream

                    override fun getContentLengthLong(): Long = bytes.size.toLong()
                }.apply {
                    addHeader("Authorization", "Bearer ${properties.inboundToken}")
                    addHeader(scheme.timestampHeader, tampered.getHeader(scheme.timestampHeader)!!)
                    addHeader(scheme.signatureHeader, "v0=" + "0".repeat(64))
                }

            send(forged).andExpect(status().isUnauthorized).andReturn().response.contentAsString shouldBe ""

            (reads.get() > 0) shouldBe true
            verify(exactly = 0) { processor.accept(any()) }
        }

        "a body that declares less than it sends, or nothing, is still cut at the cap: the actual bytes are what counts" {
            val big = ByteArray(ChatBridgeController.MAX_BODY_BYTES + 10) { 'x'.code.toByte() }

            send(request(declared = -1, signedBody = big)).andExpect(status().isUnauthorized)
            send(request(declared = 10, signedBody = big)).andExpect(status().isUnauthorized)

            verify(exactly = 0) { processor.accept(any()) }
        }

        "a valid signed request is accepted as before" {
            send(request()).andExpect(status().isAccepted)

            verify(exactly = 1) { processor.accept(any()) }
        }
    })
