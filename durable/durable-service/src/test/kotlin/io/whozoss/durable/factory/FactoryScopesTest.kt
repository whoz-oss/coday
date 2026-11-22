package io.whozoss.durable.factory

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.FactoryScope
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.pipeline.FactoryRunState
import io.whozoss.durable.pipeline.ForbiddenException
import io.whozoss.durable.support.FakeFactorySupervision
import io.whozoss.durable.support.FakeNamespaceAccess
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Which Factory namespaces a watch may read: the one rule of creation, start, every sweep and the evidence of a failure. Authorization is the owner's, namespace
 * by namespace, never the configured Factory credential (which lists the whole tenant); anything that cannot be confirmed is refused.
 */
class FactoryScopesTest {
    private val a = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val b = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val c = "cccccccc-cccc-cccc-cccc-cccccccccccc"
    private val at = Instant.parse("2026-01-01T10:00:00Z")

    private val factory = FakeFactorySupervision()
    private val access = FakeNamespaceAccess(mapOf("alice" to setOf(a, b, c)))

    private fun scopes(props: DurableProperties = DurableProperties()) = FactoryScopes(props, factory, access)

    private fun ws(id: String, ns: String?, status: String = "active", name: String? = id.uppercase()) = FactoryWorkstream(id, name, status, ns)

    private fun watch(scope: FactoryScope? = FactoryScope.ALL, workstream: String? = null, owner: String? = "alice", namespace: String? = null) = Watch(
        id = "w", name = "w", namespaceId = "host", owner = owner,
        actions = WatchActions(factoryScope = scope, factoryWorkstream = workstream, factoryNamespaceId = namespace),
        createdAt = at, updatedAt = at,
    )

    @Test
    fun `a watch with no scope is the legacy one - its one namespace, no registry read, no authorization`() {
        access.allowed = emptyMap()
        val plan = scopes().targetsOf(watch(scope = null, owner = null, namespace = a), cursor = null)

        assertEquals(listOf(a), plan.targets.map { it.namespaceId })
        assertNull(plan.targets.single().label)
        assertTrue(plan.failFast)
        assertTrue(factory.calls.isEmpty() && access.checks.isEmpty())
        // Its host namespace when it names none.
        assertEquals(listOf("host"), scopes().targetsOf(watch(scope = null), null).targets.map { it.namespaceId })
        assertTrue(scopes().permits(watch(scope = null, namespace = a), a.uppercase()))
        assertFalse(scopes().permits(watch(scope = null, namespace = a), b))
    }

    @Test
    fun `ALL reads the active workstreams the owner may read, labelled, and says what it did not read`() {
        factory.workstreams += listOf(ws("w-b", b), ws("w-a", a), ws("w-paused", c, status = "paused"), ws("w-unmapped", null), ws("w-denied", "dddddddd-dddd-dddd-dddd-dddddddddddd"))

        val plan = scopes().targetsOf(watch(), null)

        assertEquals(listOf(a, b), plan.targets.map { it.namespaceId }, "ordered by namespace id")
        assertEquals(listOf("W-A", "W-B"), plan.targets.map { it.label })
        assertFalse(plan.failFast)
        assertTrue(plan.warnings.any { "2 Factory workstream(s) are not active or map no valid namespace" in it }, plan.warnings.toString())
        assertTrue(plan.warnings.any { "1 Factory workstream(s) are not in the allowed namespaces" in it }, plan.warnings.toString())
        assertTrue(access.checks.all { it.second == "alice" }, "always as the owner of the watch")
    }

    @Test
    fun `no identified owner, or no readable workstream, is refused - fail closed, while an empty Factory is only said`() {
        factory.workstreams += ws("w-a", a)
        assertFailsWith<ForbiddenException> { scopes().targetsOf(watch(owner = null), null) }
        assertFailsWith<ForbiddenException> { scopes().targetsOf(watch(owner = "   "), null) }
        access.allowed = mapOf("alice" to emptySet())
        assertFailsWith<ForbiddenException> { scopes().targetsOf(watch(), null) }

        factory.workstreams.clear()
        val plan = scopes().targetsOf(watch(), null)
        assertTrue(plan.targets.isEmpty() && plan.warnings.any { "no active workstream" in it })
    }

    @Test
    fun `an authorization that cannot be answered is never a grant - the read fails, and permits says no`() {
        factory.workstreams += ws("w-a", a)
        val broken = object : io.whozoss.durable.agentos.NamespaceAccess {
            override fun require(namespaceId: String, owner: String) {
                throw IllegalStateException("AgentOS down")
            }
        }
        val down = FactoryScopes(DurableProperties(), factory, broken)

        assertFailsWith<IllegalStateException> { down.targetsOf(watch(), null) }
        assertFalse(down.permits(watch(), a))
        // Factory unreadable is the same.
        factory.failing["listWorkstreams"] = FactoryReadException("Factory 503")
        assertFailsWith<FactoryReadException> { scopes().targetsOf(watch(), null) }
        assertTrue(scopes().readableBy("alice").isEmpty())
    }

