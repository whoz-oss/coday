package io.whozoss.durable.factory

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.config.DurableProperties
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

/** What coday-durable needs to know about a Factory workflow it did not start itself. */
data class WorkflowState(
    val exists: Boolean,
    /** Factory projection status: pending, running, waiting_human, blocked, completed, failed, cancelled… */
    val status: String?,
    val pullRequestUrl: String?,
    val pullRequestNumber: Int?,
)

interface FactoryWorkflows {
    fun get(namespaceId: String, workflowId: String): WorkflowState
}

/**
 * Read-only Factory access (`get_workflow` of the workstream HTTP API). The workflow is started by
 * the agent through FACTORY_WORKSTREAM; coday-durable only reconciles its state on each sweep.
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
        val pr = findPullRequest(data)
        return WorkflowState(
            exists = true,
            status = data.path("status").textValue(),
            pullRequestUrl = pr?.first,
            pullRequestNumber = pr?.second,
        )
    }

    companion object {
        private val PR_URL = Regex("https://github\\.com/[\\w.-]+/[\\w.-]+/pull/(\\d+)")

        /**
         * Fallback only: get_workflow carries attempt ids, not their results, so the PR is normally
         * declared by the bug-fix workflow's PR step through record_pull_request. Takes the last GitHub
         * pull-request URL found anywhere in the workflow document.
         */
        fun findPullRequest(node: JsonNode): Pair<String, Int>? =
            PR_URL.findAll(node.toString()).lastOrNull()?.let { it.value to it.groupValues[1].toInt() }
    }
}
