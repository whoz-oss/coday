package io.whozoss.agentos.security

/**
 * Resolves the raw identity reference for the current HTTP request.
 *
 * Two implementations are provided, selected by [agentos.security.mode]:
 * - [LocalSecurityService] (default): returns the OS username.
 * - [AuthSecurityService]: reads the identity headers of a gateway that presents the shared
 *   gateway token. Throws 401 without the token or without an identity.
 *
 * The current request is read internally from [org.springframework.web.context.request.RequestContextHolder],
 * so callers do not need to pass an [jakarta.servlet.http.HttpServletRequest].
 *
 * This service is intentionally narrow: it only resolves **who** is calling (a string identity),
 * without any knowledge of [io.whozoss.agentos.user.User] persistence. The caller is responsible
 * for mapping the identity to a domain user via [io.whozoss.agentos.user.UserService].
 */
interface SecurityService {
    /**
     * Returns the raw identity key for the current request (OS username, email address, etc.).
     * Throws an appropriate HTTP exception (401, 403, 500) when no identity can be resolved.
     */
    fun resolveCurrentIdentity(): String

    /** Whether an identity with no user yet gets one created on its first request. */
    fun autoProvisionsUsers(): Boolean = true

    /** Whether a user auto-created in an empty database becomes super-admin. */
    fun promotesFirstUser(): Boolean = true
}