    @Test
    fun `a namespace beyond the per-sweep cap is read at a following sweep, by cursor, so that none starves`() {
        factory.workstreams += listOf(ws("w-a", a), ws("w-b", b), ws("w-c", c))
        val scopes = scopes(DurableProperties(factory = DurableProperties.Factory(maxNamespaces = 2, maxWorkstreams = 3)))

        val first = scopes.targetsOf(watch(), null)
        assertEquals(listOf(a, b), first.targets.map { it.namespaceId })
        assertTrue(first.truncated && first.warnings.any { "not examined this sweep" in it }, first.warnings.toString())

        val second = scopes.targetsOf(watch(), first.nextCursor)
        assertEquals(listOf(c, a), second.targets.map { it.namespaceId }, "resumes after the last one examined")
    }

    @Test
    fun `a named workstream is found by id, name or namespace id, must be active and mapped, and only then checked against the owner`() {
        factory.workstreams += listOf(ws("pay", a, name = "Payments"), ws("old", b, status = "archived"), ws("nomap", null), ws("x1", c, name = "Twin"), ws("x2", "dddddddd-dddd-dddd-dddd-dddddddddddd", name = "twin"))

        listOf("pay", "PAY", "payments", a).forEach { assertEquals(a, scopes().targetsOf(watch(FactoryScope.WORKSTREAM, it), null).targets.single().namespaceId, it) }
        assertFailsWith<IllegalArgumentException> { scopes().targetsOf(watch(FactoryScope.WORKSTREAM, "old"), null) }
        assertFailsWith<IllegalArgumentException> { scopes().targetsOf(watch(FactoryScope.WORKSTREAM, "nomap"), null) }
        assertFailsWith<IllegalArgumentException> { scopes().targetsOf(watch(FactoryScope.WORKSTREAM, "twin"), null) }
        assertFailsWith<IllegalArgumentException> { scopes().targetsOf(watch(FactoryScope.WORKSTREAM, "  "), null) }
        access.allowed = mapOf("alice" to setOf(b))
        assertFailsWith<ForbiddenException> { scopes().targetsOf(watch(FactoryScope.WORKSTREAM, "pay"), null) }
    }

    @Test
    fun `the namespace of an item is permitted only if the scope still reads it for the owner`() {
        factory.workstreams += listOf(ws("w-a", a), ws("w-b", b))
        access.allowed = mapOf("alice" to setOf(a))

        assertTrue(scopes().permits(watch(), a))
        assertFalse(scopes().permits(watch(), b), "in the registry but not allowed to the owner")
    }

    @Test
    fun `a workstream scope permits only the namespace of its workstream`() {
        factory.workstreams += listOf(ws("w-a", a), ws("w-b", b))
        val named = watch(FactoryScope.WORKSTREAM, "w-a")

        assertTrue(scopes().permits(named, a))
        assertFalse(scopes().permits(named, b))
        access.allowed = emptyMap()
        assertFalse(scopes().permits(named, a), "revoked since")
    }

    @Test
    fun `the evidence of a failure is only read in a namespace the watch may still read`() {
        factory.workstreams += listOf(ws("w-a", a), ws("w-b", b))
        access.allowed = mapOf("alice" to setOf(a))
        val collector = FailureEvidenceCollector(DurableProperties(), factory, scopes())

        fun item(ns: String?) = WorkItem(
            id = "i", watchId = "w", fingerprint = "fp", sourceKind = SourceKind.FACTORY_RUNS,
            attributes = buildMap<String, Any?> {
                ns?.let { put("namespace", it) }
                put(FactoryRunState.KIND, "workflow")
                put(FactoryRunState.FACTORY_ID, "wf-1")
            },
            firstSeen = at, lastSeen = at, createdAt = at, updatedAt = at,
        )

        val denied = collector.collect(watch(), item(b))
        assertFalse(denied.complete)
        assertTrue(denied.notes.single().contains("not readable by the owner of the watch"), denied.notes.toString())
        assertTrue(denied.ids.isEmpty() && factory.called("attempts").isEmpty() && factory.called("blockers").isEmpty() && factory.called("evidence").isEmpty())

        val allowed = collector.collect(watch(), item(a))
        assertTrue(allowed.notes.none { "not readable" in it })
        assertTrue(factory.called("attempts").isNotEmpty())

        // An item stored before the namespace was recorded on it falls back on the namespace of a legacy watch.
        factory.calls.clear()
        collector.collect(watch(scope = null, namespace = a), item(null))
        assertEquals(listOf("attempts", "blockers", "evidence"), factory.calls.map { it.first })
    }

    @Test
    fun `the picker lists only the active workstreams the caller may read, never anything for an unidentified caller`() {
        factory.workstreams += listOf(ws("w-b", b, name = "beta"), ws("w-a", a, name = "Alpha"), ws("w-paused", c, status = "paused"), ws("w-denied", "dddddddd-dddd-dddd-dddd-dddddddddddd"))

        assertEquals(listOf("w-a", "w-b"), scopes().readableBy("alice").map { it.workstreamId })
        assertTrue(scopes().readableBy(null).isEmpty() && scopes().readableBy("  ").isEmpty())
        assertTrue(scopes().readableBy("stranger").isEmpty())
    }
}
