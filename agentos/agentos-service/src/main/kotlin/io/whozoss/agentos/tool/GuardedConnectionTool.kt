package io.whozoss.agentos.tool

import io.whozoss.agentos.audit.AuditLog
import io.whozoss.agentos.auth.ConnectionPolicyRegistry
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * Captures the host binding even when a direct invocation builds a fresh caller context, and writes the audit
 * event of every call that goes through the governed connection (see [AuditLog]).
 *
 * [details] adds what only the resolver knows about the connection (the Auth Setting and policy IDs).
 */
internal class GuardedConnectionTool<T>(
    private val delegate: StandardTool<T>,
    private val bound: ToolContext,
    private val integrationName: String? = null,
    private val integrationType: String? = null,
    private val details: () -> Map<String, String?> = { emptyMap() },
) : StandardTool<T> by delegate {
    private fun checked(context: ToolContext): ToolContext {
        check(context.namespaceId == bound.namespaceId && context.userId == bound.userId) { ConnectionPolicyRegistry.DENIED }
        bound.connectionCapability!!.requireActive()
        return context.copy(credentialProvider = bound.credentialProvider, authSettingName = bound.authSettingName,
            connectionCapability = bound.connectionCapability)
    }
    override suspend fun execute(input: T?, context: ToolContext): ToolExecutionResult =
        guarded(context, objectIdsOf(input)) { delegate.execute(input, checked(context)) }
    override suspend fun executeWithJson(json: String?, context: ToolContext): ToolExecutionResult =
        guarded(context, objectIdsOf(json)) { delegate.executeWithJson(json, checked(context)) }
    override suspend fun enrich(phaseIndex: Int, phaseParametersJson: String, context: ToolContext): io.whozoss.agentos.sdk.tool.EnrichmentResult =
        delegate.enrich(phaseIndex, phaseParametersJson, checked(context))

    private suspend fun guarded(context: ToolContext, objectIds: String?, call: suspend () -> ToolExecutionResult): ToolExecutionResult {
        val result = try {
            call()
        } catch (e: IllegalStateException) {
            if (e.message?.startsWith(ConnectionPolicyRegistry.DENIED) != true) {
                audit(context, objectIds, "ERROR")
                throw e
            }
            ToolExecutionResult(output = ConnectionPolicyRegistry.DENIED, success = false,
                errorType = ConnectionPolicyRegistry.DENIED, errorMessage = ConnectionPolicyRegistry.DENIED)
        } catch (e: Exception) {
            audit(context, objectIds, "ERROR")
            throw e
        }
        audit(context, objectIds, if (result.success) "SUCCESS" else result.errorType ?: "FAILURE", writeFactsOf(result))
        return result
    }

    private fun audit(context: ToolContext, objectIds: String?, outcome: String, facts: Map<String, String?> = emptyMap()) {
        val extra = runCatching { details() }.getOrDefault(emptyMap())
        AuditLog.record("connection.tool.call", outcome, mapOf(
            "namespaceId" to bound.namespaceId, "userId" to bound.userId, "caseId" to (context.caseId ?: bound.caseId),
            "agentName" to bound.agentName, "integrationName" to integrationName, "integrationType" to integrationType,
            "toolName" to delegate.name, "authSettingName" to bound.authSettingName, "objectIds" to objectIds,
        ) + extra + facts)
    }

    /**
     * The facts a write tool reports about what it created or changed, read from its result metadata by an allowlist of
     * keys: the ID of the created or updated object, the drive it went to, the domains (never the addresses) it reached,
     * the domain of the connected account.
     * Any other metadata key is ignored, and only textual values are kept, so a plugin cannot inject other fields.
     */
    private fun writeFactsOf(result: ToolExecutionResult): Map<String, String?> =
        if (!result.success) emptyMap() else WRITE_FACT_KEYS.mapNotNull { key -> (result.metadata[key] as? String)?.let { key to it } }.toMap()

    /**
     * Only the arguments that name an object (`fileId`, `calendarId`, `eventId`, `messageId`: a key ending with
     * `Id` and holding text). A free-text argument such as a search query is never recorded.
     */
    private fun objectIdsOf(input: Any?): String? = runCatching {
        val node = when (input) {
            null -> null
            is String -> mapper.readTree(input)
            is JsonNode -> input
            else -> mapper.valueToTree<JsonNode>(input)
        }
        node?.properties()?.filter { (key, value) -> key.endsWith("Id") && value.isString }
            ?.joinToString(",") { "${it.key}=${it.value.stringValue()}" }?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private companion object {
        val mapper: JsonMapper = JsonMapper.builder().build()
        val WRITE_FACT_KEYS = listOf("createdId", "updatedId", "driveId", "recipientDomains", "connectedAccountDomain")
    }
}
