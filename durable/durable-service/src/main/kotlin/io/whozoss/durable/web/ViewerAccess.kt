package io.whozoss.durable.web

import io.whozoss.durable.config.DurableProperties
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.filter.OncePerRequestFilter

/** Who may do what in the cockpit: an OPERATOR has the whole cockpit, a VIEWER only the Activity page. */
enum class CockpitRole { OPERATOR, VIEWER }

/** The read-only viewers of `durable.security.viewers`. */
@Component
class ViewerAccess(properties: DurableProperties) {
    private val viewers = properties.security.viewers.split(',', ';', '\n').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

    fun roleOf(request: HttpServletRequest): CockpitRole =
        if (request.callerIdentity()?.trim()?.lowercase() in viewers) CockpitRole.VIEWER else CockpitRole.OPERATOR

    companion object {
        /** Letters, digits, `/`, `.`, `_`, `-`: no `%`, so no encoded traversal; `..` is refused separately. */
        private val ACTIVITY_ROUTE = Regex("^/api/durable/activity(/[A-Za-z0-9._-]+)*$")

        /** The only API calls a viewer may make: reads of the activity figures and of its own role. */
        fun allowedForViewer(method: String, requestUri: String): Boolean =
            method == "GET" && ".." !in requestUri &&
                (requestUri == "/api/durable/me" || ACTIVITY_ROUTE.matches(requestUri))
    }
}

/**
 * Keeps a viewer to the activity reads: any other `/api/` call (a watch, a sweep, the supervisor, the settings, sending the digest) is refused
 * with 403, whatever the route. Independent of [ApiTokenFilter] (both must let a call through); the static cockpit files are not under `/api/` and stay served (the cockpit itself
 * shows a viewer the Activity page only). The identity is the one the authenticating proxy sets, like the watch owner: reached without that
 * proxy, the service trusts whoever holds `DURABLE_API_TOKEN`.
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 10)
class ViewerFilter(private val access: ViewerAccess) : OncePerRequestFilter() {
    override fun shouldNotFilter(request: HttpServletRequest): Boolean = !request.requestURI.startsWith("/api/")

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (access.roleOf(request) == CockpitRole.VIEWER && !ViewerAccess.allowedForViewer(request.method, request.requestURI)) {
            response.status = HttpStatus.FORBIDDEN.value()
            response.contentType = "application/json"
            response.writer.write("""{"error":"FORBIDDEN","message":"read-only access: only the activity figures can be read"}""")
            return
        }
        chain.doFilter(request, response)
    }
}

/** The caller's identity and role, so the cockpit shows a viewer the Activity page only. */
@RestController
class MeController(private val access: ViewerAccess) {
    @GetMapping("/api/durable/me")
    fun me(request: HttpServletRequest): Map<String, Any?> =
        mapOf("identity" to request.callerIdentity(), "role" to access.roleOf(request).name)
}
