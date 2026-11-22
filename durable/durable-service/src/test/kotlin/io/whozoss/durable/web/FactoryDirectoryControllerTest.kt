package io.whozoss.durable.web

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.factory.FactoryScopes
import io.whozoss.durable.factory.FactoryWorkstream
import io.whozoss.durable.support.FakeFactory
import io.whozoss.durable.support.FakeFactorySupervision
import io.whozoss.durable.support.FakeNamespaceAccess
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The picker of the optional workstream filter: what the caller may read, decided by the server for the caller, empty rather than an error. */
class FactoryDirectoryControllerTest {
    private val a = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val b = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val supervision = FakeFactorySupervision().apply {
        workstreams += listOf(
            FactoryWorkstream("payments", "Payments", "active", a),
            FactoryWorkstream("billing", "Billing", "active", b),
            FactoryWorkstream("old", "Old", "archived", a.replace('a', 'c')),
        )
    }
    private val access = FakeNamespaceAccess(mapOf("alice@example.com" to setOf(a)))
    private val mvc: MockMvc = MockMvcBuilders
        .standaloneSetup(FactoryDirectoryController(FakeFactory(), FactoryScopes(DurableProperties(), supervision, access)))
        .build()

    private fun body(owner: String?): String =
        mvc.perform(get("/api/durable/factory/workstreams").also { if (owner != null) it.header("X-External-User-Id", owner) })
            .andReturn().response.also { assertEquals(200, it.status) }.contentAsString

    @Test
    fun `the caller sees only the active workstreams its own access allows, never the rest of the tenant`() {
        val json = body("alice@example.com")

        assertTrue("\"workstreamId\":\"payments\"" in json, json)
        assertFalse("billing" in json || "old" in json, json)
        assertTrue(access.checks.all { it.second == "alice@example.com" })
    }

    @Test
    fun `an unidentified or unknown caller gets nothing, and an unreadable Factory gives an empty list, not an error`() {
        assertEquals("[]", body(null))
        assertEquals("[]", body("stranger@example.com"))
        supervision.failing["listWorkstreams"] = io.whozoss.durable.factory.FactoryReadException("Factory 503")
        assertEquals("[]", body("alice@example.com"))
    }
}
