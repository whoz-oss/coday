package io.whozoss.factory.casegit

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.factory.proxy.ProxyProperties
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException

/**
 * Factory as an AgentOS **app** (`POST /api/apps/tool-calls`, AgentOS `agentos.apps.registrations`):
 * deterministic steps call Coday's integrations directly instead of briefing an agent to do it.
 */
@ConfigurationProperties(prefix = "factory.apps")
data class FactoryAppProperties(
    /** Factory's key in AgentOS (`AGENTOS_APP_FACTORY_KEY` there). Blank disables the case-git code steps. */
    val agentosKey: String = "",
    /**
     * Identity header sent with each call, for an AgentOS in `auth` mode. Leave blank when Factory creates its
     * cases without one (local mode): the call must act as the user who owns the run's cases.
     */
    val actingUser: String = "",
)

data class AppToolResult(val success: Boolean, val output: String, val errorType: String? = null, val errorMessage: String? = null) {
    val reason: String get() = listOfNotNull(errorType, errorMessage ?: output.takeIf { it.isNotBlank() }).joinToString(": ").take(500)
}

/** One AgentOS app tool call, run in [caseId]'s case family when given. */
fun interface AppTools {
    fun call(namespaceId: String, caseId: String?, toolName: String, payload: Map<String, Any?>): AppToolResult
}

@Component
class AgentOsAppTools(
    builder: RestClient.Builder,
    proxyProperties: ProxyProperties,
    private val properties: FactoryAppProperties,
) : AppTools {
    private val client = builder.clone().baseUrl(proxyProperties.agentosUrl.trimEnd('/')).build()

    override fun call(namespaceId: String, caseId: String?, toolName: String, payload: Map<String, Any?>): AppToolResult {
        return try {
            val body = client.post().uri("/api/apps/tool-calls")
                .contentType(MediaType.APPLICATION_JSON)
                .header(APP_NAME_HEADER, APP_NAME)
                .apply { if (properties.agentosKey.isNotBlank()) header(APP_KEY_HEADER, properties.agentosKey) }
                .apply { if (properties.actingUser.isNotBlank()) header("X-External-User-Id", properties.actingUser) }
                .body(mapOf("namespaceId" to namespaceId, "caseId" to caseId, "toolName" to toolName, "payload" to payload))
                .retrieve()
                .body(JsonNode::class.java)
                ?: return AppToolResult(false, "", REFUSED, "AgentOS returned no body")
            AppToolResult(
                success = body.path("success").asBoolean(false),
                output = body.path("output").asText(""),
                errorType = body.path("errorType").textValue(),
                errorMessage = body.path("errorMessage").textValue(),
            )
        } catch (e: RestClientResponseException) {
            AppToolResult(false, "", REFUSED, "AgentOS ${e.statusCode.value()}: ${e.responseBodyAsString.take(300)}")
        } catch (e: Exception) {
            AppToolResult(false, "", UNREACHABLE, "AgentOS unreachable: ${e.message}")
        }
    }

    companion object {
        const val APP_KEY_HEADER = "X-AgentOS-App-Key"
        const val APP_NAME_HEADER = "X-AgentOS-App-Name"
        const val APP_NAME = "factory"
        const val NOT_CONFIGURED = "NOT_CONFIGURED"
        const val REFUSED = "REFUSED"
        const val UNREACHABLE = "UNREACHABLE"
    }
}
