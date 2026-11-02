package io.whozoss.agentos.app

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.agentos.user.User
import mu.KLogging
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

/**
 * `POST /api/apps/tool-calls` — an app calls one integration tool without an agent.
 *
 * Three gates, all required:
 * 1. the app key ([APP_KEY_HEADER]) matches a registration of [AppProperties] (401 otherwise);
 * 2. the tool is listed in that registration, and the namespace is allowed by it (403 otherwise);
 * 3. the authenticated caller — the user the app acts for, resolved like any other request — can read
 *    the namespace, the same right that lets them run an agent there, and the case when one is given
 *    (403 otherwise).
 *
 * The tool's own outcome comes back as 200 with `success` / `errorType` (including
 * [AppToolCallService.AUTHORIZATION_REQUIRED] and [AppToolCallService.TOOL_NOT_AVAILABLE]), so the app
 * can tell "the call was refused" from "the call ran and the tool said no".
 */
@RestController
@RequestMapping("/api/apps", produces = [MediaType.APPLICATION_JSON_VALUE])
class AppToolCallController(
    private val appProperties: AppProperties,
    private val appToolCallService: AppToolCallService,
    private val objectMapper: ObjectMapper,
) {
    @PostMapping("/tool-calls", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize(
        "hasPermission(#request.namespaceId, 'Namespace', 'READ') and " +
            "(#request.caseId == null or hasPermission(#request.caseId, 'Case', 'READ'))",
    )
    suspend fun call(
        @RequestHeader(APP_KEY_HEADER, required = false) appKey: String?,
        @AuthenticationPrincipal user: User,
        @RequestBody request: AppToolCallRequest,
        @RequestHeader(APP_NAME_HEADER, required = false) appName: String? = null,
    ): AppToolCallResponse {
        val app =
            appProperties.resolve(appKey, appName)
                ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "Unknown or missing $APP_KEY_HEADER")
        if (request.toolName !in app.tools) {
            logger.warn { "[AppToolCall] app=${app.name} refused tool=${request.toolName}: not granted" }
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Tool '${request.toolName}' is not granted to app '${app.name}'")
        }
        if (app.namespaces.isNotEmpty() && request.namespaceId !in app.namespaces) {
            logger.warn { "[AppToolCall] app=${app.name} refused namespace=${request.namespaceId}: not allowed" }
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "App '${app.name}' may not act in namespace ${request.namespaceId}")
        }
        val payload = request.payload?.takeUnless { it.isNull }?.let { objectMapper.writeValueAsString(it) }
        val result = appToolCallService.call(app.name, request.namespaceId, user, request.toolName, payload, request.caseId)
        return AppToolCallResponse(
            app = app.name,
            toolName = request.toolName,
            success = result.success,
            output = result.output,
            structuredOutput = result.structuredOutput,
            errorType = result.errorType,
            errorMessage = result.errorMessage,
        )
    }

    companion object : KLogging() {
        const val APP_KEY_HEADER = "X-AgentOS-App-Key"

        /** App name, enough on its own when `agentos.apps.require-key` is false. */
        const val APP_NAME_HEADER = "X-AgentOS-App-Name"
    }
}

/**
 * @param namespaceId Namespace whose integrations (and the user's overlay on them) are used.
 * @param toolName Exact tool name, `INTEGRATION__tool` (e.g. `ATLASSIAN__createJiraIssue`).
 * @param payload The tool's input as a JSON object (not a string), validated by the tool itself.
 * @param caseId Optional case the call runs in (the caller must be able to read it): integrations are
 *   adjusted as for an agent run of that case, e.g. `GIT` tools work in the case family's worktree.
 */
data class AppToolCallRequest(
    val namespaceId: UUID,
    val toolName: String,
    val payload: JsonNode? = null,
    val caseId: UUID? = null,
)

data class AppToolCallResponse(
    val app: String,
    val toolName: String,
    val success: Boolean,
    val output: String,
    val structuredOutput: JsonNode? = null,
    val errorType: String? = null,
    val errorMessage: String? = null,
)
