package io.whozoss.durable.web

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.LocalSteering
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.pipeline.NotFoundException
import io.whozoss.durable.pipeline.SteeringRulesPatch
import io.whozoss.durable.pipeline.SteeringService
import io.whozoss.durable.pipeline.ForbiddenException
import io.whozoss.durable.pipeline.UnauthenticatedException
import io.whozoss.durable.support.SteeringFixture
import io.whozoss.durable.support.SteeringFixture.Companion.NS
import org.springframework.http.MediaType
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The EXPLICIT LOCAL DEV mode of the steering routes: no bearer token, a fixed server-side owner, loopback callers only, and
 * the default secure mode untouched.
 */
class LocalSteeringTest {
    private fun props(
        local: Boolean = true,
        owner: String = "local-dev",
        credentials: String = "",
        apiToken: String = "",
    ) = DurableProperties(
        security = DurableProperties.Security(
            localSteeringEnabled = local,
            localOwner = owner,
            agentCredentials = credentials,
            apiToken = apiToken,
        ),
    )

    private fun identity(properties: DurableProperties, bind: String = "127.0.0.1") =
        SteeringIdentity(AgentCredentials(properties), LocalSteering(properties, bind))

    private fun request(
        uri: String = "/api/durable/steering/watches",
        remote: String = "127.0.0.1",
        host: String = "localhost",
        headers: Map<String, String> = emptyMap(),
    ) = MockHttpServletRequest("GET", uri).apply {
        requestURI = uri
        remoteAddr = remote
        serverName = host
        headers.forEach { (k, v) -> addHeader(k, v) }
    }

    // --- accepted -----------------------------------------------------------------------------------

    @Test
    fun `a loopback call without any token is accepted and the owner is the configured one`() {
        assertEquals("local-dev", identity(props()).owner(request()))
        assertEquals("local-dev", identity(props()).owner(request(remote = "::1", host = "[::1]")))
        assertEquals("local-dev", identity(props()).owner(request(host = "127.0.0.1")))
    }

    @Test
    fun `a blank local owner falls back to the OS user of the service, never to the request`() {
        val owner = identity(props(owner = " ")).owner(request())

        assertEquals(System.getProperty("user.name"), owner)
    }

    @Test
    fun `an Authorization header is ignored in local mode, it does not name anybody`() {
        assertEquals("local-dev", identity(props()).owner(request(headers = mapOf("Authorization" to "Bearer whatever"))))
    }

    // --- refused (fail closed) ----------------------------------------------------------------------

    @Test
    fun `a non loopback peer is refused`() {
        listOf("192.168.1.20", "10.0.0.5", "2001:db8::1", "8.8.8.8", "", "not-an-ip", "localhost").forEach { remote ->
            assertFailsWith<ForbiddenException>(remote) { identity(props()).owner(request(remote = remote)) }
        }
    }

    @Test
    fun `a request addressed to another host name is refused (DNS rebinding)`() {
        listOf("evil.example", "192.168.1.20", "durable.internal", "").forEach { host ->
            assertFailsWith<ForbiddenException>(host) { identity(props()).owner(request(host = host)) }
        }
    }

    @Test
    fun `a request that went through a proxy or comes from a browser page is refused, even from a loopback peer`() {
        listOf(
            "X-Forwarded-For", "X-Forwarded-Host", "X-Forwarded-Proto", "X-Forwarded-Email", "Forwarded", "X-Real-IP", "Via",
            "Cf-Access-Jwt-Assertion", "X-External-User-Id", "Origin", "Sec-Fetch-Site",
        ).forEach { header ->
            assertFailsWith<ForbiddenException>(header) {
                identity(props()).owner(request(headers = mapOf(header to "203.0.113.9")))
            }
        }
    }

    @Test
    fun `a path that is not a plain steering route is refused, so a proxy cannot smuggle it through`() {
        listOf(
            "/api/durable/steering/../agent/sweeps", "/api/durable/./steering/watches", "/api/durable/%73teering/watches",
            "/api/durable/steering/%2e%2e/watches", "/api/durable/agent/sweeps", "/api/durable/watches",
        ).forEach { uri -> assertFailsWith<ForbiddenException>(uri) { identity(props()).owner(request(uri = uri)) } }
    }

    // --- default mode keeps its checks ---------------------------------------------------------------

