package io.whozoss.durable.agentos

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.LocalSteering
import io.whozoss.durable.pipeline.ForbiddenException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A namespace named by the model is not a grant: the server-side per-owner catalogue decides first (fail closed), the
 * AgentOS READ probe is only a second check.
 */
class NamespaceAccessTest {
    private class FakeConnections(private val answer: (String) -> JsonNode) : AppConnections {
        val listed = mutableListOf<Pair<String, String?>>()
        override fun list(namespaceId: String, owner: String?): JsonNode {
            listed += namespaceId to owner
            return answer(namespaceId)
        }
        override fun authorize(namespaceId: String, owner: String?, integration: String): JsonNode = error("not used")
        override fun tools(namespaceId: String, owner: String?, integration: String): JsonNode = error("not used")
    }

    private val ok = ObjectMapper().createArrayNode() as JsonNode

    private fun catalog(raw: String) =
        NamespaceCatalog(DurableProperties(security = DurableProperties.Security(agentNamespaces = raw)))

    private fun access(raw: String, connections: FakeConnections) =
        OwnerNamespaceAccess(catalog(raw), AgentOsReadProbe(connections))

    @Test
    fun `an empty catalogue means no owner may use any namespace, and AgentOS is not even asked`() {
        val connections = FakeConnections { ok }
        val refused = assertFailsWith<ForbiddenException> { access("", connections).require("ns-1", "alice") }

        assertTrue("allowlist" in refused.message!!, refused.message)
        assertTrue(connections.listed.isEmpty())
    }

    @Test
    fun `a namespace the owner is not listed for is refused even when AgentOS would let them read it`() {
        val connections = FakeConnections { ok }
        val access = access("alice=ns-a,ns-b;bob=ns-c", connections)

        assertFailsWith<ForbiddenException> { access.require("ns-c", "alice") }
        assertFailsWith<ForbiddenException> { access.require("ns-a", "bob") }
        // Another owner, not in the catalogue at all.
        assertFailsWith<ForbiddenException> { access.require("ns-a", "carol") }
        assertTrue(connections.listed.isEmpty(), "the catalogue refuses before any AgentOS call: ${connections.listed}")
    }

    @Test
    fun `a listed namespace is then checked in AgentOS as the owner`() {
        val connections = FakeConnections { ok }
        access("alice=NS-A", connections).require("ns-a", "alice")

        assertEquals(listOf<Pair<String, String?>>("ns-a" to "alice"), connections.listed)
    }

    @Test
    fun `a listed namespace AgentOS refuses is refused, and an unreachable AgentOS fails closed`() {
        listOf(401, 403, 404).forEach { status ->
            val connections = FakeConnections { throw AgentOsRefusal(status, "no") }
            assertFailsWith<ForbiddenException> { access("alice=ns-a", connections).require("ns-a", "alice") }
        }
        val down = FakeConnections { throw AgentOsRefusal(502, "AgentOS unreachable") }
        // Not turned into a success: the check could not be made.
        assertFailsWith<AgentOsRefusal> { access("alice=ns-a", down).require("ns-a", "alice") }
    }

    // --- explicit local dev mode ---------------------------------------------------------------------

    private val localOn = LocalSteering(
        DurableProperties(security = DurableProperties.Security(localSteeringEnabled = true, localOwner = "local-dev")),
        "127.0.0.1",
    )

    private fun localAccess(raw: String, connections: FakeConnections) =
        OwnerNamespaceAccess(catalog(raw), AgentOsReadProbe(connections), localOn)

    @Test
    fun `local mode without catalogue needs no allowlist but still probes that the namespace exists and is readable`() {
        val connections = FakeConnections { ok }
        localAccess("", connections).require(" ns-1 ", "local-dev")

        assertEquals(listOf<Pair<String, String?>>("ns-1" to "local-dev"), connections.listed)

        val missing = FakeConnections { throw AgentOsRefusal(404, "no such namespace") }
        assertFailsWith<ForbiddenException> { localAccess("", missing).require("ns-x", "local-dev") }
        val down = FakeConnections { throw AgentOsRefusal(502, "AgentOS unreachable") }
        assertFailsWith<AgentOsRefusal> { localAccess("", down).require("ns-1", "local-dev") }
        assertFailsWith<IllegalArgumentException> { localAccess("", FakeConnections { ok }).require("  ", "local-dev") }
    }

    @Test
    fun `local mode still enforces a catalogue that is configured`() {
        val connections = FakeConnections { ok }
        val access = localAccess("local-dev=ns-a", connections)

        access.require("ns-a", "local-dev")
        assertFailsWith<ForbiddenException> { access.require("ns-b", "local-dev") }
        assertEquals(listOf<Pair<String, String?>>("ns-a" to "local-dev"), connections.listed)
    }

    @Test
    fun `the default mode keeps refusing without a catalogue (local steering off)`() {
        val connections = FakeConnections { ok }
        val off = OwnerNamespaceAccess(catalog(""), AgentOsReadProbe(connections), LocalSteering.disabled())

        assertFailsWith<ForbiddenException> { off.require("ns-1", "local-dev") }
        assertTrue(connections.listed.isEmpty())
    }

    @Test
    fun `the catalogue is parsed strictly`() {
        assertTrue(catalog("alice=ns-a,ns-b").allows("alice", " NS-B "))
        assertFalse(catalog("alice=ns-a").allows("alice", "ns-b"))
        assertFalse(catalog("").configured)
        assertFailsWith<IllegalArgumentException> { catalog("no-separator") }
        assertFailsWith<IllegalArgumentException> { catalog("alice=") }
        assertFailsWith<IllegalArgumentException> { catalog("=ns-a") }
    }
}
