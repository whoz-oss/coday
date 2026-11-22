package io.whozoss.durable.factory

import io.whozoss.durable.agentos.NamespaceAccess
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.LocalSteering
import io.whozoss.durable.domain.FactoryScope
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.effectiveFactoryScope
import io.whozoss.durable.domain.factoryNamespaceId
import io.whozoss.durable.pipeline.ForbiddenException
import org.springframework.stereotype.Component

/** One Factory namespace a sweep reads, with the workstream it belongs to (null for a watch of ONE namespace stored before the scope existed). */
data class FactoryTarget(val namespaceId: String, val workstreamId: String? = null, val workstreamName: String? = null) {
    /** What a message calls it: the workstream when known, nothing for a plain single namespace (the legacy wording is kept). */
    val label: String? get() = workstreamName ?: workstreamId
}

/**
 * What a sweep reads: [targets], the cursor to store for the next turn, what the sweep must say ([warnings], [truncated]) and whether one unreadable
 * namespace must fail the whole sweep ([failFast]: always for a single namespace or workstream, never for a watch of several, where it is reported and
 * the others are still read).
 */
data class FactoryTargets(
    val targets: List<FactoryTarget>,
    val nextCursor: String? = null,
    val warnings: List<String> = emptyList(),
    val truncated: Boolean = false,
    val failFast: Boolean = true,
)

/**
 * Which Factory namespaces a watch of Factory executions may read. The one rule, used at creation, at start, at every sweep and when evidence is read:
 *
 * - [FactoryScope.NAMESPACE] (what every watch stored before the scope existed reads): its ONE namespace, as before. No I/O.
 * - [FactoryScope.WORKSTREAM]: the one workstream the watch names (its id, name or namespace id, as Factory lists it), resolved against Factory's
 *   registry, then its namespace is checked against the OWNER of the watch.
 * - [FactoryScope.ALL]: every active workstream of the registry whose namespace the OWNER may read.
 *
 * Authorization is never the Factory credential: it is configured once for the service and lists the whole tenant of its token. What a watch may read is
 * decided here, per namespace, by the existing owner mechanism ([NamespaceAccess]: the server-side catalogue `DURABLE_AGENT_NAMESPACES` first, then the
 * AgentOS read of the owner, or only the AgentOS read in the explicit local mode), and again at every sweep so that a revoked access stops the read.
 * A watch without an identified owner reads no workstream (outside the explicit local mode, where the owner is the fixed local one).
 *
 * Reads are bounded and fair: at most `durable.factory.max-workstreams` workstreams are examined and `max-namespaces` namespaces read per sweep, in a ring
 * (ordered by namespace id) that resumes after the last one examined, so that none starves; what is left for the next turn is reported, never silent.
 */
