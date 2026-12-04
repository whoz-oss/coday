package io.whozoss.durable.web

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.LocalSteering
import io.whozoss.durable.pipeline.SteeringRulesPatch
import io.whozoss.durable.pipeline.SteeringWatchRequest
import io.whozoss.durable.support.SteeringFixture
import io.whozoss.durable.support.SteeringFixture.Companion.NS
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The HTTP contract of the steering routes, through MockMvc on the real controller and the real exception mapping (no
 * Spring context, no network): authentication, the owner coming from the credential only, status codes, and the absence
 * of any stop / delete / cancel route.
 */
class SteeringControllerTest {
    private val f = SteeringFixture()
    private val credentials = AgentCredentials(
        DurableProperties(
            security = DurableProperties.Security(
                agentCredentials = "alice=${AgentCredentials.hash("alice-secret")},bob=${AgentCredentials.hash("bob-secret")}",
            ),
        ),
    )
    private val mvc: MockMvc = MockMvcBuilders
        .standaloneSetup(SteeringController(SteeringIdentity(credentials, LocalSteering.disabled()), f.service))
        .setControllerAdvice(ApiExceptionHandler())
        .build()

    private val base = "/api/durable/steering"
    private val proposal = """{"name":"CSM bugs","namespaceId":"$NS","url":"project = CS AND type = Bug","slackChannel":"#csm"}"""

    private fun create(token: String = "alice-secret", body: String = proposal, extra: (org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder) -> Unit = {}) =
        mvc.perform(
            post("$base/watches").contentType(MediaType.APPLICATION_JSON).content(body)
                .header("Authorization", "Bearer $token").also(extra),
        )

    @Test
    fun `every operation needs a known personal credential`() {
        listOf(
            post("$base/sources/inspect").contentType(MediaType.APPLICATION_JSON).content("{}"),
            post("$base/watches/propose").contentType(MediaType.APPLICATION_JSON).content(proposal),
            post("$base/watches").contentType(MediaType.APPLICATION_JSON).content(proposal),
            post("$base/watches/w1/start"),
            post("$base/watches/w1/stop"),
            post("$base/watches/w1/sweeps"),
            post("$base/watches/w1/rules").contentType(MediaType.APPLICATION_JSON).content("{}"),
            post("$base/watches/w1/workflow").contentType(MediaType.APPLICATION_JSON).content("""{"workflowType":"bug-fix"}"""),
            get("$base/watches"),
            get("$base/watches/w1"),
            get("$base/watches/w1/items"),
            get("$base/items/i1"),
            post("$base/items/i1/attach-run").contentType(MediaType.APPLICATION_JSON).content("""{"workflowId":"wf-1"}"""),
            post("$base/items/i1/resolve").contentType(MediaType.APPLICATION_JSON).content("{}"),
            post("$base/items/i1/reopen"),
            post("$base/cases").contentType(MediaType.APPLICATION_JSON).content("""{"namespaceId":"$NS","agentName":"Archay","prompt":"hi"}"""),
            get("$base/cases/c1?namespaceId=$NS"),
        ).forEach { request ->
            assertEquals(401, mvc.perform(request).andReturn().response.status, request.toString())
            assertEquals(401, mvc.perform(request.header("Authorization", "Bearer stranger")).andReturn().response.status)
        }
        assertTrue(f.watches.items.isEmpty())
    }

    @Test
    fun `a rules patch with extra fields changes only the rules`() {
        create()
        val id = f.watches.items.keys.single()
        val before = f.watches.findById(id)!!

        val status = mvc.perform(
            post("$base/watches/$id/rules").contentType(MediaType.APPLICATION_JSON)
                .content("""{"minOccurrences":9,"owner":"bob","status":"ACTIVE","actions":{"mode":"FIX"},"namespaceId":"ns-bob"}""")
                .header("Authorization", "Bearer alice-secret"),
        ).andReturn().response.status

        assertEquals(200, status)
        val after = f.watches.findById(id)!!
        assertEquals(9, after.rules.minOccurrences)
        assertEquals(before.owner, after.owner)
        assertEquals(before.status, after.status)
        assertEquals(before.actions, after.actions)
        assertEquals(before.namespaceId, after.namespaceId)
    }

    @Test
    fun `the static service token is not a steering credential`() {
        // DURABLE_API_TOKEN is the scheduler / cockpit credential: it identifies no owner, so every steering route refuses it.
        listOf("static-token", "alice-secret-but-with-a-typo").forEach { token ->
            assertEquals(401, create(token).andReturn().response.status)
            assertEquals(401, mvc.perform(get("$base/watches").header("Authorization", "Bearer $token")).andReturn().response.status)
        }
        assertTrue(f.watches.items.isEmpty())
    }

