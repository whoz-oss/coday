package io.whozoss.agentos.agent

/**
 * An agent's definition was resolved but no AI model resolves for it (neither the agent's own, nor the namespace default).
 *
 * Stays an [IllegalArgumentException] for the callers that already handle it; the definition endpoint tells it
 * apart from other [IllegalArgumentException]s to answer 422 instead of 500.
 */
class AgentModelNotResolvedException(
    message: String,
) : IllegalArgumentException(message)
