package io.whozoss.agentos.security.declarative

import io.whozoss.agentos.chatbridge.ChatBridgePaths
import io.whozoss.agentos.user.PersonalNamespaceProvisioner
import io.whozoss.agentos.user.UserService
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import mu.KLogging
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.UrlPathHelper

/**
 * Servlet filter that bridges the existing AgentOS identity resolution
 * ([io.whozoss.agentos.security.SecurityService] → [UserService.getCurrentUser]) to the
 * Spring Security [SecurityContextHolder].
 *
 * Runs once per request, before any `@PreAuthorize` AOP can fire, so the [SecurityContextHolder]
 * is populated with an [AgentOsAuthentication] carrying the [io.whozoss.agentos.user.User] as
 * principal and `ROLE_SUPER_ADMIN` if applicable.
 *
 * If identity resolution fails (no auth header in `auth` mode, no OS username in `local` mode,
 * etc.), the filter logs the failure and lets the chain continue without populating the context —
 * downstream `@PreAuthorize` checks will then fail closed.
 *
 * **Auto-registration disabled** by [MethodSecurityConfig.agentOsAuthFilterRegistration]; this
 * bean is only wired into the chain via `addFilterBefore(...)` to prevent double execution.
 *
 * **Thread-local hygiene** : the [SecurityContextHolder] is cleared in a `finally` block so a
 * pooled thread does not leak the previous request's authentication to the next request, even
 * when the chain throws.
 *
 * **Self-healing personal namespace** : once the user is resolved, [PersonalNamespaceProvisioner.ensureOnce]
 * re-checks that their personal namespace exists. It is a set lookup for a user already provisioned by
 * this process and never throws, so it costs nothing on a healthy instance and repairs a failed
 * provisioning on the user's next request.
 *
 * **Error dispatches** : [shouldNotFilterErrorDispatch] returns `true` so the filter does not
 * re-run on the ERROR dispatch produced by an exception (the SecurityContext from the original
 * dispatch is irrelevant by then).
 *
 * **Management endpoints** : `health` and `info` are anonymous (see [ManagementPaths]) and skip the filter. Any other
 * `/management/**` path needs a resolved user with `SUPER_ADMIN`; the others get an empty 404, so that an anonymous
 * caller learns nothing about which endpoints exist.
 */
@Component
class AgentOsAuthenticationFilter(
    private val userService: UserService,
    private val personalNamespaceProvisioner: PersonalNamespaceProvisioner? = null,
) : OncePerRequestFilter() {

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        try {
            runCatching { userService.getCurrentUser() }
                .onSuccess { user ->
                    SecurityContextHolder.getContext().authentication = AgentOsAuthentication(user)
                    personalNamespaceProvisioner?.ensureOnce(user)
                }
                .onFailure { ex ->
                    // `Companion.` prefix avoids Kotlin/Java field clash with OncePerRequestFilter.logger
                    // (Kotlin compiler bug KT-56386 — see https://youtrack.jetbrains.com/issue/KT-56386)
                    Companion.logger.debug { "[AgentOsAuthenticationFilter] No identity for ${request.requestURI}: ${ex.message}" }
                }
            if (ManagementPaths.isRestricted(decodedPath(request)) && !isSuperAdmin()) {
                response.status = HttpServletResponse.SC_NOT_FOUND
                return
            }
            chain.doFilter(request, response)
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    override fun shouldNotFilterErrorDispatch(): Boolean = true

    /**
     * Skip identity resolution for the anonymous management endpoints (`health`, `info`, see [ManagementPaths]).
     * These are infrastructure probes that do not carry an
     * [io.whozoss.agentos.security.AuthSecurityService.X_EXTERNAL_USER_ID_HEADER]
     * header and do not need a Spring Security principal. The other management paths are not skipped: they need a super-admin.
     *
     * Also skip the chat bridge endpoint ([ChatBridgePaths]): it authenticates the bridge itself and carries no user, and
     * resolving one there would auto-create it from an `X-External-User-Id` header (or the OS user) before the bridge is
     * checked. The path is the decoded one, as Spring MVC maps it: the raw `requestURI` stays percent-encoded, so
     * `/api/integrations/%63hat-bridge/events` would miss the exemption yet still reach the controller.
     */
    override fun shouldNotFilter(request: HttpServletRequest): Boolean {
        val path = decodedPath(request)
        return ManagementPaths.isAnonymous(path) ||
            path == ChatBridgePaths.BASE_PATH ||
            path.startsWith(ChatBridgePaths.BASE_PATH_PREFIX)
    }

    private fun decodedPath(request: HttpServletRequest): String = UrlPathHelper.defaultInstance.getPathWithinApplication(request)

    private fun isSuperAdmin(): Boolean =
        SecurityContextHolder.getContext().authentication?.authorities?.any { it.authority == SUPER_ADMIN_AUTHORITY } == true

    companion object : KLogging() {
        private const val SUPER_ADMIN_AUTHORITY = "ROLE_SUPER_ADMIN"
    }
}
