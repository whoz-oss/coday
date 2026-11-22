package io.whozoss.durable.factory

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.config.DurableProperties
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

interface FactoryWorkflows {
    fun get(namespaceId: String, workflowId: String): WorkflowState

    /**
     * `start_workflow`; the same [idempotencyKey] replays the same run instead of starting a second one.
     * [workflowType] is a Factory type (`bug-fix`) or a type pinned to a version (`accessibility-ticket@1.3.0`).
     */
    fun start(namespaceId: String, workflowType: String, title: String, ticket: String, idempotencyKey: String): WorkflowStart

    /** The workflow definitions registered in Factory; empty when Factory cannot be read. */
    fun definitions(): List<FactoryWorkflowOption> = emptyList()
}

/**
 * Factory workstream HTTP API: `start_workflow` (direct executor) and `get_workflow` (reconcile on
 * each sweep), plus the registry of workflow definitions (what a watch can start).
 */
@Component
class FactoryClient(properties: DurableProperties) : FactoryWorkflows, FactorySupervision {
    private val props = properties.factory

    private val rest: RestClient by lazy {
        val builder = RestClient.builder().baseUrl(props.url.trimEnd('/'))
        if (props.bearerToken.isNotBlank()) builder.defaultHeader("Authorization", "Bearer ${props.bearerToken}")
        builder.build()
    }

    override fun get(namespaceId: String, workflowId: String): WorkflowState {
        val envelope = rest.get()
            .uri("/api/factory/workstream-service/workflows/{id}?namespaceId={ns}", workflowId, namespaceId)
            .retrieve()
            .body(JsonNode::class.java)
        val data = envelope?.path("data") ?: return WorkflowState(false, null, null, null)
        if (data.path("state").asText() != "existing") return WorkflowState(false, null, null, null)
        val pr = pullRequestOf(data)
        return WorkflowState(
            exists = true,
            status = data.path("status").textValue(),
            pullRequestUrl = pr?.first,
            pullRequestNumber = pr?.second,
        )
    }

    override fun definitions(): List<FactoryWorkflowOption> = try {
        val envelope = rest.get().uri("/api/factory/workflow-definitions").retrieve().body(JsonNode::class.java)
        val items = envelope?.let {
            listOf(it.path("data").path("items"), it.path("items"), it.path("data"), it).firstOrNull(JsonNode::isArray)
        }
        items?.toList().orEmpty().mapNotNull(::optionOf)
            .sortedWith(compareBy<FactoryWorkflowOption> { it.workflowType }.thenComparator { a, b -> compareVersions(b.version, a.version) })
    } catch (e: Exception) {
        logger.warn { "[Factory] workflow definitions unreadable: ${e.message}" }
        emptyList()
    }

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
    ): WorkflowStart = try {
        val cleaned = workflowType.trim().ifEmpty { DEFAULT_WORKFLOW_TYPE }
        val type = cleaned.substringBefore('@').trim().ifEmpty { DEFAULT_WORKFLOW_TYPE }
        val version = cleaned.substringAfter('@', "").trim().takeIf { it.isNotEmpty() }
        val pinned = version?.let { wanted ->
            pinnable(type).firstOrNull { it.version == wanted }
                ?: return WorkflowStart(null, "Factory has no workflow definition $type@$wanted (or its definitions could not be read)")
        }
        try {
            post(namespaceId, type, title, ticket, idempotencyKey, pinned)
        } catch (e: RestClientResponseException) {
            if (pinned != null || !isAmbiguous(e)) throw e
            val latest = pinnable(type).maxWithOrNull(Comparator { a, b -> compareVersions(a.version, b.version) }) ?: throw e
            post(namespaceId, type, title, ticket, idempotencyKey, latest)
        }
    } catch (e: RestClientResponseException) {
        WorkflowStart(null, "Factory start_workflow ${e.statusCode.value()}: ${e.responseBodyAsString.take(300)}")
    } catch (e: Exception) {
        WorkflowStart(null, "Factory unreachable: ${e.message}")
    }

    /** The registered versions of [type] that carry the hash Factory needs to pin them. */
    private fun pinnable(type: String): List<FactoryWorkflowOption> =
        definitions().filter { it.workflowType == type && !it.definitionHash.isNullOrBlank() }

    private fun post(
        namespaceId: String,
        type: String,
        title: String,
        ticket: String,
        idempotencyKey: String,
        pin: FactoryWorkflowOption?,
    ): WorkflowStart {
        val body = mutableMapOf<String, Any>("workflowType" to type, "title" to title.take(200), "ticket" to ticket)
        val hash = pin?.definitionHash
        if (pin != null && !hash.isNullOrBlank()) {
            body["definitionVersion"] = pin.version
            body["definitionHash"] = hash
        }
        val envelope = rest.post()
            .uri("/api/factory/workstream-service/workflows?namespaceId={ns}", namespaceId)
            .contentType(MediaType.APPLICATION_JSON)
            .header("Idempotency-Key", idempotencyKey)
            .body(body)
            .retrieve()
            .body(JsonNode::class.java)
        return envelope?.path("data")?.path("workflowId")?.textValue()?.takeIf { it.isNotBlank() }
            ?.let { WorkflowStart(it) }
            ?: WorkflowStart(null, "Factory returned no workflowId")
    }

    private fun isAmbiguous(e: RestClientResponseException): Boolean =
        e.responseBodyAsString.contains("WORKFLOW_DEFINITION_AMBIGUOUS")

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
            )
        }
        return FactoryRead(items, data.path("truncated").asBoolean(false))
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