@Component
class FactoryScopes(
    properties: DurableProperties,
    private val factory: FactorySupervision,
    private val access: NamespaceAccess,
    private val local: LocalSteering = LocalSteering.disabled(),
) {
    private val props = properties.factory

    /** What [watch] reads this sweep. [cursor] is the one stored by the previous sweep (the last namespace examined). Throws what [verify] throws. */
    fun targetsOf(watch: Watch, cursor: String?): FactoryTargets = when (watch.actions.effectiveFactoryScope) {
        FactoryScope.NAMESPACE -> FactoryTargets(listOf(FactoryTarget(watch.factoryNamespaceId)))
        FactoryScope.WORKSTREAM -> FactoryTargets(listOf(workstreamTarget(watch)))
        FactoryScope.ALL -> allTargets(watch, cursor)
    }

    /**
     * Throws when the watch may not read what it asks for: [ForbiddenException] when the owner may not read a named workstream or none of the workstreams
     * of Factory, [IllegalArgumentException] when the named workstream does not exist (or several match, or it is not active). A watch of every
     * workstream is allowed while Factory lists none yet.
     */
    fun verify(watch: Watch) {
        targetsOf(watch, null)
    }

    /**
     * Whether [namespaceId], the namespace of an item of the watch, may still be read for it (the failure analysis reads Factory with the namespace of the
     * ITEM, never the one of the watch). False, never an exception, when it may not.
     */
    fun permits(watch: Watch, namespaceId: String): Boolean = try {
        when (watch.actions.effectiveFactoryScope) {
            FactoryScope.NAMESPACE -> namespaceId.equals(watch.factoryNamespaceId, ignoreCase = true)
            FactoryScope.WORKSTREAM -> workstreamTarget(watch).namespaceId.equals(namespaceId, ignoreCase = true)
            FactoryScope.ALL -> allowed(ownerOf(watch), namespaceId)
        }
    } catch (e: ForbiddenException) {
        false
    } catch (e: RuntimeException) {
        // Unknown workstream, Factory or AgentOS unreachable, anything that cannot be confirmed: not permitted (fail closed).
        false
    }

    /**
     * The workstreams [owner] may read, for a picker (the cockpit): the active ones of Factory's registry whose namespace the owner may use. Empty, never an
     * exception, when Factory or the authorization cannot be read (the form then keeps a text field), and always empty without an owner.
     */
    fun readableBy(owner: String?): List<FactoryWorkstream> {
        val who = owner?.trim()?.takeIf { it.isNotEmpty() } ?: local.owner ?: return emptyList()
        return try {
            registry().items
                .filter { it.status.equals(ACTIVE, ignoreCase = true) && it.namespaceId?.let(NAMESPACE_ID::matches) == true }
                .sortedBy { (it.name ?: it.workstreamId).lowercase() }
                .take(props.maxWorkstreams.coerceAtLeast(1))
                .filter { allowed(who, it.namespaceId!!) }
        } catch (e: RuntimeException) {
            emptyList()
        }
    }

    // ---------------------------------------------------------------------------------------------

    private fun ownerOf(watch: Watch): String =
        watch.owner?.trim()?.takeIf { it.isNotEmpty() } ?: local.owner
            ?: throw ForbiddenException(
                "This watch has no identified owner, so it cannot read Factory workstreams (what a watch may read is decided from its owner). " +
                    "Watch ONE Factory namespace instead, or run the explicit local mode.",
            )

    /** True when the owner may use the namespace; the existing check, namespace by namespace. Another failure (AgentOS down) is not a refusal: it propagates. */
    private fun allowed(owner: String, namespaceId: String): Boolean = try {
        access.require(namespaceId, owner)
        true
    } catch (e: ForbiddenException) {
        false
    }

    private fun registry(): FactoryRead<FactoryWorkstream> = factory.listWorkstreams()

    private fun workstreamTarget(watch: Watch): FactoryTarget {
        val owner = ownerOf(watch)
        val filter = watch.actions.factoryWorkstream?.trim().orEmpty()
        require(filter.isNotEmpty()) { "This watch names no Factory workstream" }
        val all = registry().items
        val byId = all.filter { it.workstreamId.equals(filter, ignoreCase = true) }
        val matches = byId.takeIf { it.size == 1 }
            ?: all.filter { it.name.equals(filter, ignoreCase = true) || it.namespaceId.equals(filter, ignoreCase = true) }
        require(matches.isNotEmpty()) { "No Factory workstream matches '$filter' (give its id, its name or its namespace id)" }
        require(matches.size == 1) {
            "Several Factory workstreams match '$filter' (${matches.joinToString { it.workstreamId }}): give the workstream id"
        }
        val ws = matches.single()
        val namespace = ws.namespaceId?.takeIf { NAMESPACE_ID.matches(it) }
            ?: throw IllegalArgumentException("Factory workstream '${ws.workstreamId}' maps no valid namespace: it cannot be read")
        require(ws.status.equals(ACTIVE, ignoreCase = true)) { "Factory workstream '${ws.workstreamId}' is ${ws.status.ifBlank { "not active" }}: it cannot be read" }
        if (!allowed(owner, namespace)) {
            throw ForbiddenException("The owner of this watch may not read Factory workstream '${ws.workstreamId}': its namespace is not in the allowed namespaces.")
        }
        return FactoryTarget(namespace, ws.workstreamId, ws.name)
    }

    private fun allTargets(watch: Watch, cursor: String?): FactoryTargets {
        val owner = ownerOf(watch)
        val read = registry()
        val warnings = mutableListOf<String>()
        var truncated = false
        if (read.truncated) {
            truncated = true
            warnings += "Factory lists more workstreams than the ${read.items.size} read: the others are not watched"
        }
        val usable = read.items
            .filter { it.status.equals(ACTIVE, ignoreCase = true) && it.namespaceId?.let(NAMESPACE_ID::matches) == true }
            .distinctBy { it.namespaceId!!.lowercase() }
            .sortedBy { it.namespaceId!!.lowercase() }
        val unusable = read.items.size - usable.size
        if (unusable > 0) warnings += "$unusable Factory workstream(s) are not active or map no valid namespace: not read"

        // The ring resumes after the last namespace examined by the previous sweep.
        val resume = cursor?.lowercase()?.let { c -> usable.indexOfFirst { it.namespaceId!!.lowercase() > c } }?.takeIf { it >= 0 } ?: 0
        val ring = usable.drop(resume) + usable.take(resume)
        val readCap = props.maxNamespaces.coerceAtLeast(1)
        val examineCap = props.maxWorkstreams.coerceAtLeast(1)

        val targets = ArrayList<FactoryTarget>()
        var denied = 0
        var examined = 0
        var last: String? = null
        for (ws in ring) {
            if (targets.size >= readCap || examined >= examineCap) break
            examined++
            last = ws.namespaceId!!.lowercase()
            if (allowed(owner, ws.namespaceId)) targets += FactoryTarget(ws.namespaceId, ws.workstreamId, ws.name) else denied++
        }
        val left = ring.size - examined
        if (left > 0) {
            truncated = true
            warnings += "$left Factory workstream(s) are not examined this sweep (at most $readCap read and $examineCap examined per sweep): they are read in turn at the next sweeps"
        }
        if (denied > 0) warnings += "$denied Factory workstream(s) are not in the allowed namespaces of the owner: not read"
        if (targets.isEmpty() && denied > 0 && left == 0) {
            throw ForbiddenException("The owner of this watch may read none of the $denied Factory workstream(s) (their namespaces are not in the allowed namespaces): nothing is watched.")
        }
        if (usable.isEmpty()) warnings += "Factory lists no active workstream: nothing is watched yet"
        return FactoryTargets(targets, nextCursor = last, warnings = warnings, truncated = truncated, failFast = false)
    }

    companion object {
        private const val ACTIVE = "active"
        private val NAMESPACE_ID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        /** For code that has no namespace authorization at hand (fixtures, one-namespace use): a watch of one namespace works, any other scope is refused. */
        fun namespaceOnly(properties: DurableProperties, factory: FactorySupervision): FactoryScopes =
            FactoryScopes(
                properties, factory,
                object : NamespaceAccess {
                    override fun require(namespaceId: String, owner: String) {
                        throw ForbiddenException("No namespace authorization is available here: only a watch of ONE Factory namespace can be read.")
                    }
                },
            )
    }
}
