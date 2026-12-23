package io.whozoss.agentos.util

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.security.SuperAdminCallerSpec
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import java.util.UUID

/**
 * MVC-layer test of [sendOpenFrame]: the SSE streams that have nothing to send when they open answer at once.
 *
 * Spring sends the status and headers of a streaming response with its first frame, so what a client receives
 * when the handler returns is the only way to see whether it did: the unit specs only see the frame Spring buffers.
 * A proxy that waits for those headers gives up after its own timeout (oauth2-proxy: 30 s by default), the first
 * heartbeat's interval.
 *
 * Each stream is ended with its async context, as a client leaving would, so that its coroutines stop.
 * The "test" profile grants every permission, so a random namespace id is enough.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class SseOpenFrameMvcIntegrationSpec : SuperAdminCallerSpec() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var namespaceService: NamespaceService

    @Autowired
    lateinit var caseService: CaseService

    /** Opens [path] as EventSource does; the result holds what the client has received once the handler returned. */
    private fun open(path: String): MvcResult =
        mockMvc
            .perform(get(path).accept(MediaType.TEXT_EVENT_STREAM))
            .andExpect(request().asyncStarted())
            .andReturn()

    private fun MvcResult.shouldHaveAnsweredAtOnce() {
        try {
            response.isCommitted shouldBe true
            response.contentAsString shouldStartWith ":open"
        } finally {
            request.asyncContext?.complete()
        }
    }

    init {
        "GET /api/cases/events/mine sends its status and headers when the handler returns" {
            open("/api/cases/events/mine").shouldHaveAnsweredAtOnce()
        }

        "GET /api/namespaces/{namespaceId}/case-list-updates sends its status and headers when the handler returns" {
            open("/api/namespaces/${UUID.randomUUID()}/case-list-updates").shouldHaveAnsweredAtOnce()
        }

        "GET /api/namespaces/{namespaceId}/case-invalidation sends its status and headers when the handler returns" {
            open("/api/namespaces/${UUID.randomUUID()}/case-invalidation").shouldHaveAnsweredAtOnce()
        }

        "GET /api/cases/{caseId}/events sends its status and headers when the handler returns" {
            val ns = namespaceService.create(Namespace(name = "sse-open-frame"))
            val case = caseService.create(Case(namespaceId = ns.id, title = "Open frame"))

            open("/api/cases/${case.id}/events").shouldHaveAnsweredAtOnce()
        }
    }
}
