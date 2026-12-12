package io.whozoss.agentos.chatbridge

import io.kotest.core.spec.style.StringSpec
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.config.ObjectMapperConfiguration
import org.springframework.http.MediaType
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Clock
import java.time.Instant

/** The controller reads the signature headers by their configured names and verifies with the configured scheme. */
class ChatBridgeControllerCustomSchemeUnitSpec :
    StringSpec({
        val custom = ChatBridgeProperties.SignatureScheme("v1", "HmacSHA512", "X-Bridge-Time", "X-Bridge-Sig")
        val properties =
            ChatBridgeProperties(
                enabled = true,
                inboundToken = "test-inbound-token",
                signingSecret = "test-signing-secret-0123456789abcdef",
                answerUrl = "http://localhost:9/product/answers",
                signature = custom,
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
        val body = """{"eventId":"e1","type":"MESSAGE","input":{"type":"TEXT","text":"hi"}}"""
        val timestamp = Instant.now().epochSecond.toString()

        fun send(
            scheme: ChatBridgeProperties.SignatureScheme,
            headers: ChatBridgeProperties.SignatureScheme,
        ) = mockMvc.perform(
            post(ChatBridgePaths.EVENTS_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body.toByteArray(Charsets.UTF_8))
                .header("Authorization", "Bearer ${properties.inboundToken}")
                .header(headers.timestampHeader, timestamp)
                .header(
                    headers.signatureHeader,
                    ChatBridgeSignature.sign(scheme, properties.signingSecret, timestamp, body.toByteArray(Charsets.UTF_8)),
                ),
        )

        beforeEach {
            clearMocks(processor)
            every { processor.accept(any()) } returns true
        }

        "a request signed under the custom scheme, with the custom header names, is accepted" {
            send(custom, custom).andExpect(status().isAccepted)

            verify(exactly = 1) { processor.accept(any()) }
        }

        "a request under the default header names or the default scheme is refused while custom ones are configured" {
            send(ChatBridgeProperties.SignatureScheme(), ChatBridgeProperties.SignatureScheme()).andExpect(status().isUnauthorized)
            send(ChatBridgeProperties.SignatureScheme(), custom).andExpect(status().isUnauthorized)

            verify(exactly = 0) { processor.accept(any()) }
        }
    })
