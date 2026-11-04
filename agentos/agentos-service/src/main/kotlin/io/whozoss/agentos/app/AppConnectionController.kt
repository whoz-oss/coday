package io.whozoss.agentos.app

import io.whozoss.agentos.user.User
import mu.KLogging
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

/**
 * The connections an app depends on, for the calling user, so the app can offer its own "Connect"
 * buttons instead of sending the user to an agent chat:
 *
 * - `GET  /api/apps/connections?namespaceId=` — one entry per integration the app's grants touch;
 * - `POST /api/apps/connections/{integration}/authorize` — starts the OAuth authorization and returns
 *   the provider URL to open in a popup. The provider redirects to the AgentOS callback page (in the
 *   user's AgentOS session), and the token is stored and refreshed like one obtained from a chat;
 * - `GET  /api/apps/connections/{integration}/tools?namespaceId=` — the granted tools of that integration
 *   with their input schemas (what an app adapts its payloads to).
 *
 * Same gates as an app tool call: a registered app, an integration it is granted, a namespace it may act
 * in, and READ on that namespace for the user.
 */
@RestController
@RequestMapping("/api/apps/connections", produces = [MediaType.APPLICATION_JSON_VALUE])
class AppConnectionController(
    private val appProperties: AppProperties,
    private val appToolCallService: AppToolCallService,
) {
    @GetMapping
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'READ')")
    fun list(
        @RequestHeader(AppToolCallController.APP_KEY_HEADER, required = false) appKey: String?,
        @AuthenticationPrincipal user: User,
        @RequestParam namespaceId: UUID,
        @RequestHeader(AppToolCallController.APP_NAME_HEADER, required = false) appName: String? = null,
    ): List<AppConnection> {
        val app = appOf(appKey, appName, namespaceId)
        return appToolCallService.connections(app, namespaceId, user)
    }

    @PostMapping("/{integration}/authorize", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#request.namespaceId, 'Namespace', 'READ')")
    suspend fun authorize(
        @RequestHeader(AppToolCallController.APP_KEY_HEADER, required = false) appKey: String?,
        @AuthenticationPrincipal user: User,
        @PathVariable integration: String,
        @RequestBody request: AuthorizeRequest,
        @RequestHeader(AppToolCallController.APP_NAME_HEADER, required = false) appName: String? = null,
    ): AuthorizationStart {
        val app = appOf(appKey, appName, request.namespaceId)
        requireIntegration(app, integration)
        return appToolCallService.authorize(request.namespaceId, user, integration)
    }

    @GetMapping("/{integration}/tools")
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'READ')")
    fun tools(
        @RequestHeader(AppToolCallController.APP_KEY_HEADER, required = false) appKey: String?,
        @AuthenticationPrincipal user: User,
        @PathVariable integration: String,
        @RequestParam namespaceId: UUID,
        @RequestHeader(AppToolCallController.APP_NAME_HEADER, required = false) appName: String? = null,
    ): List<AppToolDescription> {
        val app = appOf(appKey, appName, namespaceId)
        requireIntegration(app, integration)
        return appToolCallService.tools(app, namespaceId, user, integration)
    }

    private fun appOf(
        appKey: String?,
        appName: String?,
        namespaceId: UUID,
    ): AppProperties.Registration {
        val app =
            appProperties.resolve(appKey, appName)
                ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "Unknown or missing ${AppToolCallController.APP_KEY_HEADER}")
        if (app.namespaces.isNotEmpty() && namespaceId !in app.namespaces) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "App '${app.name}' may not act in namespace $namespaceId")
        }
        return app
    }

    private fun requireIntegration(
        app: AppProperties.Registration,
        integration: String,
    ) {
        if (integration !in app.integrations) {
            logger.warn { "[AppConnection] app=${app.name} refused integration=$integration: not granted" }
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "No tool of integration '$integration' is granted to app '${app.name}'")
        }
    }

    companion object : KLogging()
}

data class AuthorizeRequest(val namespaceId: UUID)
