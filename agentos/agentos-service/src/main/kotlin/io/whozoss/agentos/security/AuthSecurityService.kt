package io.whozoss.agentos.security

import mu.KLogging
import org.springframework.http.HttpStatus
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.server.ResponseStatusException
import java.security.MessageDigest

/**
 * Auth-mode implementation of [SecurityService].
 *
 * Identity headers are trusted only from a gateway that proves itself with the shared
 * [SecurityConfigProperties.gatewayToken] in [GATEWAY_TOKEN_HEADER] (constant-time comparison). Without
 * it, every identity header is ignored and the request is answered 401: a client reaching AgentOS
 * directly cannot pick its identity.
 *
 * With the token, the identity is, in order:
 * 1. [X_EXTERNAL_USER_ID_HEADER], set by the gateway (Coday Express) after authentication.
 * 2. [X_FORWARDED_EMAIL_HEADER], set by an authenticating proxy in front of the gateway.
 *
 * Never read: `Cf-Access-Jwt-Assertion` and `Authorization` bearers, whose payloads are not verified
 * here (Coday Express verifies Cloudflare Access and forwards the result in [X_EXTERNAL_USER_ID_HEADER]).
 *
 * When [SecurityConfigProperties.allowedEmailDomains] is set, an identity outside them is answered 403.
 */
class AuthSecurityService(
    private val props: SecurityConfigProperties,
) : SecurityService {
    private val expectedToken = props.gatewayToken.toByteArray(Charsets.UTF_8)
    private val allowedDomains = props.allowedEmailDomains.map { it.trim().trimStart('@').lowercase() }.filter { it.isNotEmpty() }

    override fun resolveCurrentIdentity(): String {
        val request = (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request

        if (!isTrustedGateway(request.getHeader(GATEWAY_TOKEN_HEADER))) {
            logger.debug { "[Security/auth] Request without a valid $GATEWAY_TOKEN_HEADER: identity headers ignored" }
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.")
        }

        val identity =
            request.getHeader(X_EXTERNAL_USER_ID_HEADER)?.trim()?.takeIf { it.isNotEmpty() }
                ?: request.getHeader(X_FORWARDED_EMAIL_HEADER)?.trim()?.takeIf { it.isNotEmpty() }
                ?: run {
                    logger.warn { "[Security/auth] No identity header found — returning 401" }
                    throw ResponseStatusException(
                        HttpStatus.UNAUTHORIZED,
                        "No identity header found. Expected '$X_EXTERNAL_USER_ID_HEADER' or '$X_FORWARDED_EMAIL_HEADER'.",
                    )
                }

        if (allowedDomains.isNotEmpty() && !isAllowedDomain(identity)) {
            logger.warn { "[Security/auth] Identity outside the allowed email domains — returning 403" }
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "This identity is not allowed on this instance.")
        }
        return identity
    }

    /** Off unless [SecurityConfigProperties.autoProvisionUsers]: users are provisioned by an administrator. */
    override fun autoProvisionsUsers(): Boolean = props.autoProvisionUsers

    /** Never: an administrator is set by the bootstrap (`agentos.bootstrap.admin-external-id`), not by who calls first. */
    override fun promotesFirstUser(): Boolean = false

    private fun isTrustedGateway(token: String?): Boolean =
        expectedToken.isNotEmpty() && token != null && MessageDigest.isEqual(token.toByteArray(Charsets.UTF_8), expectedToken)

    private fun isAllowedDomain(identity: String): Boolean {
        val at = identity.lastIndexOf('@')
        return at > 0 && identity.substring(at + 1).lowercase() in allowedDomains
    }

    companion object : KLogging() {
        const val X_EXTERNAL_USER_ID_HEADER = "X-External-User-Id"
        const val X_FORWARDED_EMAIL_HEADER = "x-forwarded-email"
        const val GATEWAY_TOKEN_HEADER = "X-Gateway-Token"
    }
}
