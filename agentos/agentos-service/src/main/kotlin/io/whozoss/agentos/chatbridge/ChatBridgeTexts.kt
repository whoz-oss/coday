package io.whozoss.agentos.chatbridge

/**
 * The texts AgentOS itself writes to a chat user, English only for now. [product] and [assistant] are substituted when
 * the sentences are built, never over a final text, so that a text written by the agent is never altered.
 *
 * [accountNotFound], [accessDenied], [continueOnWeb] and [error] are the wording of WZ-36398 (with "user" for
 * "account"): do not reword them. The others are derived and may be replaced. When [product] and [assistant] are equal,
 * the repeated name is dropped ("Open Coday once", not "Open Coday in Coday once").
 */
class ChatBridgeTexts(
    product: String,
    assistant: String,
) {
    private val inProduct = if (product == assistant) "" else " in $product"
    private val onProduct = if (product == assistant) "" else " on $product"

    val accountNotFound =
        "I couldn't find a $product user matching your email address. Open $assistant$inProduct once, or contact your $product administrator."

    val accessDenied = "You don't have access to $assistant in this $product workspace. Please contact your $product administrator."

    /** Posted after the text of a question, separated by a blank line. */
    val continueOnWeb = "$assistant needs your answer to continue. You'll find this conversation in $assistant$onProduct."

    val error = "$assistant couldn't process your request. Please try again, or find the conversation in $assistant$onProduct."

    val bridgeMisconfigured = "This chat integration is not configured correctly. Please contact your $product administrator."

    /** Derived. No default agent configured and not deployed to the user cannot be told apart. */
    val noAgent = "No $assistant agent is available for you in this $product workspace yet. Please contact your $product administrator."

    /** Derived. Not [error]: "Please try again" would start a second case while the first still runs. */
    val stillRunning = "$assistant is still working on your request. You'll find the answer in $assistant$onProduct."

    /** Derived. A new message starts a new case, hence the offer. */
    val costLimit =
        "$assistant paused this request: it reached its cost limit. " +
            "You can continue it in $assistant$onProduct, or send a new message to start a new conversation."

    /** Derived. Said when the assistant waits for a confirmation and wrote no text. */
    val confirmationFallback = "$assistant needs your confirmation to continue."

    /** Derived and temporary: remove it once a chat thread can continue a conversation. */
    val wipNotice = "Conversation history isn't available in chat yet: each message starts a new conversation."

    /** [sentence] as it is, then [link] on its own line: a link never changes a sentence. */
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
            is Outcome.Question -> withLink("${outcome.markdown ?: confirmationFallback}\n\n$continueOnWeb\n$wipNotice", link)
            Outcome.Failed -> withLink(error, link)
            Outcome.CostLimit -> withLink(costLimit, link)
            Outcome.StillRunning -> withLink(stillRunning, link)
        }
}
