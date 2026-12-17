package io.whozoss.agentos.security

import io.whozoss.agentos.security.AuthSecurityService.Companion.X_EXTERNAL_USER_ID_HEADER
import io.whozoss.agentos.security.AuthSecurityService.Companion.X_FORWARDED_EMAIL_HEADER
import mu.KLogging
import org.springframework.http.HttpStatus
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import java.util.Base64

/**
 * Auth-mode implementation of [SecurityService].
 *
 * Resolves the caller's identity using the following priority chain:
 *
 * 1. [X_EXTERNAL_USER_ID_HEADER] — set by an upstream gateway after authentication
 *    (e.g. the Coday Express proxy). Trusted unconditionally when present.
 * 2. `Authorization: Bearer <jwt>` — extracts `preferred_username` from the JWT payload.
 * 3. [X_FORWARDED_EMAIL_HEADER] — plain email header, fallback for deployments behind an
 *    authenticating proxy (matches Coday Express behaviour).
 *
 * The Cloudflare Access `Cf-Access-Jwt-Assertion` header is deliberately NOT read: any client
 * can write it, and decoding it without verifying its signature let a caller pick any identity.
 * Cloudflare Access is verified by Coday Express (signature, issuer, audience, expiry), which
 * forwards the verified identity in [X_EXTERNAL_USER_ID_HEADER].
 *
 * Throws 401 when no identity can be resolved from any header.
 *
 * User persistence (lookup / auto-create) is handled upstream by
 * [io.whozoss.agentos.user.UserService.resolveOrCreateByExternalId].
 */
class AuthSecurityService(
    private val objectMapper: ObjectMapper,
) : SecurityService {
    override fun resolveCurrentIdentity(): String {
        val request = (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request

        val externalUserIdHeader = request.getHeader(X_EXTERNAL_USER_ID_HEADER)
        val authHeader = request.getHeader(AUTHORIZATION_HEADER)
        val emailHeader = request.getHeader(X_FORWARDED_EMAIL_HEADER)
        logger.debug {
            "[Security/auth] Resolving identity — " +
                "$X_EXTERNAL_USER_ID_HEADER present=${!externalUserIdHeader.isNullOrBlank()}, " +
                "$AUTHORIZATION_HEADER present=${!authHeader.isNullOrBlank()}, " +
                "$X_FORWARDED_EMAIL_HEADER present=${!emailHeader.isNullOrBlank()}"
        }

        return resolveIdentity(
            externalUserIdHeader = externalUserIdHeader,
            authHeader = authHeader,
            emailHeader = emailHeader,
        ) ?: run {
            logger.warn { "[Security/auth] No identity header found — returning 401" }
            throw ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "No identity header found. Expected '$X_EXTERNAL_USER_ID_HEADER', " +
                    "'$AUTHORIZATION_HEADER' or '$X_FORWARDED_EMAIL_HEADER'.",
            )
        }
    }

    private fun resolveIdentity(
        externalUserIdHeader: String?,
        authHeader: String?,
        emailHeader: String?,
    ): String? {
        val identityFromToken =
            when {
                !externalUserIdHeader.isNullOrBlank() -> {
                    logger.debug { "[Security/auth] Resolved identity from $X_EXTERNAL_USER_ID_HEADER" }
                    externalUserIdHeader
                }

                !authHeader.isNullOrBlank() -> {
                    extractPreferredUsernameHeader(authHeader)
                }

                else -> {
                    null
                }
            }

        return identityFromToken ?: if (!emailHeader.isNullOrBlank()) {
            logger.debug { "[Security/auth] Resolved identity from $X_FORWARDED_EMAIL_HEADER" }
            emailHeader
        } else {
            null
        }
    }

    private fun extractJwtBodyFromHeaderValue(headerValue: String): Map<String, Any?>? =
        try {
            headerValue
                .split(".")
                .getOrNull(1)
                ?.let { encodedPayload ->
                    val decoded = Base64.getUrlDecoder().decode(encodedPayload)
                    @Suppress("UNCHECKED_CAST")
                    objectMapper.readValue(decoded, Map::class.java) as Map<String, Any?>?
                }
        } catch (e: Exception) {
            logger.warn(e) { "[Security/auth] Failed to decode JWT payload" }
            null
        }

    private fun extractPreferredUsernameHeader(authHeader: String): String? =
        try {
            val bearerToken = authHeader.substring(BEARER.length).trim()
            val preferredUsername =
                extractJwtBodyFromHeaderValue(bearerToken)?.let {
                    it[PREFERRED_USERNAME] as? String
                }
            if (preferredUsername.isNullOrBlank()) {
                logger.warn { "[Security/auth] JWT payload has no '$PREFERRED_USERNAME' claim" }
                null
            } else {
                logger.debug { "[Security/auth] Resolved identity from JWT '$PREFERRED_USERNAME' claim" }
                preferredUsername
            }
        } catch (e: Exception) {
            logger.warn(e) { "[Security/auth] Failed to decode JWT payload" }
            null
        }

    companion object : KLogging() {
        const val X_EXTERNAL_USER_ID_HEADER = "X-External-User-Id"
        const val X_FORWARDED_EMAIL_HEADER = "x-forwarded-email"
        const val AUTHORIZATION_HEADER = "Authorization"
        const val BEARER = "Bearer "
        const val PREFERRED_USERNAME = "preferred_username"
    }
}
