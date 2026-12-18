package io.whozoss.factory.adapter.agentos

import io.whozoss.factory.workflow.domain.ResponsibilityKind
import io.whozoss.factory.workflow.domain.WorkflowStepDefinition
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
 * @property title optional title used when this binding creates a new case. For a sub-case carrying
 *   [stepTitleBase], it is also applied to a reused Factory-titled case (see the adapter); a root case is never
 *   renamed.
 * @property stepTitleBase truncated step name of a sub-case (`null` for the root case and legacy callers): a reused
 *   case whose title is exactly this base or `<base> #<digits>` is renamed to [title].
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
    /** Optional title used when this binding creates a new AgentOS case (and, with [stepTitleBase], on reuse). */
    val title: String? = null,
    /** Truncated step name of a sub-case; `null` for the root case. Enables the best-effort rename on reuse. */
    val stepTitleBase: String? = null,
    /**
     * Optional case-level model override (AgentOS `modelName`). Sent only when this binding creates a new AgentOS
     * case; recovery never updates an existing case, so the model of a case is fixed at its creation.
     */
    val modelName: String? = null,
    /**
     * Whether the agent of a case created by this binding may delegate to its sub-agents (AgentOS `delegation`). Sent
     * on creation only: an existing case is never updated. `false` by default because Factory follows only the events
     * of its own cases, so a delegated sub-case would be out of its sight unless the step author opts in
     * (`responsibility.delegation`). The key is always sent explicitly, since the AgentOS default is `true`.
     */
    val delegation: Boolean = false,
    /**
     * Tenant of the durable attempt. Required to read or write execution-bound metadata (observed model):
     * attempt and case ids derive from workflow/step ids only, so they are NOT unique across tenants.
     * `null` (legacy entry points) disables that metadata rather than guessing a tenant.
     */
    val scope: io.whozoss.factory.persistence.TenantScope? = null,
)

/** Maximum length of a step name used in a case title. */
const val STEP_TITLE_MAX = 30

/** Step name cut to [STEP_TITLE_MAX] characters (trailing blanks removed before the ellipsis). */
fun shortStepName(name: String): String {
    val trimmed = name.trim()
    return if (trimmed.length > STEP_TITLE_MAX) trimmed.take(STEP_TITLE_MAX).trimEnd() + "…" else trimmed
}

/**
 * Name of the single entry agent step (agent step without dependency) of a step list, or `null` when there is not
 * exactly one. Never throws: it only feeds a title fallback.
 */
fun entryAgentStepName(steps: List<WorkflowStepDefinition>): String? =
    steps.filter { it.responsibility.kind == ResponsibilityKind.AGENT && it.dependsOn.isEmpty() }
        .singleOrNull()?.name

/**
 * Title of a sub-case: the short step name for the first attempt, `<short name> #N` from the second one.
 * The suffix is added after the cut so it is never truncated.
 */
fun stepCaseTitle(stepLabel: String, attemptNumber: Int): String =
    shortStepName(stepLabel) + if (attemptNumber >= 2) " #$attemptNumber" else ""

/**
 * Formats the root title from what was supplied at launch: `<reference> <title or instructions excerpt>`.
 * The reference is a normalised ticket (see [WorkflowTicket.displayReference]). When nothing at all is supplied the
 * short name of the entry step ([entryStepName]) is used, or `null` when it is unknown too.
 */
fun rootCaseTitle(
    ticket: String?,
    explicitTitle: String?,
    instructions: String? = null,
    entryStepName: String? = null,
): String? {
    val key = WorkflowTicket.displayReference(ticket)
    val title = explicitTitle?.trim()?.takeIf { it.isNotEmpty() }
    val excerpt = if (title == null) instructions?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }
        ?.let { if (it.length > 100) it.take(100).trimEnd() + "…" else it } else null
    return listOfNotNull(key, title ?: excerpt)
        .joinToString(" ").takeIf { it.isNotEmpty() }
        ?: entryStepName?.takeIf { it.isNotBlank() }?.let(::shortStepName)?.takeIf { it.isNotEmpty() }
}

/**
 * Root metadata persisted by Factory on new workflows; null marker preserves legacy behavior (the stored title is
 * kept as is). [entryStepName] only applies to new workflows.
 */
fun rootCaseTitle(instance: Map<String, Any?>, entryStepName: String? = null): String? {
    val ticket = instance["ticket"] as? String
    val explicit = instance["caseTitleExplicit"] as? Boolean
    val title = instance["title"] as? String
    val instructions = if (explicit == false) ((instance["controllerRequest"] as? Map<*, *>)?.get("text") as? String)?.takeIf { it.isNotBlank() } else null
    return if (explicit == null) title else rootCaseTitle(ticket, title.takeIf { explicit }, instructions, entryStepName)
}
