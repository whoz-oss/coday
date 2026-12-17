package io.whozoss.factory.web.security

import io.whozoss.factory.web.TokenVerifier
import jakarta.servlet.http.HttpServletRequest
import java.security.MessageDigest

/**
 * `auth` security mode: identity comes from the request, first match wins.
 *
 *  1. `Authorization: Bearer <jwt>` accepted by the [TokenVerifier] (signature-verified
 *     Factory HS256 token, `principalId` then `sub`). Keeps HTTP_API worker tokens and
 *     `mintToken` working.
 *  2. Only when the request carries the shared [gatewayToken] in [GATEWAY_TOKEN_HEADER]
 *     (a trusted gateway, Coday Express): [X_EXTERNAL_USER_ID_HEADER], then
 *     [X_FORWARDED_EMAIL_HEADER].
 *  3. otherwise [IdentityResult.Unauthenticated].
 *
 * Step 2 mirrors `io.whozoss.agentos.security.AuthSecurityService` of `agentos-service`
 * (the builds are separate: this is a copy, keep both in sync). Without a configured
 * [gatewayToken], identity headers are never read: only Factory JWTs authenticate.
 *
 * Never read: `Cf-Access-Jwt-Assertion` and the claims of a bearer the [TokenVerifier]
 * refused, whose payloads anyone can write.
 */
class AuthIdentityResolver(
    private val tokenVerifier: TokenVerifier,
    gatewayToken: String = "",
) : IdentityResolver {

    private val expectedGatewayToken = gatewayToken.toByteArray(Charsets.UTF_8)

    override fun resolve(request: HttpServletRequest): IdentityResult {
        val userId = bearerToken(request.getHeader(AUTHORIZATION_HEADER))?.let(tokenVerifier::verify)
            ?: gatewayIdentity(request)
        return when (userId) {
            null -> IdentityResult.Unauthenticated
            else -> IdentityResult.Authenticated(userId)
        }
    }

    private fun gatewayIdentity(request: HttpServletRequest): String? {
        if (!isTrustedGateway(request.getHeader(GATEWAY_TOKEN_HEADER))) return null
        return request.getHeader(X_EXTERNAL_USER_ID_HEADER)?.trim()?.takeIf { it.isNotEmpty() }
            ?: request.getHeader(X_FORWARDED_EMAIL_HEADER)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun isTrustedGateway(token: String?): Boolean =
        expectedGatewayToken.isNotEmpty() && token != null &&
            MessageDigest.isEqual(token.toByteArray(Charsets.UTF_8), expectedGatewayToken)

    private fun bearerToken(authorization: String?): String? =
        authorization?.let(BEARER_PATTERN::find)?.groupValues?.get(1)?.trim()?.ifEmpty { null }

    companion object {
        const val X_EXTERNAL_USER_ID_HEADER = "X-External-User-Id"
        const val X_FORWARDED_EMAIL_HEADER = "x-forwarded-email"
        const val AUTHORIZATION_HEADER = "Authorization"
        const val GATEWAY_TOKEN_HEADER = "X-Gateway-Token"

        private val BEARER_PATTERN = Regex("^Bearer\\s+(.+)$", RegexOption.IGNORE_CASE)
    }
}