    @Test
    fun `the default mode still refuses a call without a credential, loopback or not`() {
        val secure = identity(props(local = false, credentials = "alice=${AgentCredentials.hash("alice-secret")}"))

        assertFailsWith<UnauthenticatedException> { secure.owner(request()) }
        assertFailsWith<UnauthenticatedException> { secure.owner(request(headers = mapOf("Authorization" to "Bearer stranger"))) }
        assertEquals("alice", secure.owner(request(remote = "203.0.113.7", headers = mapOf("Authorization" to "Bearer alice-secret"))))
    }

    @Test
    fun `with neither mode configured steering stays disabled`() {
        assertFailsWith<UnauthenticatedException> { identity(props(local = false)).owner(request()) }
        assertFalse(LocalSteering.disabled().enabled)
    }

    // --- startup ------------------------------------------------------------------------------------

    @Test
    fun `local mode refuses to start when the service is not bound to loopback`() {
        listOf("0.0.0.0", "", "192.168.1.10", "::").forEach { bind ->
            assertFailsWith<IllegalArgumentException>("bind '$bind'") { LocalSteering(props(), bind) }
        }
        listOf("127.0.0.1", "localhost", "::1").forEach { assertTrue(LocalSteering(props(), it).enabled) }
    }

    @Test
    fun `a non loopback bind is harmless while local mode is off`() {
        assertFalse(LocalSteering(props(local = false), "0.0.0.0").enabled)
    }

    @Test
    fun `local mode and personal credentials together are refused, one mode or the other`() {
        assertFailsWith<IllegalArgumentException> {
            LocalSteering(props(credentials = "alice=${AgentCredentials.hash("alice-secret")}"), "127.0.0.1")
        }
    }

    // --- through the controller -----------------------------------------------------------------------

    private val fixture = SteeringFixture(allowed = mapOf("local-dev" to setOf(NS)))
    private val localProperties = props()
    private val mvc: MockMvc = MockMvcBuilders
        .standaloneSetup(SteeringController(identity(localProperties), fixture.service))
        .setControllerAdvice(ApiExceptionHandler())
        .build()
    private val proposal = """{"name":"CSM bugs","namespaceId":"$NS","url":"project = CS","slackChannel":"#csm"}"""

    @Test
    fun `no token on loopback creates the watch and the owner is fixed on the server, whatever the body says`() {
        val body = proposal.dropLast(1) + ""","owner":"bob","status":"ACTIVE"}"""

        val status = mvc.perform(post("/api/durable/steering/watches").contentType(MediaType.APPLICATION_JSON).content(body))
            .andReturn().response.status

        assertEquals(201, status)
        val stored = fixture.watches.items.values.single()
        assertEquals("local-dev", stored.owner)
        assertEquals(WatchStatus.PAUSED, stored.status)
        assertEquals(200, mvc.perform(get("/api/durable/steering/watches")).andReturn().response.status)
    }

    @Test
    fun `a non loopback caller gets 403 and nothing is stored`() {
        val status = mvc.perform(
            post("/api/durable/steering/watches").contentType(MediaType.APPLICATION_JSON).content(proposal)
                .with { it.remoteAddr = "192.168.1.20"; it },
        ).andReturn().response.status

        assertEquals(403, status)
        assertTrue(fixture.watches.items.isEmpty())
        assertEquals(403, mvc.perform(get("/api/durable/steering/watches").with { it.remoteAddr = "10.1.2.3"; it }).andReturn().response.status)
    }

    @Test
    fun `a caller naming an owner by header is refused instead of being believed`() {
        val status = mvc.perform(
            post("/api/durable/steering/watches").contentType(MediaType.APPLICATION_JSON).content(proposal)
                .header("X-External-User-Id", "bob"),
        ).andReturn().response.status

        assertEquals(403, status)
        assertTrue(fixture.watches.items.isEmpty())
    }

    // --- local mode sees every watch of the local service ---------------------------------------------------

