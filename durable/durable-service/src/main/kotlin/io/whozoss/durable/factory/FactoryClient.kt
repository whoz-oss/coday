package io.whozoss.durable.factory

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.config.DurableProperties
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
class FactoryClient(properties: DurableProperties) : FactoryWorkflows {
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
