package io.whozoss.agentos.exception

import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.ResponseStatus

/**
 * A 403 whose message reaches the caller, for a refusal that names the setting to change (for example a confirmation
 * a caller may not answer). The message is written by the server and never carries user content.
 *
 * Unlike Spring Security's `AccessDeniedException`, whose body is a fixed "Access denied", it is meant for a caller who
 * can already read the resource and needs to know why this action is refused.
 */
@ResponseStatus(HttpStatus.FORBIDDEN)
class ForbiddenException(message: String) : RuntimeException(message)