    /** Watches created in the cockpit (no owner), through the Coday proxy (a user), and by the local steering owner. */
    private fun seeded(f: SteeringFixture): Triple<String, String, String> {
        val own = f.service.createWatch("local-dev", f.request(name = "own")).id
        val cockpit = f.service.createWatch("local-dev", f.request(name = "cockpit")).id
        val proxied = f.service.createWatch("local-dev", f.request(name = "proxied")).id
        f.watches.items[cockpit] = f.watches.items.getValue(cockpit).copy(owner = null)
        f.watches.items[proxied] = f.watches.items.getValue(proxied).copy(owner = "benjamin.valdes@whoz.com")
        val at = Instant.parse("2026-01-01T09:00:00Z")
        listOf(cockpit to "i-cockpit", proxied to "i-proxied").forEach { (watchId, itemId) ->
            f.incidents.save(
                WorkItem(
                    id = itemId, watchId = watchId, fingerprint = "jira:$itemId", sourceKind = SourceKind.JIRA, title = itemId,
                    status = IncidentStatus.NEEDS_INFO, firstSeen = at, lastSeen = at, createdAt = at, updatedAt = at,
                ),
            )
        }
        return Triple(own, cockpit, proxied)
    }

    private fun serviceOf(f: SteeringFixture, local: LocalSteering) =
        SteeringService(f.watchService, f.access, f.incidents, f.sweeps, io.whozoss.durable.support.FakeJudge(), f.properties, local)

    @Test
    fun `in local mode the steering tools reach watches whatever their owner, null or another user`() {
        val f = SteeringFixture(allowed = mapOf("local-dev" to setOf(NS)))
        val (own, cockpit, proxied) = seeded(f)
        val service = serviceOf(f, LocalSteering(props(), "127.0.0.1"))

        assertEquals(setOf(own, cockpit, proxied), service.listWatches("local-dev").map { it.id }.toSet())
        listOf(cockpit, proxied).forEach { id ->
            assertEquals(id, service.getWatch("local-dev", id).id)
            service.updateRules("local-dev", id, SteeringRulesPatch(minOccurrences = 8))
            assertEquals(8, f.watches.findById(id)!!.rules.minOccurrences)
            assertEquals(WatchStatus.ACTIVE, service.startWatch("local-dev", id).status)
        }
        assertEquals(listOf("i-cockpit"), service.listItems("local-dev", cockpit, null, null).map { it.id })
        assertEquals(listOf("i-proxied"), service.listItems("local-dev", proxied, null, null).map { it.id })
        assertEquals("i-cockpit", service.getItem("local-dev", "i-cockpit").item.id)
        assertEquals("i-proxied", service.getItem("local-dev", "i-proxied").item.id)
        // The owner of a watch is not rewritten by being operated on.
        assertEquals(null, f.watches.findById(cockpit)!!.owner)
        assertEquals("benjamin.valdes@whoz.com", f.watches.findById(proxied)!!.owner)
    }

    @Test
    fun `by default the same watches stay strictly filtered by owner`() {
        val f = SteeringFixture(allowed = mapOf("local-dev" to setOf(NS)))
        val (own, cockpit, proxied) = seeded(f)
        val service = serviceOf(f, LocalSteering.disabled())

        assertEquals(listOf(own), service.listWatches("local-dev").map { it.id })
        listOf(cockpit, proxied).forEach { id ->
            assertFailsWith<NotFoundException> { service.getWatch("local-dev", id) }
            assertFailsWith<NotFoundException> { service.listItems("local-dev", id, null, null) }
            assertFailsWith<NotFoundException> { service.updateRules("local-dev", id, SteeringRulesPatch(minOccurrences = 8)) }
            assertFailsWith<NotFoundException> { service.startWatch("local-dev", id) }
        }
        assertFailsWith<NotFoundException> { service.getItem("local-dev", "i-cockpit") }
        assertFailsWith<NotFoundException> { service.getItem("local-dev", "i-proxied") }
        assertEquals(5, f.watches.findById(cockpit)!!.rules.minOccurrences)
    }

    // --- technical routes stay separate -----------------------------------------------------------------

    @Test
    fun `local steering opens no technical or cockpit route, the service token filter is unchanged`() {
        val filter = ApiTokenFilter(props(apiToken = "static-token"))
        listOf(
            "/api/durable/agent/sweeps", "/api/durable/agent/incidents/i1/ticket", "/api/durable/watches",
            "/api/durable/watches/w1/stop", "/api/durable/connections/probe",
            "/api/durable/steering/../agent/sweeps",
        ).forEach { uri ->
            val req = MockHttpServletRequest("POST", uri).apply { requestURI = uri }
            val chain = MockFilterChain()
            val res = MockHttpServletResponse()
            filter.doFilter(req, res, chain)
            assertEquals(401, res.status, uri)
            assertTrue(chain.request == null, uri)
        }
    }
}
