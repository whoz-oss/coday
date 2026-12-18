package io.whozoss.agentos.sdk.auth

/**
 * A connection refused by the platform connection policy of the host.
 *
 * Callers recognise a refusal by this type, never by the text of a message: any other exception, whatever its
 * message, is not a policy decision. [reason] names the rule that refused, as constant text written by the host:
 * never a URL, a scope, a credential or any other value from the configuration or the caller, so it can be logged
 * and shown to an administrator.
 *
 * It extends [IllegalStateException] so that code catching the broader type keeps treating a refusal as a failure.
 */
class ConnectionPolicyDeniedException(
    val reason: String,
) : IllegalStateException("$CODE: $reason") {
    companion object {
        /** The stable error code a refused tool call reports. */
        const val CODE = "CONNECTION_POLICY_DENIED"
    }
}
