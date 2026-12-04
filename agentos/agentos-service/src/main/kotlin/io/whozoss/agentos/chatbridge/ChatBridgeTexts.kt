package io.whozoss.agentos.chatbridge

/**
 * The texts AgentOS itself writes to a chat user, English only for now.
 *
 * [ACCOUNT_NOT_FOUND], [ACCESS_DENIED], [CONTINUE_ON_WEB] and [ERROR] are the wording of WZ-36398, verbatim: do not
 * reword them. [STILL_RUNNING], [CONFIRMATION_FALLBACK] and [WIP_NOTICE] are derived (no ticket wording) and may be
 * replaced. A case link never changes a sentence: [withLink] adds it on its own line after the full sentence.
 */
object ChatBridgeTexts {
    const val ACCOUNT_NOT_FOUND =
        "I couldn't find a Whoz account matching your email address. Open Astra in Whoz once, or contact your Whoz administrator."

    const val ACCESS_DENIED = "You don't have access to Astra in this Whoz workspace. Please contact your Whoz administrator."

    /** Posted after the text of a question, separated by a blank line. */
    const val CONTINUE_ON_WEB = "Astra needs your answer to continue. You'll find this conversation in Astra on Whoz."

    const val ERROR = "Astra couldn't process your request. Please try again, or find the conversation in Astra on Whoz."

    /**
     * Derived. [ERROR] would be wrong here: "Please try again" would start a second case while the first still runs.
     */
    const val STILL_RUNNING = "Astra is still working on your request. You'll find the answer in Astra on Whoz."

    /** Derived. Said when Astra waits for a confirmation and wrote no text to explain it. */
    const val CONFIRMATION_FALLBACK = "Astra needs your confirmation to continue."

    /** Derived and temporary: remove it once a chat thread can continue a conversation. */
    const val WIP_NOTICE = "Conversation history isn't available in chat yet: each message starts a new conversation."

    /** [sentence] as it is, then [link] on its own line when there is one. */
    fun withLink(
        sentence: String,
        link: String?,
    ): String = if (link == null) sentence else "$sentence\n$link"

    /** What is posted to the bridge for [outcome]; [link] is the case link, when there is one. */
    fun render(
        outcome: Outcome,
        link: String?,
    ): String =
        when (outcome) {
            is Outcome.Answer -> outcome.markdown
            is Outcome.Question -> withLink("${outcome.markdown}\n\n$CONTINUE_ON_WEB\n$WIP_NOTICE", link)
            // The ticket has no wording for the cost limit: it reads as the error.
            Outcome.Failed, Outcome.CostLimit -> withLink(ERROR, link)
            Outcome.StillRunning -> withLink(STILL_RUNNING, link)
        }
}
