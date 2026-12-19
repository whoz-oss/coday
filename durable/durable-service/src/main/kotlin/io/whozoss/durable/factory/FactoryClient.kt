package io.whozoss.durable.factory

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.agentos.AppToolAnswers
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import io.whozoss.durable.domain.Cursors
import java.time.Instant
import java.time.OffsetDateTime
import mu.KLogging
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException

/** What coday-durable needs to know about a Factory workflow it did not start itself. */
data class WorkflowState(
    val exists: Boolean,
    /** Factory projection status: pending, running, waiting_human, blocked, completed, failed, cancelled… */
    val status: String?,
    val pullRequestUrl: String?,
    val pullRequestNumber: Int?,
    /** Brief diagnostic of why the workflow failed (failing step, attempt failureCode, blocker message). */
    val failureReason: String? = null,
)

/** Either the started workflow's id, or why it did not start (the action stays planned). */
data class WorkflowStart(val workflowId: String?, val error: String? = null)

/** One workflow definition registered in Factory (a type at one version), as the cockpit offers it. */
data class FactoryWorkflowOption(
    val workflowType: String,
    val version: String,
    val definitionHash: String? = null,
    val title: String? = null,
)

data class FactoryWorkflowMatch(
    val workflowId: String,
    val namespaceId: String,
    val status: String?,
    val pullRequestUrl: String? = null,
    val pullRequestNumber: Int? = null,
    val failureReason: String? = null,
)

interface FactoryWorkflows {
    fun get(namespaceId: String, workflowId: String): WorkflowState

    /** [get] as [owner], the watch owner (the identity AgentOS runs the call for). Implementations that do not need it keep the default. */
    fun get(namespaceId: String, workflowId: String, owner: String?): WorkflowState = get(namespaceId, workflowId)

    /**
     * `start_workflow`; the same [idempotencyKey] replays the same run instead of starting a second one.
     * [workflowType] is a Factory type (`bug-fix`) or a type pinned to a version (`accessibility-ticket@1.3.0`).
     */
    fun start(namespaceId: String, workflowType: String, title: String, ticket: String, idempotencyKey: String): WorkflowStart

    /** [start] as [owner], the watch owner. Implementations that do not need it keep the default. */
    fun start(namespaceId: String, workflowType: String, title: String, ticket: String, idempotencyKey: String, owner: String?): WorkflowStart =
        start(namespaceId, workflowType, title, ticket, idempotencyKey)

    /**
     * [start] with the run's [initialRequest] (Factory's free-text description of the work, at most [FactoryClient.INITIAL_REQUEST_MAX] characters): what
     * the Slack feedback bug analysis passes, the message having no ticket yet. Implementations that cannot pass it keep the default.
     */
    fun start(
        namespaceId: String,
        workflowType: String,
        title: String,
        ticket: String,
        idempotencyKey: String,
        owner: String?,
        initialRequest: String?,
    ): WorkflowStart = start(namespaceId, workflowType, title, ticket, idempotencyKey, owner)

    /**
     * Finds the latest workflow in Factory for [ticket] across active workstreams (or in [preferredNamespaceId]), so `RECONCILE` can
     * follow a run even when it was launched in another workstream/namespace or replaced by a newer run for the same ticket.
     */
    fun findLatestForTicket(preferredNamespaceId: String, ticket: String, currentWorkflowId: String?, owner: String? = null): FactoryWorkflowMatch? = null

    /** The workflow definitions registered in Factory; empty when Factory cannot be read. */
    fun definitions(): List<FactoryWorkflowOption> = emptyList()
}

/**
 * Factory workstream HTTP API: `start_workflow` (direct executor) and `get_workflow` (reconcile on
 * each sweep), plus the registry of workflow definitions (what a watch can start).
 *
 * Those three go through AgentOS when [DurableProperties.Factory.mode] allows it (default `auto`): app tool calls as the watch owner on the
 * `FACTORY_WORKSTREAM` integration (`start_workflow` with its `Idempotency-Key`, `get_workflow`) and `FACTORY_AUTHORING__list_definitions`, so
 * the Factory credential is the owner's Auth Setting in AgentOS, not [DurableProperties.Factory.bearerToken]. In `auto`, an integration that is not
 * installed (or not granted to the app) falls back to the direct route on the configured URL, so an install without it keeps working; `agentos`
 * never falls back. The read-only surveillance of Factory executions ([FactorySupervision]) is not part of that and always uses the configured URL.
 */
