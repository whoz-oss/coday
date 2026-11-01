package io.whozoss.durable.factory

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.config.DurableProperties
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

interface FactoryWorkflows {
    fun get(namespaceId: String, workflowId: String): WorkflowState

    /** `start_workflow`; the same [idempotencyKey] replays the same run instead of starting a second one. */
    fun start(namespaceId: String, workflowType: String, title: String, ticket: String, idempotencyKey: String): WorkflowStart
}

/**
 * Factory workstream HTTP API: `start_workflow` (direct executor) and `get_workflow` (reconcile on
 * each sweep).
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

    override fun start(
        namespaceId: String,
        workflowType: String,
        title: String,
        ticket: String,
        idempotencyKey: String,
    ): WorkflowStart = try {
        val envelope = rest.post()
            .uri("/api/factory/workstream-service/workflows?namespaceId={ns}", namespaceId)
            .contentType(MediaType.APPLICATION_JSON)
            .header("Idempotency-Key", idempotencyKey)
            .body(mapOf("workflowType" to workflowType, "title" to title.take(200), "ticket" to ticket))
            .retrieve()
            .body(JsonNode::class.java)
        envelope?.path("data")?.path("workflowId")?.textValue()?.takeIf { it.isNotBlank() }
            ?.let { WorkflowStart(it) }
            ?: WorkflowStart(null, "Factory returned no workflowId")
    } catch (e: RestClientResponseException) {
        WorkflowStart(null, "Factory start_workflow ${e.statusCode.value()}: ${e.responseBodyAsString.take(300)}")
    } catch (e: Exception) {
        WorkflowStart(null, "Factory unreachable: ${e.message}")
    }

    companion object {
        private val PR_URL = Regex("https://github\\.com/[\\w.-]+/[\\w.-]+/pull/(\\d+)")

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