    @Test
    fun `a steering controller does not map an owner, a status or an agent from the request`() {
        // What is asserted: these names are not properties of the request types (the types are in the same package as the
        // service), so no code path reads them. The unknown properties of the body are ignored explicitly, not by luck.
        assertTrue(SteeringWatchRequest::class.java.declaredFields.none { it.name in setOf("owner", "status", "agentConfigId") })
        assertTrue(SteeringRulesPatch::class.java.declaredFields.none { it.name in setOf("owner", "status", "agentConfigId") })
        assertTrue(SteeringWatchRequest::class.java.isAnnotationPresent(com.fasterxml.jackson.annotation.JsonIgnoreProperties::class.java))
    }

    @Test
    fun `the owner comes from the credential, never from a header or from the body`() {
        val body = """{"name":"CSM bugs","namespaceId":"$NS","url":"project = CS","slackChannel":"#csm","owner":"bob","status":"ACTIVE","agentConfigId":"evil"}"""

        val status = create(body = body) {
            it.header("X-External-User-Id", "bob").header("x-forwarded-email", "bob")
        }.andReturn().response.status

        assertEquals(201, status)
        val stored = f.watches.items.values.single()
        assertEquals("alice", stored.owner)
        assertEquals(io.whozoss.durable.domain.WatchStatus.PAUSED, stored.status)
        assertEquals(null, stored.agentConfigId)
    }

    @Test
    fun `propose answers 200 and persists nothing, create 201, a forbidden namespace 403, a missing item of config 400`() {
        assertEquals(
            200,
            mvc.perform(post("$base/watches/propose").contentType(MediaType.APPLICATION_JSON).content(proposal).header("Authorization", "Bearer alice-secret"))
                .andReturn().response.status,
        )
        assertTrue(f.watches.items.isEmpty())
        assertTrue(f.scheduler.calls.isEmpty())

        assertEquals(201, create().andReturn().response.status)
        // bob may not use alice's namespace.
        assertEquals(403, create("bob-secret").andReturn().response.status)
        // No Slack channel: refused with a message that names it.
        val refused = create(body = proposal.replace(",\"slackChannel\":\"#csm\"", "")).andReturn().response
        assertEquals(400, refused.status)
        assertTrue("slackChannel" in refused.contentAsString, refused.contentAsString)
        assertEquals(1, f.watches.items.size)
    }

    @Test
    fun `another user's watch answers 404`() {
        create()
        val id = f.watches.items.keys.single()

        assertEquals(404, mvc.perform(get("$base/watches/$id").header("Authorization", "Bearer bob-secret")).andReturn().response.status)
        assertEquals(200, mvc.perform(get("$base/watches/$id").header("Authorization", "Bearer alice-secret")).andReturn().response.status)
    }

    @Test
    fun `stop and start pause and resume a watch through the steering API`() {
        create()
        val id = f.watches.items.keys.single()
        val auth = "Bearer alice-secret"
        assertEquals(200, mvc.perform(post("$base/watches/$id/start").header("Authorization", auth)).andReturn().response.status)
        assertEquals(io.whozoss.durable.domain.WatchStatus.ACTIVE, f.watches.findById(id)!!.status)

        assertEquals(200, mvc.perform(post("$base/watches/$id/stop").header("Authorization", auth)).andReturn().response.status)
        assertEquals(io.whozoss.durable.domain.WatchStatus.PAUSED, f.watches.findById(id)!!.status)

        assertEquals(200, mvc.perform(post("$base/watches/$id/start").header("Authorization", auth)).andReturn().response.status)
        assertEquals(io.whozoss.durable.domain.WatchStatus.ACTIVE, f.watches.findById(id)!!.status)
    }

    @Test
    fun `no delete, cancel or general update is reachable`() {
        create()
        val id = f.watches.items.keys.single()
        val auth = "Bearer alice-secret"
        val attempts = listOf(
            delete("$base/watches/$id"),
            put("$base/watches/$id").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"x\"}"),
            patch("$base/watches/$id").contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"PAUSED\"}"),
            post("$base/watches/$id/pause"),
            post("$base/watches/$id/resume"),
            post("$base/watches/$id/cancel"),
            post("$base/watches/$id/delete"),
            post("$base/watches/$id/refresh-sources"),
            post("$base/items/x/mute"),
            delete("$base/items/x"),
        )
        attempts.forEach { request ->
            val status = mvc.perform(request.header("Authorization", auth)).andReturn().response.status
            assertTrue(status in listOf(404, 405), "${request.toString()} answered $status")
        }
        val stored = f.watches.items.values.single()
        assertEquals("CSM bugs", stored.name)
        assertEquals(io.whozoss.durable.domain.WatchStatus.PAUSED, stored.status)
        assertTrue(f.scheduler.calls.isEmpty())
    }
}
