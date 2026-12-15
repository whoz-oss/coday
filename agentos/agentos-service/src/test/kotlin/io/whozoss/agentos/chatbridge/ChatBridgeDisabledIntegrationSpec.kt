package io.whozoss.agentos.chatbridge

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

/** Off by default: no bean exists and the endpoint is not mapped. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class ChatBridgeDisabledIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var context: ApplicationContext

    @Autowired lateinit var mockMvc: MockMvc

    init {
        "without the setting, no bean of the bridge exists" {
            context.getBeanNamesForType(ChatBridgeController::class.java).toList().shouldBeEmpty()
            context.getBeanNamesForType(ChatBridgeEventProcessor::class.java).toList().shouldBeEmpty()
            context.getBeanNamesForType(ChatBridgeAnswerClient::class.java).toList().shouldBeEmpty()
        }

        "without the setting, the endpoint does not exist" {
            val status =
                mockMvc
                    .perform(post(ChatBridgePaths.EVENTS_PATH).contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andReturn()
                    .response
                    .status

            (status in 400..499) shouldBe true
            (status == 401 || status == 202 || status == 204) shouldBe false
        }
    }
}
