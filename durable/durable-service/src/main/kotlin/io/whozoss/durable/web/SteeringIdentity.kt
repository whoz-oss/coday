package io.whozoss.durable.web

import io.whozoss.durable.config.LocalSteering
import io.whozoss.durable.pipeline.ForbiddenException
import jakarta.servlet.http.HttpServletRequest
import org.springframework.stereotype.Component
import java.net.InetAddress

/**
 * Who calls a steering route: the single place that turns a request into an owner.
 *
 *  - Default (secure) mode: the owner of the `Authorization: Bearer` personal credential ([AgentCredentials]), refused with
 *    401 when absent, unknown or unconfigured. Unchanged.
 *  - Explicit local dev mode ([LocalSteering]): no token, the owner is the fixed one of the server configuration, and the
 *    request must pass [requireLocalCaller], otherwise 403 (fail closed). An `Authorization` header is ignored there.
 *
 * What [requireLocalCaller] proves and what it does not. It checks facts of the connection and of the request, never a
 * claim: the peer address of the socket is loopback, the Host is a loopback name (DNS rebinding), the raw path is a strict
 * steering route (no dot segment, no encoding: the servlet container would normalise those onto another route), and no
 * header of a proxy, an identity-setting proxy or a browser is present. It does NOT prove that the client is on this machine
 * when something on this machine relays remote traffic and hides it (a reverse proxy, an SSH tunnel, a port forward that
 * connects from 127.0.0.1 without any forwarding header): that peer address is loopback by construction. Coday's own web
 * server is such a relay for the cockpit routes (it connects from loopback, rewrites Host with changeOrigin and adds no
 * forwarding header): it must therefore never carry a steering route. `durable-proxy.ts` answers 404 on them (decoded and
 * normalised path, so an encoded form is not forwarded either), and the strict raw-path check above is the second line if a
 * variant ever slipped through. Nothing here can rule out another relay. This is why the mode is off by default, refused on
 * a non-loopback bind, and why loopback does NOT mean 'not reachable from the LAN' when a proxy sits in front.
 */
@Component
class SteeringIdentity(
    private val credentials: AgentCredentials,
    private val local: LocalSteering,
) {
    fun owner(request: HttpServletRequest): String {
        if (!local.enabled) return credentials.require(request.getHeader("Authorization"))
        requireLocalCaller(request)
        return checkNotNull(local.owner) { "local steering is enabled without an owner" }
    }

    private fun requireLocalCaller(request: HttpServletRequest) {
        refuse(!isLoopbackPeer(request.remoteAddr)) { "the caller is not on this machine" }
        refuse(!LocalSteering.isLoopbackHost(request.serverName.orEmpty())) { "the request is not addressed to a loopback host" }
        refuse(!ApiTokenFilter.isSteeringRoute(request.requestURI.orEmpty())) { "the path is not a plain steering route" }
        val marker = BLOCKED_HEADERS.firstOrNull { request.getHeader(it) != null }
        refuse(marker != null) { "the request carries a proxy or browser header ($marker)" }
    }

    private inline fun refuse(condition: Boolean, why: () -> String) {
        if (condition) {
            throw ForbiddenException(
                "Local steering only answers plain loopback calls from this machine (${why()}). " +
                    "Use the personal credential mode (DURABLE_AGENT_CREDENTIALS) for anything else.",
            )
        }
    }

    private fun isLoopbackPeer(remoteAddr: String?): Boolean =
        !remoteAddr.isNullOrBlank() && LITERAL_IP.matches(remoteAddr) && runCatching { InetAddress.getByName(remoteAddr).isLoopbackAddress }.getOrDefault(false)

    private companion object {
        /** A socket peer is always a literal address: never resolve a name here. */
        val LITERAL_IP = Regex("^[0-9a-fA-F:.]+(%[A-Za-z0-9._-]+)?$")

        /**
         * Set by reverse proxies and identity-setting proxies (so the request did not come straight from a local client), and by
         * browsers (a web page must not be able to drive these routes: CSRF, DNS rebinding). AgentOS's HTTP client sends none.
         */
        val BLOCKED_HEADERS = listOf(
            "X-Forwarded-For", "X-Forwarded-Host", "X-Forwarded-Proto", "X-Forwarded-Port", "X-Forwarded-Email", "Forwarded",
            "X-Real-IP", "Via", "Cf-Access-Jwt-Assertion", "X-External-User-Id",
            "Origin", "Sec-Fetch-Site",
        )
    }
}
