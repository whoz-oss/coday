package io.whozoss.durable.web

import io.whozoss.durable.config.DurableProperties
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The read-only viewers (management): they may read the activity figures and nothing else. */
class ViewerAccessTest {
    private val access = ViewerAccess(DurableProperties(security = DurableProperties.Security(viewers = "Boss@acme.com, cto@acme.com")))
    private val filter = ViewerFilter(access)

    private fun call(method: String, uri: String, identity: String?): MockHttpServletResponse {
        val request = MockHttpServletRequest(method, uri).also { r -> identity?.let { r.addHeader("X-External-User-Id", it) } }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        filter.doFilter(request, response, chain)
        return response.also { if (chain.request == null) assertEquals(403, it.status, "$method $uri") }
    }

    private fun passed(method: String, uri: String, identity: String?): Boolean {
        val request = MockHttpServletRequest(method, uri).also { r -> identity?.let { r.addHeader("X-External-User-Id", it) } }
        val chain = MockFilterChain()
        filter.doFilter(request, MockHttpServletResponse(), chain)
        return chain.request != null
    }

    @Test
    fun `a viewer reads the activity figures and its role, nothing else`() {
        assertTrue(passed("GET", "/api/durable/activity/summary", "boss@acme.com"), "identities are case-insensitive")
        assertTrue(passed("GET", "/api/durable/activity/runs.csv", "BOSS@ACME.COM"))
        assertTrue(passed("GET", "/api/durable/me", "cto@acme.com"))
        assertFalse(passed("POST", "/api/durable/activity/digest", "cto@acme.com"), "sending the digest is not a read")
        assertFalse(passed("GET", "/api/durable/watches", "cto@acme.com"))
        assertFalse(passed("GET", "/api/durable/supervisor", "cto@acme.com"))
        assertFalse(passed("GET", "/api/durable/activity/../watches", "cto@acme.com"))
        assertFalse(passed("GET", "/api/durable/activity%2F..%2Fwatches", "cto@acme.com"))
        assertEquals("FORBIDDEN", Regex("\"error\":\"(\\w+)\"").find(call("GET", "/api/durable/settings", "cto@acme.com").contentAsString)?.groupValues?.get(1))
    }

    @Test
    fun `anyone else keeps the whole cockpit, and the static files are never filtered`() {
        assertTrue(passed("POST", "/api/durable/watches", "dev@acme.com"))
        assertTrue(passed("POST", "/api/durable/watches", null))
        assertTrue(passed("GET", "/durable/watches", "cto@acme.com"))
        assertEquals(CockpitRole.OPERATOR, access.roleOf(MockHttpServletRequest()))
        assertEquals(CockpitRole.VIEWER, access.roleOf(MockHttpServletRequest().also { it.addHeader("x-forwarded-email", "cto@acme.com") }))
        val none = ViewerAccess(DurableProperties())
        assertEquals(CockpitRole.OPERATOR, none.roleOf(MockHttpServletRequest().also { it.addHeader("X-External-User-Id", "cto@acme.com") }))
        val me = MeController(access).me(MockHttpServletRequest().also { it.addHeader("X-External-User-Id", "cto@acme.com") })
        assertEquals("VIEWER", me["role"])
        assertNotNull(me["identity"])
        assertNull(MeController(access).me(MockHttpServletRequest())["identity"])
    }
}
