package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextResult
import io.whozoss.agentos.user.User
import mu.KotlinLogging
import org.springframework.stereotype.Component
import java.util.UUID

private val logger = KotlinLogging.logger {}

/** Most keys named by the debug line of [acceptClientContext], and most characters of each. */
private const val MAX_LOGGED_KEYS = 20
private const val MAX_LOGGED_KEY_CHARS = 64

/**
 * The part of what a client posted as session context that the instance accepts: the entries whose key is in
 * [allowlist], the reserved keys ([SessionContextKeys.RESERVED_FOR_SERVER]) never. The rest is dropped, and one debug
 * line names the **keys** dropped, never their values.
 */
internal fun acceptClientContext(
    posted: Map<String, Any?>?,
    allowlist: Collection<String>,
): Map<String, Any?> {
    if (posted.isNullOrEmpty()) return emptyMap()
    val allowed =
        allowlist
            .map { it.trim() }
            .filter { it.isNotEmpty() && it !in SessionContextKeys.RESERVED_FOR_SERVER }
            .toSet()
    val dropped = posted.keys.filter { it !in allowed }
    if (dropped.isNotEmpty()) {
        logger.debug {
            "Dropped ${dropped.size} client session context key(s): " +
                dropped.take(MAX_LOGGED_KEYS).joinToString { key ->
                    key.take(MAX_LOGGED_KEY_CHARS).filterNot { it.isISOControl() }
                }
        }
    }
    return posted.filterKeys { it in allowed }
}

/**
 * The session context of a message typed by a user of the web client.
 *
 * A client is not trusted to say who it is: what it may post is the allow-list of
 * [CaseConfigProperties.clientSessionContextKeys] ([acceptClientContext]), and the identity of the sender is written by
 * the server, from the user record and, when an instance configures one, from the `UserContextProvider` plugin, exactly
 * as the scheduler, the chat bridge and the case starter do it ([UserSessionContextResolver]): `userContext` (with
 * `firstName` and `lastName`) and `preferredLanguage`. The server's values replace whatever the client sent under
 * those keys, and a key the client posted that is not allowed never reaches an agent.
 *
 * Only the `POST /api/cases/{id}/messages` path uses it. The callers that are not a client (scheduler, chat bridge,
 * case starter, continuation) build their context themselves and go through the service directly.
 */
@Component
class MessageSessionContext(
    private val caseConfig: CaseConfigProperties,
    private val resolver: UserSessionContextResolver,
) {
    /** What [posted] becomes for a message of [user] in a case of [namespaceId]: allowed keys, then server identity. */
    fun forUserMessage(
        posted: Map<String, Any?>?,
        user: User,
        namespaceId: UUID,
    ): Map<String, Any?>? =
        withServerIdentity(acceptClientContext(posted, caseConfig.clientSessionContextKeys), user, namespaceId)

    /**
     * [accepted] completed with the identity of [user]: the context of the provider when there is one (a failure of it
     * leaves the identity to the user record, and is logged without any detail), the preferred language of the user
     * over it ([UserSessionContextResolver.mergePreferredLanguage]), and a `userContext` whose names come from the
     * provider and, where it gave none, from the record. The server's entries win over [accepted]. Null when there is
     * nothing at all.
     */
    fun withServerIdentity(
        accepted: Map<String, Any?>,
        user: User,
        namespaceId: UUID,
    ): Map<String, Any?>? {
        val merged =
            resolver.mergePreferredLanguage(
                providerContext(user, namespaceId),
                user.preferredLanguage?.takeIf { it.isNotBlank() },
            )
        val userContext = userContextOf(merged?.get(SessionContextKeys.USER_CONTEXT), user)
        val identity: Map<String, Any?> =
            merged.orEmpty().minus(SessionContextKeys.USER_CONTEXT) +
                userContext.takeIf { it.isNotEmpty() }?.let { mapOf<String, Any?>(SessionContextKeys.USER_CONTEXT to it) }.orEmpty()
        return (accepted + identity).takeIf { it.isNotEmpty() }
    }

    private fun providerContext(
        user: User,
        namespaceId: UUID,
    ): Map<String, Any?>? =
        when (val result = resolver.resolve(user.externalId, namespaceId)) {
            is UserContextResult.Success -> result.sessionContext
            // The message is the user's own: it goes through with what the record says. The reason is not logged, it may
            // quote the answer of the provider.
            is UserContextResult.PermanentFailure, is UserContextResult.TransientFailure -> {
                logger.warn { "The context of user ${user.id} could not be resolved: the identity comes from the user record" }
                null
            }
        }

    /** The `userContext` of the provider, its names filled from the record where it gave none; empty when nothing is known. */
    private fun userContextOf(
        fromProvider: Any?,
        user: User,
    ): Map<String, Any?> {
        val provided =
            (fromProvider as? Map<*, *>)
                ?.entries
                ?.mapNotNull { (key, value) -> (key as? String)?.let { it to value } }
                ?.toMap()
                .orEmpty()
        fun name(
            key: String,
            fromRecord: String?,
        ): Pair<String, Any?>? =
            ((provided[key] as? String)?.takeIf { it.isNotBlank() } ?: fromRecord?.takeIf { it.isNotBlank() })?.let { key to it }
        return provided +
            listOfNotNull(
                name(SessionContextKeys.FIRST_NAME, user.firstname),
                name(SessionContextKeys.LAST_NAME, user.lastname),
            ).toMap()
    }
}
