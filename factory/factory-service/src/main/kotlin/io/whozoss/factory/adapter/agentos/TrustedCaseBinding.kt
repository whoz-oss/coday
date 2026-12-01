package io.whozoss.factory.adapter.agentos

import io.whozoss.factory.workflow.domain.WorkflowTicket

/**
 * Trusted identities bound to an AgentOS case at the Factory boundary.
 *
 * Every field originates from the Factory authority — the durable agent
 * attempt, the resolved capability and the governed work environment — and
 * never from LLM-supplied arguments. The binding is the single vehicle
 * carrying these identities through the [AgentRuntimeAdapter] lifecycle:
 * create, turn start, observation, reconciliation and shutdown.
 *
 * @property caseId deterministic, Factory-assigned case identifier.
 * @property attemptId durable attempt identifier; the idempotency key.
 * @property namespaceId owning namespace, when the caller boundary resolved
 *   one (legacy entry points that never carried it pass null).
 * @property parentCaseId parent case of this execution inside the durable case
 *   family (Lot B): `null` for the entry (root) agent step and the run's
 *   `rootCaseId` for every subsequent (child) sub-case. Carried verbatim to
 *   AgentOS (`parentCaseId`) and used as the family-compatibility proof when a
 *   case is adopted from a cold cache (never silently dropped).
 * @property runtimeId identifier of the runtime serving the case (e.g.
 *   `agentos-primary`), when known.
 * @property capabilityToken single-use capability token bound to the attempt.
 * @property environmentRef governed work-environment reference of the attempt.
 * @property environmentRevision expected revision of [environmentRef].
 * @property externalUserId trusted external identity forwarded as
 *   `X-External-User-Id`.
 * @property title optional title used only if this binding creates a new case;
 *   recovery never updates an existing AgentOS case.
 */
data class TrustedCaseBinding(
    val caseId: String,
    val attemptId: String,
    val namespaceId: String? = null,
    val parentCaseId: String? = null,
    val runtimeId: String? = null,
    val capabilityToken: String? = null,
    val agentName: String? = null,
    val environmentRef: String? = null,
    val environmentRevision: Int? = null,
    val externalUserId: String? = null,
    /** Optional title used only when this binding creates a new AgentOS case. */
    val title: String? = null,
    /**
     * Optional case-level model override (AgentOS `modelName`). Sent only when this binding creates a new AgentOS
     * case; recovery never updates an existing case, so the model of a case is fixed at its creation.
     */
    val modelName: String? = null,
    /**
     * Tenant of the durable attempt. Required to read or write execution-bound metadata (observed model):
     * attempt and case ids derive from workflow/step ids only, so they are NOT unique across tenants.
     * `null` (legacy entry points) disables that metadata rather than guessing a tenant.
     */
    val scope: io.whozoss.factory.persistence.TenantScope? = null,
)

/** Formats a new step case from its durable attempt number. */
fun stepCaseTitle(stepLabel: String, attemptNumber: Int): String = "$stepLabel #$attemptNumber"

/**
 * Formats only the information supplied at launch; AgentOS handles its own default naming.
 * The ticket reference is a Jira key or a GitHub issue reference (see [WorkflowTicket.displayReference]).
 */
fun rootCaseTitle(ticket: String?, explicitTitle: String?, instructions: String? = null): String? {
    val key = WorkflowTicket.displayReference(ticket)
    val title = explicitTitle?.trim()?.takeIf { it.isNotEmpty() }
    val excerpt = if (title == null) instructions?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }
        ?.let { if (it.length > 100) it.take(100).trimEnd() + "…" else it } else null
    return listOfNotNull(key, title ?: excerpt)
        .joinToString(" ").takeIf { it.isNotEmpty() }
}

/** Root metadata persisted by Factory on new workflows; null marker preserves legacy behavior. */
fun rootCaseTitle(instance: Map<String, Any?>): String? {
    val ticket = instance["ticket"] as? String
    val explicit = instance["caseTitleExplicit"] as? Boolean
    val title = instance["title"] as? String
    val instructions = if (explicit == false) ((instance["controllerRequest"] as? Map<*, *>)?.get("text") as? String)?.takeIf { it.isNotBlank() } else null
    return if (explicit == null) title else rootCaseTitle(ticket, title.takeIf { explicit }, instructions)
}
