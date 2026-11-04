package io.whozoss.durable.agentos

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.config.DurableProperties
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException

/** The outcome of one AgentOS app tool call; [errorType] is AgentOS's (AUTHORIZATION_REQUIRED, …) or ours. */
data class AppToolResult(
    val success: Boolean,
    val output: String,
    val structuredOutput: JsonNode? = null,
    val errorType: String? = null,
    val errorMessage: String? = null,
) {
    /** Everything the tool returned, as one text to search (structured output first). */
    val text: String get() = listOfNotNull(structuredOutput?.toString(), output).joinToString("\n")
}

/** Integration tools called by coday-durable itself, without an agent run (`POST /api/apps/tool-calls`). */
interface AppTools {
    fun call(namespaceId: String, owner: String?, toolName: String, payload: Map<String, Any?>): AppToolResult
}

/**
 * The AgentOS connections coday-durable depends on (Atlassian, Datadog), for the cockpit's Connect
 * buttons: AgentOS stores and refreshes the tokens, coday-durable only relays. Answers are AgentOS's JSON.
 */
interface AppConnections {
    fun list(namespaceId: String, owner: String?): JsonNode

    fun authorize(namespaceId: String, owner: String?, integration: String): JsonNode

    /** Tool names, descriptions and input schemas of [integration] granted to coday-durable. */
    fun tools(namespaceId: String, owner: String?, integration: String): JsonNode
}

/**
 * AgentOS app tool calls. The call runs for the watch's owner (same identity header as the scheduled
 * prompt), with that user's integrations and stored credentials, and only for the tools AgentOS grants
 * the coday-durable app.
 */
@Component
class AgentOsAppTools(properties: DurableProperties) : AppTools, AppConnections {
    private val props = properties.agentos

    private val rest: RestClient by lazy {
        val builder = RestClient.builder().baseUrl(props.url.trimEnd('/'))
        if (props.bearerToken.isNotBlank()) builder.defaultHeader("Authorization", "Bearer ${props.bearerToken}")
        builder.build()
    }

    override fun call(namespaceId: String, owner: String?, toolName: String, payload: Map<String, Any?>): AppToolResult {
        return try {
            val body = rest.post().uri("/api/apps/tool-calls")
                .contentType(MediaType.APPLICATION_JSON)
                .header(APP_NAME_HEADER, APP_NAME)
                .apply { if (props.appKey.isNotBlank()) header(APP_KEY_HEADER, props.appKey) }
                .apply { if (!owner.isNullOrBlank()) header(props.userHeader, owner) }
                .body(mapOf("namespaceId" to namespaceId, "toolName" to toolName, "payload" to payload))
                .retrieve()
                .body(JsonNode::class.java)
                ?: return AppToolResult(false, "", errorType = REFUSED, errorMessage = "AgentOS returned no body")
            AppToolResult(
                success = body.path("success").asBoolean(false),
                output = body.path("output").asText(""),
                structuredOutput = body.get("structuredOutput")?.takeUnless { it.isNull },
                errorType = body.path("errorType").textValue(),
                errorMessage = body.path("errorMessage").textValue(),
            )
        } catch (e: RestClientResponseException) {
            AppToolResult(false, "", errorType = REFUSED, errorMessage = "AgentOS ${e.statusCode.value()}: ${e.responseBodyAsString.take(300)}")
        } catch (e: Exception) {
            AppToolResult(false, "", errorType = UNREACHABLE, errorMessage = "AgentOS unreachable: ${e.message}")
        }
    }

    override fun list(namespaceId: String, owner: String?): JsonNode =
        relay(owner) { get().uri("/api/apps/connections?namespaceId={ns}", namespaceId) }

    override fun authorize(namespaceId: String, owner: String?, integration: String): JsonNode =
        relay(owner) {
            post().uri("/api/apps/connections/{integration}/authorize", integration)
                .contentType(MediaType.APPLICATION_JSON)
                .body(mapOf("namespaceId" to namespaceId))
        }

    override fun tools(namespaceId: String, owner: String?, integration: String): JsonNode =
        relay(owner) { get().uri("/api/apps/connections/{integration}/tools?namespaceId={ns}", integration, namespaceId) }

    /** AgentOS refusals come back as [AgentOsRefusal] with its status and message, for the cockpit to show. */
    private fun relay(owner: String?, request: RestClient.() -> RestClient.RequestHeadersSpec<*>): JsonNode =
        try {
            rest.request()
                .header(APP_NAME_HEADER, APP_NAME)
                .apply { if (props.appKey.isNotBlank()) header(APP_KEY_HEADER, props.appKey) }
                .apply { if (!owner.isNullOrBlank()) header(props.userHeader, owner) }
                .retrieve()
                .body(JsonNode::class.java)
                ?: throw AgentOsRefusal(502, "AgentOS returned no body")
        } catch (e: RestClientResponseException) {
            throw AgentOsRefusal(e.statusCode.value(), "AgentOS ${e.statusCode.value()}: ${e.responseBodyAsString.take(300)}")
        } catch (e: AgentOsRefusal) {
            throw e
        } catch (e: Exception) {
            throw AgentOsRefusal(502, "AgentOS unreachable at ${props.url}: ${e.message}")
        }

    companion object {
        const val APP_KEY_HEADER = "X-AgentOS-App-Key"
        const val APP_NAME_HEADER = "X-AgentOS-App-Name"
        const val APP_NAME = "coday-durable"
        const val NOT_CONFIGURED = "NOT_CONFIGURED"
        const val REFUSED = "REFUSED"
        const val UNREACHABLE = "UNREACHABLE"
    }
}

class AgentOsRefusal(val status: Int, message: String) : RuntimeException(message)
