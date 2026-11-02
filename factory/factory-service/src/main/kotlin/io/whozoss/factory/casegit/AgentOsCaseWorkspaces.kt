package io.whozoss.factory.casegit

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.factory.proxy.ProxyProperties
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException

/** What AgentOS says about a case family's Git workspace (`GET /api/apps/case-workspaces/{caseId}`). */
sealed interface CaseWorkspaceLookup {
    /** Factory has no AgentOS app key: the lookup is off and nothing changes for the run. */
    data object NotConfigured : CaseWorkspaceLookup

    /** AgentOS refused or could not be reached: the worktree is unknown, never guessed. */
    data class Unavailable(val reason: String) : CaseWorkspaceLookup

    /**
     * @param status AgentOS `CaseResourceStatus` (REQUESTED, PREPARING, READY, FAILED, DELETING, REMOVED), null when not equipped.
     * @param repositoryPath the worktree on disk, only while READY.
     */
    data class Found(
        val equipped: Boolean,
        val status: String? = null,
        val repositoryPath: String? = null,
        val rootCaseId: String? = null,
        val failureReason: String? = null,
    ) : CaseWorkspaceLookup
}

fun interface CaseWorkspaces {
    fun lookup(caseId: String): CaseWorkspaceLookup
}

/** Same app identity as [AgentOsAppTools]: the `factory` registration needs `caseWorkspaces: true`. */
@Component
class AgentOsCaseWorkspaces(
    builder: RestClient.Builder,
    proxyProperties: ProxyProperties,
    private val properties: FactoryAppProperties,
) : CaseWorkspaces {
    private val client = builder.clone().baseUrl(proxyProperties.agentosUrl.trimEnd('/')).build()

    override fun lookup(caseId: String): CaseWorkspaceLookup {
        return try {
            val body = client.get().uri("/api/apps/case-workspaces/{caseId}", caseId)
                .header(AgentOsAppTools.APP_NAME_HEADER, AgentOsAppTools.APP_NAME)
                .apply { if (properties.agentosKey.isNotBlank()) header(AgentOsAppTools.APP_KEY_HEADER, properties.agentosKey) }
                .apply { if (properties.actingUser.isNotBlank()) header("X-External-User-Id", properties.actingUser) }
                .retrieve()
                .body(JsonNode::class.java)
                ?: return CaseWorkspaceLookup.Unavailable("AgentOS returned no body")
            CaseWorkspaceLookup.Found(
                equipped = body.path("equipped").asBoolean(false),
                status = body.path("status").textValue(),
                repositoryPath = body.path("repositoryPath").textValue()?.takeIf { it.isNotBlank() },
                rootCaseId = body.path("rootCaseId").textValue(),
                failureReason = body.path("failureReason").textValue(),
            )
        } catch (e: RestClientResponseException) {
            CaseWorkspaceLookup.Unavailable("AgentOS ${e.statusCode.value()}: ${e.responseBodyAsString.take(300)}")
        } catch (e: Exception) {
            CaseWorkspaceLookup.Unavailable("AgentOS unreachable: ${e.message}")
        }
    }
}