@Component
class FactoryClient(
    properties: DurableProperties,
    private val appTools: AppTools? = null,
    private val settings: DurableSettingsService = DurableSettingsService(properties),
) : FactoryWorkflows, FactorySupervision {
    private val props = properties.factory
    private val mode = props.mode.trim().lowercase()

    /** AgentOS is tried first (unless `api` is forced) when there is a way to call it. */
    private val viaAgentOs: Boolean get() = appTools != null && mode != "api"

    /** In `auto`, an AgentOS that did not run the tool (integration missing, not granted, caller refused) hands over to the direct route. */
    private fun fallsBack(result: AppToolResult): Boolean = mode != "agentos" && result.errorType in DID_NOT_RUN

    private val rest: RestClient by lazy {
        val builder = RestClient.builder().baseUrl(props.url.trimEnd('/'))
        if (props.bearerToken.isNotBlank()) builder.defaultHeader("Authorization", "Bearer ${props.bearerToken}")
        builder.build()
    }

    override fun get(namespaceId: String, workflowId: String): WorkflowState = get(namespaceId, workflowId, null)

    override fun get(namespaceId: String, workflowId: String, owner: String?): WorkflowState {
        if (viaAgentOs) {
            val result = appTools!!.call(
                namespaceId, owner, "${settings.current().factoryIntegration}__get_workflow",
                mapOf("namespaceId" to namespaceId, "workflowId" to workflowId),
            )
            if (result.success) {
                val envelope = AppToolAnswers.tree(result)
                    ?: throw IllegalStateException("Factory get_workflow through AgentOS: unreadable answer (empty, cut by maxResponseChars, or not JSON)")
                val parsed = stateOf(envelope)
                if (!parsed.exists) findAcrossWorkstreams(workflowId, excludeNamespaceId = namespaceId)?.let { return it }
                return parsed
            }
            if (!fallsBack(result)) {
                findAcrossWorkstreams(workflowId, excludeNamespaceId = namespaceId)?.let { return it }
                throw IllegalStateException("Factory get_workflow through AgentOS: ${AppToolAnswers.describe(result)}")
            }
            logger.warn { "[Factory] get_workflow through AgentOS not possible (${AppToolAnswers.describe(result)}): direct route" }
        }
        val direct = getDirect(namespaceId, workflowId)
        if (!direct.exists) findAcrossWorkstreams(workflowId, excludeNamespaceId = namespaceId)?.let { return it }
        return direct
    }

    private fun getDirect(namespaceId: String, workflowId: String): WorkflowState {
        val envelope = try {
            rest.get()
                .uri("/api/factory/workstream-service/workflows/{id}?namespaceId={ns}", workflowId, namespaceId)
                .retrieve()
                .body(JsonNode::class.java)
        } catch (e: RestClientResponseException) {
            if (e.statusCode.value() == 404) return WorkflowState(false, null, null, null)
            throw e
        }
        return stateOf(envelope)
    }

    private fun stateOf(envelope: JsonNode?): WorkflowState {
        val data = envelope?.path("data") ?: return WorkflowState(false, null, null, null)
        if (data.path("state").asText() != "existing") return WorkflowState(false, null, null, null)
        val rawStatus = data.path("status").textValue()
        val status = effectiveStatus(rawStatus, data)
        val pr = pullRequestOf(data)
        val failureReason = if (status == "failed" || status == "cancelled") extractFailureReason(data) else null
        return WorkflowState(
            exists = true,
            status = status,
            pullRequestUrl = pr?.first,
            pullRequestNumber = pr?.second,
            failureReason = failureReason,
        )
    }

    private fun extractFailureReason(data: JsonNode): String? {
        val failedSteps = data.path("steps").takeIf { it.isArray }?.toList().orEmpty()
            .filter { it.path("status").textValue()?.lowercase() == "failed" }
            .mapNotNull { it.path("id").textValue() ?: it.path("name").textValue() }
        val failedAttempt = data.path("attempts").takeIf { it.isArray }?.toList().orEmpty()
            .lastOrNull { it.path("status").textValue()?.lowercase() in setOf("failed", "indeterminate", "interrupted") }
        val attemptInfo = failedAttempt?.let {
            val step = it.path("stepId").textValue()
            val code = it.path("failureCode").textValue() ?: it.path("status").textValue()
            listOfNotNull(step?.let { s -> "step `$s`" }, code?.let { c -> "($c)" }).joinToString(" ")
        }
        val blockerInfo = data.path("blockers").takeIf { it.isArray }?.toList().orEmpty().firstOrNull()?.let {
            val code = it.path("code").textValue()
            val msg = it.path("message").textValue()?.take(160)
            listOfNotNull(code, msg).joinToString(": ")
        }
        return listOfNotNull(
            attemptInfo ?: failedSteps.takeIf { it.isNotEmpty() }?.let { "failed step(s): ${it.joinToString(", ")}" },
            blockerInfo,
        ).joinToString(" — ").takeIf { it.isNotBlank() }
    }

    /**
     * When a step is `failed` and no step is `running` or `waiting_human`, Factory's workflow status may still report `running` or `blocked`
     * while the workflow has actually failed on that step (e.g. `architect-design: failed`, downstream steps `blocked`/`pending`).
     */
    private fun effectiveStatus(rawStatus: String?, data: JsonNode): String? {
        val normalized = rawStatus?.lowercase()
        if (normalized in setOf("failed", "cancelled", "completed")) return normalized
        val steps = data.path("steps").takeIf { it.isArray }?.toList().orEmpty()
        if (steps.isEmpty()) return normalized
        val stepStatuses = steps.mapNotNull { it.path("status").textValue()?.lowercase() }
        val anyFailed = stepStatuses.any { it == "failed" }
        val anyActive = stepStatuses.any { it == "running" || it == "waiting_human" || it == "waiting" }
        return if (anyFailed && !anyActive) "failed" else normalized
    }

    private fun findAcrossWorkstreams(workflowId: String, excludeNamespaceId: String): WorkflowState? = try {
        val wsList = listWorkstreams().items
        wsList.asSequence()
            .filter { it.status.equals("active", ignoreCase = true) }
            .mapNotNull { it.namespaceId?.takeIf { ns -> ns.isNotBlank() && ns != excludeNamespaceId } }
            .distinct()
            .mapNotNull { ns -> runCatching { getDirect(ns, workflowId) }.getOrNull() }
            .firstOrNull { it.exists }
    } catch (e: Exception) {
        logger.debug { "[Factory] Could not search workstreams for workflow $workflowId: ${e.message}" }
        null
    }

    override fun findLatestForTicket(
        preferredNamespaceId: String,
        ticket: String,
        currentWorkflowId: String?,
        owner: String?,
    ): FactoryWorkflowMatch? = try {
        val activeNamespaces = runCatching {
            listWorkstreams().items
                .filter { it.status.equals("active", ignoreCase = true) }
                .mapNotNull { it.namespaceId?.takeIf { ns -> ns.isNotBlank() } }
        }.getOrDefault(emptyList())
        val namespaces = (listOf(preferredNamespaceId) + activeNamespaces).filter { it.isNotBlank() }.distinct()
        val matches = mutableListOf<FactoryWorkflowMatch>()
        for (ns in namespaces) {
            val listed = runCatching { listWorkflows(ns, 50).items }.getOrDefault(emptyList())
            for (wf in listed) {
                val title = wf.title.orEmpty()
                val matchesTitle = title.contains("[$ticket]", ignoreCase = true) ||
                    title.startsWith("$ticket:", ignoreCase = true) ||
                    title.startsWith("$ticket ", ignoreCase = true) ||
                    title.equals(ticket, ignoreCase = true)
                if (matchesTitle || wf.workflowId.contains(ticket, ignoreCase = true)) {
                    val detail = runCatching { getDirect(ns, wf.workflowId) }.getOrNull()
                    if (detail != null && detail.exists) {
                        matches += FactoryWorkflowMatch(
                            workflowId = wf.workflowId,
                            namespaceId = ns,
                            status = detail.status ?: wf.status,
                            pullRequestUrl = detail.pullRequestUrl,
                            pullRequestNumber = detail.pullRequestNumber,
                            failureReason = detail.failureReason,
                        )
                    }
                }
            }
        }
        matches.firstOrNull { it.pullRequestUrl != null }
            ?: matches.firstOrNull { it.workflowId != currentWorkflowId && it.status?.lowercase() !in setOf("ready", "pending", null) }
            ?: matches.firstOrNull()
    } catch (e: Exception) {
        logger.debug { "[Factory] Could not search workflows for ticket $ticket: ${e.message}" }
        null
    }

    /** The registry as the direct route reads it (the pickers of the cockpit, and the fallback of [definitions] with a namespace). */
    override fun definitions(): List<FactoryWorkflowOption> = try {
        val envelope = rest.get().uri("/api/factory/workflow-definitions").retrieve().body(JsonNode::class.java)
        optionsOf(envelope)
    } catch (e: Exception) {
        logger.warn { "[Factory] workflow definitions unreadable: ${e.message}" }
        emptyList()
    }

    /** The registry for a start: through AgentOS as [owner] in [namespaceId] when possible (`list_definitions`), else the direct route. */
    fun definitions(namespaceId: String, owner: String?): List<FactoryWorkflowOption> {
        if (viaAgentOs && namespaceId.isNotBlank()) {
            val result = appTools!!.call(namespaceId, owner, "${settings.current().factoryAuthoringIntegration}__list_definitions", emptyMap())
            if (result.success) {
                AppToolAnswers.tree(result)?.let { return optionsOf(it) }
                logger.warn { "[Factory] list_definitions through AgentOS: unreadable answer (cut by maxResponseChars?)" }
                if (mode == "agentos") return emptyList()
            } else {
                logger.warn { "[Factory] list_definitions through AgentOS failed (${AppToolAnswers.describe(result)})" }
                if (!fallsBack(result)) return emptyList()
            }
        }
        return definitions()
    }

    private fun optionsOf(envelope: JsonNode?): List<FactoryWorkflowOption> {
        val items = envelope?.let {
            listOf(it.path("data").path("items"), it.path("items"), it.path("data"), it).firstOrNull(JsonNode::isArray)
        }
        return items?.toList().orEmpty().mapNotNull(::optionOf)
            .sortedWith(compareBy<FactoryWorkflowOption> { it.workflowType }.thenComparator { a, b -> compareVersions(b.version, a.version) })
    }

    /** A start Factory (or AgentOS in its place) refused: [ambiguous] is the 409 that asks for a pinned definition version and hash. */
    private class StartRefused(message: String, val ambiguous: Boolean) : RuntimeException(message)

    /**
     * Factory accepts a bare type (`^[A-Za-z0-9][A-Za-z0-9._-]*$`), never `type@version`, and refuses a type that has several
     * versions registered (`WORKFLOW_DEFINITION_AMBIGUOUS`) unless the request pins `definitionVersion` + `definitionHash`. So a
     * `type@version` is split here and pinned from the registry; a bare type is sent as is, and only if Factory says it is
     * ambiguous is the latest registered version pinned and the request sent again (the first one created nothing).
     */
    override fun start(
        namespaceId: String,
        workflowType: String,
        title: String,
        ticket: String,
        idempotencyKey: String,
    ): WorkflowStart = start(namespaceId, workflowType, title, ticket, idempotencyKey, null)

    override fun start(
        namespaceId: String,
        workflowType: String,
        title: String,
        ticket: String,
        idempotencyKey: String,
        owner: String?,
    ): WorkflowStart = start(namespaceId, workflowType, title, ticket, idempotencyKey, owner, null)

    override fun start(
        namespaceId: String,
        workflowType: String,
        title: String,
        ticket: String,
        idempotencyKey: String,
        owner: String?,
        initialRequest: String?,
    ): WorkflowStart = try {
        val cleaned = workflowType.trim().ifEmpty { DEFAULT_WORKFLOW_TYPE }
        val type = cleaned.substringBefore('@').trim().ifEmpty { DEFAULT_WORKFLOW_TYPE }
        val version = cleaned.substringAfter('@', "").trim().takeIf { it.isNotEmpty() }
        val pinned = version?.let { wanted ->
            pinnable(namespaceId, owner, type).firstOrNull { it.version == wanted }
                ?: return WorkflowStart(null, "Factory has no workflow definition $type@$wanted (or its definitions could not be read)")
        }
        try {
            post(namespaceId, owner, type, title, ticket, idempotencyKey, pinned, initialRequest)
        } catch (e: StartRefused) {
            if (pinned != null || !e.ambiguous) throw e
            val latest = pinnable(namespaceId, owner, type).maxWithOrNull(Comparator { a, b -> compareVersions(a.version, b.version) }) ?: throw e
            post(namespaceId, owner, type, title, ticket, idempotencyKey, latest, initialRequest)
        }
    } catch (e: StartRefused) {
        WorkflowStart(null, e.message)
    } catch (e: Exception) {
        WorkflowStart(null, "Factory unreachable: ${e.message}")
    }

    /** The registered versions of [type] that carry the hash Factory needs to pin them. */
    private fun pinnable(namespaceId: String, owner: String?, type: String): List<FactoryWorkflowOption> =
        definitions(namespaceId, owner).filter { it.workflowType == type && !it.definitionHash.isNullOrBlank() }

    private fun post(
        namespaceId: String,
        owner: String?,
        type: String,
        title: String,
        ticket: String,
        idempotencyKey: String,
        pin: FactoryWorkflowOption?,
        initialRequest: String? = null,
    ): WorkflowStart {
        val body = mutableMapOf<String, Any>("workflowType" to type, "title" to title.take(200), "ticket" to ticket)
        initialRequest?.trim()?.takeIf { it.isNotEmpty() }?.let { body["initialRequest"] = it.take(INITIAL_REQUEST_MAX) }
        val hash = pin?.definitionHash
        if (pin != null && !hash.isNullOrBlank()) {
            body["definitionVersion"] = pin.version
            body["definitionHash"] = hash
        }
        val envelope = (if (viaAgentOs) postViaAgentOs(namespaceId, owner, idempotencyKey, body) else null)
            ?: postDirect(namespaceId, idempotencyKey, body)
        return envelope.workflowId()?.let { WorkflowStart(it) } ?: WorkflowStart(null, "Factory returned no workflowId")
    }

    private fun JsonNode?.workflowId(): String? = this?.path("data")?.path("workflowId")?.textValue()?.takeIf { it.isNotBlank() }

    /** `start_workflow` through AgentOS: the answer's tree, or null when AgentOS did not run it and the direct route takes over (`auto`). */
    private fun postViaAgentOs(namespaceId: String, owner: String?, idempotencyKey: String, body: Map<String, Any>): JsonNode? {
        val result = appTools!!.call(
            namespaceId, owner, "${settings.current().factoryIntegration}__start_workflow",
            mapOf("namespaceId" to namespaceId, "Idempotency-Key" to idempotencyKey, "body" to body),
        )
        if (!result.success) {
            if (fallsBack(result)) {
                logger.warn { "[Factory] start_workflow through AgentOS not possible (${AppToolAnswers.describe(result)}): direct route" }
                return null
            }
            val text = result.errorMessage ?: result.output
            throw StartRefused("Factory start_workflow through AgentOS: ${AppToolAnswers.describe(result)}", AMBIGUOUS_DEFINITION in text)
        }
        return AppToolAnswers.tree(result) ?: throw StartRefused("Factory start_workflow through AgentOS: unreadable answer: ${result.output.take(200)}", false)
    }

    private fun postDirect(namespaceId: String, idempotencyKey: String, body: Map<String, Any>): JsonNode? =
        try {
            rest.post()
                .uri("/api/factory/workstream-service/workflows?namespaceId={ns}", namespaceId)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", idempotencyKey)
                .body(body)
                .retrieve()
                .body(JsonNode::class.java)
        } catch (e: RestClientResponseException) {
            throw StartRefused(
                "Factory start_workflow ${e.statusCode.value()}: ${e.responseBodyAsString.take(300)}",
                AMBIGUOUS_DEFINITION in e.responseBodyAsString,
            )
        }

    // ---------------------------------------------------------------------------------------------
    // Read-only surveillance (FactorySupervision): the configured URL and credential, validated ids, never a URL from data.
    // ---------------------------------------------------------------------------------------------

    private fun read(what: String, uriTemplate: String, vararg vars: Any): JsonNode = try {
        rest.get().uri(uriTemplate, *vars).retrieve().body(JsonNode::class.java)
            ?: throw FactoryReadException("Factory answered nothing to $what")
    } catch (e: FactoryReadException) {
        throw e
    } catch (e: RestClientResponseException) {
        throw FactoryReadException(
            "Factory ${e.statusCode.value()} on $what: ${e.responseBodyAsString.take(200)}",
            notFound = e.statusCode.value() == 404,
        )
    } catch (e: Exception) {
        throw FactoryReadException("Factory unreachable on $what: ${e.message}")
    }

    /** A namespace or workflow id goes into a URL: only the characters Factory itself accepts, nothing a response could smuggle in. */
    private fun safeId(kind: String, value: String): String =
        value.takeIf { SAFE_ID.matches(it) } ?: throw FactoryReadException("Invalid $kind id: refused before any request")

    private fun array(node: JsonNode, what: String): List<JsonNode> {
        if (!node.isArray) throw FactoryReadException("Factory: unexpected answer to $what (no list)")
        return node.toList()
    }

    private fun instantOf(node: JsonNode): Instant? = when {
        node.isNumber -> Cursors.instant(node.decimalValue().toPlainString())
        node.isTextual -> Cursors.instant(node.asText()) ?: runCatching { OffsetDateTime.parse(node.asText()).toInstant() }.getOrNull()
        else -> null
    }

    private fun runOf(n: JsonNode): FactoryRun {
        val id = n.path("runId").textValue()?.takeIf { it.isNotBlank() } ?: throw FactoryReadException("Factory: a run of the answer has no runId")
        val status = n.path("status").textValue()?.takeIf { it.isNotBlank() } ?: throw FactoryReadException("Factory: the run $id has no status")
        val escalation = n.path("activeEscalation").takeIf { it.isObject }?.let { e ->
            val escalationId = e.path("escalationId").textValue()?.takeIf { it.isNotBlank() }
            if (escalationId == null || e.path("status").asText("waiting") == "closed") {
                null
            } else {
                FactoryEscalation(escalationId, e.path("question").asText(""), instantOf(e.path("openedAt")))
            }
        }
        return FactoryRun(
            runId = id,
            runType = n.path("runType").asText(""),
            title = n.path("title").asText(""),
            ticket = n.path("ticket").textValue(),
            status = status,
            escalation = escalation,
            fragments = n.path("fragments").mapNotNull { f ->
                f.path("fragmentId").textValue()?.takeIf { it.isNotBlank() }
                    ?.let { FactoryFragment(it, f.path("flowType").asText(""), f.path("status").asText("")) }
            },
        )
    }

    private fun workflowOf(n: JsonNode): FactoryWorkflow {
        val id = n.path("workflowId").textValue()?.takeIf { it.isNotBlank() }
            ?: throw FactoryReadException("Factory: a workflow of the answer has no workflowId")
        return FactoryWorkflow(id, n.path("workflowType").textValue(), n.path("title").textValue(), n.path("status").asText(""))
    }

    override fun listRuns(namespaceId: String, limit: Int): FactoryRead<FactoryRun> {
        val ns = safeId("namespace", namespaceId)
        val all = array(read("the list of runs", "/api/factory/runs?namespaceId={ns}", ns).path("data").path("items"), "the list of runs")
        // Unfinished runs first: what is cut off by the bound is the oldest history, never what is going on.
        val ordered = all.sortedBy { it.path("status").asText("").lowercase() in FINISHED_RUN }
        return FactoryRead(ordered.take(limit.coerceAtLeast(0)).map(::runOf), truncated = all.size > limit)
    }

    override fun getRun(namespaceId: String, runId: String): FactoryRun {
        val ns = safeId("namespace", namespaceId)
        val id = safeId("run", runId)
        return runOf(read("the run $id", "/api/factory/runs/{id}?namespaceId={ns}", id, ns).path("data"))
    }

    override fun listWorkstreams(): FactoryRead<FactoryWorkstream> {
        val root = read("the list of workstreams", "/api/factory/workstreams")
        val list = listOf(root, root.path("data"), root.path("data").path("items"), root.path("items")).firstOrNull(JsonNode::isArray)
            ?: throw FactoryReadException("Factory: unexpected answer to the list of workstreams (no list)")
        val all = list.toList()
        val items = all.take(WORKSTREAM_LIST_CAP).map { w ->
            FactoryWorkstream(
                workstreamId = (w.path("workstreamId").textValue() ?: w.path("slug").textValue())?.takeIf { it.isNotBlank() }
                    ?: throw FactoryReadException("Factory: a workstream of the answer has no workstreamId"),
                name = (w.path("name").textValue() ?: w.path("title").textValue())?.takeIf { it.isNotBlank() },
                status = w.path("status").asText(""),
                namespaceId = w.path("namespaceId").textValue()?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
        return FactoryRead(items, truncated = all.size > WORKSTREAM_LIST_CAP)
    }

    override fun listWorkflows(namespaceId: String, limit: Int): FactoryRead<FactoryWorkflow> {
        val ns = safeId("namespace", namespaceId)
        val asked = limit.coerceIn(1, WORKFLOW_LIST_CAP)
        val data = read("the list of workflows", "/api/factory/workstream-service/workflows?namespaceId={ns}&limit={limit}", ns, asked).path("data")
        val all = array(data.path("items"), "the list of workflows")
        return FactoryRead(all.take(asked).map(::workflowOf), truncated = data.path("truncated").asBoolean(false) || all.size > asked)
    }

    override fun getWorkflow(namespaceId: String, workflowId: String): FactoryWorkflowRead {
        val ns = safeId("namespace", namespaceId)
        val id = safeId("workflow", workflowId)
        val data = read("the workflow $id", "/api/factory/workstream-service/workflows/{id}?namespaceId={ns}", id, ns).path("data")
        val state = data.path("state").asText("").ifBlank { throw FactoryReadException("Factory: the workflow $id has no state") }
        return if (state == "existing") {
            FactoryWorkflowRead(state, FactoryWorkflow(id, data.path("workflowType").textValue(), data.path("title").textValue(), data.path("status").asText("")))
        } else {
            FactoryWorkflowRead(state, null)
        }
    }

    override fun attempts(namespaceId: String, workflowId: String): FactoryRead<FactoryAttempt> {
        val ns = safeId("namespace", namespaceId)
        val id = safeId("workflow", workflowId)
        val data = read("the attempts of $id", "/api/factory/workstream-service/workflows/{id}/attempts?namespaceId={ns}", id, ns).path("data")
        val items = array(data.path("items"), "the attempts of $id").map { a ->
            FactoryAttempt(
                attemptId = a.path("attemptId").textValue()?.takeIf { it.isNotBlank() } ?: throw FactoryReadException("Factory: an attempt of $id has no attemptId"),
                stepId = a.path("stepId").asText(""),
                attemptNumber = a.path("attemptNumber").asInt(0),
                status = a.path("status").asText(""),
                failureCode = a.path("failureCode").textValue()?.takeIf { it.isNotBlank() },
                waitingSince = instantOf(a.path("waitingSince")),
                agentName = a.path("agentName").textValue()?.takeIf { it.isNotBlank() },
                startedAt = instantOf(a.path("startedAt")),
                completedAt = instantOf(a.path("completedAt")),
                activeDurationMs = a.path("activeDurationMs").takeIf { it.isNumber }?.asLong(),
                waitingDurationMs = a.path("waitingDurationMs").takeIf { it.isNumber }?.asLong(),
                caseId = a.path("caseId").textValue()?.takeIf { it.isNotBlank() },
            )
        }
        return FactoryRead(items, data.path("truncated").asBoolean(false))
    }

    override fun cost(namespaceId: String, workflowId: String): FactoryRunCost {
        val ns = safeId("namespace", namespaceId)
        val id = safeId("workflow", workflowId)
        val real = read("the metrics of $id", "/api/factory/workflows/{id}/metrics?namespaceId={ns}", id, ns).path("data").path("realCost")
        if (!real.isObject) throw FactoryReadException("Factory: no realCost in the metrics of $id")
        fun long(name: String) = real.path(name).takeIf { it.isNumber }?.asLong()
        return FactoryRunCost(
            costUsd = real.path("cost").takeIf { it.isNumber }?.asDouble(),
            unknownCostCount = long("unknownCostCount"),
            inputTokens = long("inputTokens"),
            outputTokens = long("outputTokens"),
            cacheReadTokens = long("cacheReadTokens"),
        )
    }

    override fun openInteractions(namespaceId: String, workflowId: String): FactoryRead<FactoryQuestion> {
        val ns = safeId("namespace", namespaceId)
        val id = safeId("workflow", workflowId)
        val data = read("the human actions of $id", "/api/factory/workstream-service/workflows/{id}/human-actions?namespaceId={ns}", id, ns).path("data")
        val items = array(data.path("items"), "the human actions of $id").map { i ->
            FactoryQuestion(
                id = i.path("interactionId").textValue()?.takeIf { it.isNotBlank() } ?: throw FactoryReadException("Factory: a human action of $id has no interactionId"),
                kind = "interaction",
                stepId = i.path("stepId").textValue(),
                attemptId = null,
                prompt = i.path("prompt").textValue(),
            )
        }
        return FactoryRead(items, data.path("truncated").asBoolean(false))
    }

    override fun agentQuestions(namespaceId: String, workflowId: String): FactoryRead<FactoryQuestion> {
        val ns = safeId("namespace", namespaceId)
        val id = safeId("workflow", workflowId)
        val items = array(read("the questions of $id", "/api/factory/workflows/{id}/agent-questions?namespaceId={ns}", id, ns).path("data"), "the questions of $id")
            .filter { !it.path("answered").asBoolean(false) }
            .map { q ->
                FactoryQuestion(
                    id = q.path("questionEventId").textValue()?.takeIf { it.isNotBlank() } ?: throw FactoryReadException("Factory: a question of $id has no questionEventId"),
                    kind = "agent-question",
                    stepId = q.path("stepId").textValue(),
                    attemptId = q.path("attemptId").textValue(),
                    prompt = q.path("question").textValue(),
                )
            }
        return FactoryRead(items, false)
    }

    override fun blockers(namespaceId: String, workflowId: String): FactoryRead<FactoryBlocker> {
        val ns = safeId("namespace", namespaceId)
        val id = safeId("workflow", workflowId)
        val data = read("the blockers of $id", "/api/factory/workstream-service/workflows/{id}/blockers?namespaceId={ns}", id, ns).path("data")
        val items = array(data.path("items"), "the blockers of $id").map { b ->
            FactoryBlocker(b.path("code").asText(""), b.path("stepId").textValue(), b.path("message").textValue())
        }
        return FactoryRead(items, data.path("truncated").asBoolean(false))
    }

    /** The answer is a list, or `{items: [...]}`: both are read. Facts are rendered as compact JSON and cut here already. */
    override fun evidence(namespaceId: String, workflowId: String): FactoryRead<FactoryEvidence> {
        val ns = safeId("namespace", namespaceId)
        val id = safeId("workflow", workflowId)
        val data = read("the evidence of $id", "/api/factory/workflows/{id}/evidence?namespaceId={ns}", id, ns).path("data")
        val list = if (data.isArray) data else data.path("items")
        val all = array(list, "the evidence of $id")
        val items = all.take(EVIDENCE_READ_CAP).map { e ->
            FactoryEvidence(
                kind = e.path("kind").asText(""),
                stepId = e.path("stepId").textValue(),
                outcome = e.path("outcome").textValue(),
                facts = e.path("facts").takeIf { !it.isMissingNode && !it.isNull }?.toString()?.take(EVIDENCE_FACTS_CAP),
            )
        }
        return FactoryRead(items, data.path("truncated").asBoolean(false) || all.size > EVIDENCE_READ_CAP)
    }

    private fun optionOf(item: JsonNode): FactoryWorkflowOption? {
        val type = item.path("workflowType").textValue()?.takeIf { it.isNotBlank() } ?: return null
        val version = item.path("version").textValue()?.takeIf { it.isNotBlank() } ?: return null
        return FactoryWorkflowOption(
            workflowType = type,
            version = version,
            definitionHash = item.path("definitionHash").textValue()?.takeIf { it.isNotBlank() },
            title = (item.path("title").textValue() ?: item.path("definition").path("title").textValue())?.takeIf { it.isNotBlank() },
        )
    }

    companion object : KLogging() {
        const val DEFAULT_WORKFLOW_TYPE = "bug-fix"

        /** Factory's bound on a run's `initialRequest`. */
        const val INITIAL_REQUEST_MAX = 4000

        private const val AMBIGUOUS_DEFINITION = "WORKFLOW_DEFINITION_AMBIGUOUS"

        /** What AgentOS answers when it did not run the tool at all (and so nothing was started): the integration is missing, not granted, or the caller refused. */
        private val DID_NOT_RUN = setOf(AppToolAnswers.TOOL_NOT_AVAILABLE, "REFUSED", "NOT_CONFIGURED")

        /** What Factory itself caps the list of workflows at (no pagination: it says `truncated` when it cut). */
        private const val WORKFLOW_LIST_CAP = 200

        /** Workstreams read from the registry (it has no pagination either): more than this is flagged `truncated`, never silently dropped. */
        private const val WORKSTREAM_LIST_CAP = 500

        private val FINISHED_RUN = setOf("completed", "failed", "cancelled")

        /** Evidence facts kept per workflow, and per fact: the diagnosis reads a bounded excerpt, never the whole log. */
        private const val EVIDENCE_READ_CAP = 30
        private const val EVIDENCE_FACTS_CAP = 1500

        /** Factory ids (namespace, workflow, run): the pattern of its own workflow ids, which also covers a UUID. */
        private val SAFE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")

        private val PR_URL = Regex("https://github\\.com/[\\w.-]+/[\\w.-]+/pull/(\\d+)")

        /** Version order that reads numbers as numbers (1.10.0 is after 1.9.0), whatever the separator. */
        internal fun compareVersions(a: String, b: String): Int {
            val left = a.split('.', '-', '+')
            val right = b.split('.', '-', '+')
            for (i in 0 until maxOf(left.size, right.size)) {
                val x = left.getOrNull(i) ?: return -1
                val y = right.getOrNull(i) ?: return 1
                val nx = x.toLongOrNull()
                val ny = y.toLongOrNull()
                val order = if (nx != null && ny != null) nx.compareTo(ny) else x.compareTo(y)
                if (order != 0) return order
            }
            return 0
        }

        /**
         * The run's pull request: `data.pullRequest` (`{url, number}`), filled by Factory from the evidence of
         * its `open-pull-request` code step (bug-fix 1.1.0); otherwise [findPullRequest].
         */
        fun pullRequestOf(data: JsonNode): Pair<String, Int>? {
            val declared = data.path("pullRequest")
            val url = declared.path("url").textValue()
            if (!url.isNullOrBlank()) {
                val number = declared.path("number").takeIf { it.isInt }?.intValue()
                    ?: PR_URL.find(url)?.groupValues?.get(1)?.toInt()
                if (number != null) return url to number
            }
            return findPullRequest(data)
        }

        /**
         * Fallback only (runs whose PR is opened by an agent step, bug-fix 1.0.0): the last GitHub
         * pull-request URL found anywhere in the workflow document; such runs normally declare it
         * through record_pull_request.
         */
        fun findPullRequest(node: JsonNode): Pair<String, Int>? =
            PR_URL.findAll(node.toString()).lastOrNull()?.let { it.value to it.groupValues[1].toInt() }
    }
}
