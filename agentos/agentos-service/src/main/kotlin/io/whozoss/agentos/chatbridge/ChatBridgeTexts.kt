package io.whozoss.agentos.chatbridge

/**
 * The texts AgentOS itself writes to a chat user, English only for now. [product] and [assistant] are substituted when
 * the sentences are built, never over a final text, so that a text written by the agent is never altered.
 *
 * [accountNotFound], [accessDenied], [continueOnWeb] and [error] are the wording of WZ-36398 (with "user" for
 * "account"): do not reword them. The others are derived and may be replaced.
 */
class ChatBridgeTexts(
    product: String,
    assistant: String,
) {
    val accountNotFound =
        "I couldn't find a $product user matching your email address. Open $assistant in $product once, or contact your $product administrator."

    val accessDenied = "You don't have access to $assistant in this $product workspace. Please contact your $product administrator."

    /** Posted after the text of a question, separated by a blank line. */
    val continueOnWeb = "$assistant needs your answer to continue. You'll find this conversation in $assistant on $product."

    val error = "$assistant couldn't process your request. Please try again, or find the conversation in $assistant on $product."

    val bridgeMisconfigured = "This chat integration is not configured correctly. Please contact your $product administrator."

    /** Derived. No default agent configured and not deployed to the user cannot be told apart. */
    val noAgent = "No $assistant agent is available for you in this $product workspace yet. Please contact your $product administrator."

    /** Derived. Not [error]: "Please try again" would start a second case while the first still runs. */
    val stillRunning = "$assistant is still working on your request. You'll find the answer in $assistant on $product."

    /**
     * Derived. While the case is held at its cost limit every message of the conversation gets this text and adds nothing:
     * only the web can continue or stop the run. Complete without any link.
     */
    val costLimit = "$assistant paused this request: it reached its cost limit. You can continue it in $assistant on $product."

    /** Derived. Said when the assistant waits for a confirmation and wrote no text. */
    val confirmationFallback = "$assistant needs your confirmation to continue."

    /**
     * Derived. Said when the conversation cannot take a message and a retry would be refused again: an ended case that cannot be
     * reopened, or a case the service refuses (e.g. its workspace is being removed). The only way on is a new conversation.
     */
    val deleteConversation =
        "$assistant can't continue this conversation. Delete it in $assistant on $product, then send a new message to start a new one."

    /**
     * Derived. Said, alone, when the assistant waits for an authorization: the authorization URL itself (it carries the state
     * and the PKCE challenge of the flow) is never sent to the chat. Self-contained, and complete without any link.
     */
    val authorizationFallback = "$assistant needs you to authorize an access to continue. You'll find this conversation in $assistant on $product."

    /**
     * Derived. Said when a turn of the conversation did not finish (a hard stop) and nothing runs it: unlike [error], it does
     * not ask to try again, which could never succeed. Complete without any link.
     */
    val stuck = "$assistant's previous request in this conversation did not finish. Open the conversation in $assistant on $product to continue it."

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
            // The only place a reply is prefixed with its author, and only text an agent wrote: the invitation that follows a
            // question, like every other text of this class, is AgentOS's own.
            is Outcome.Answer -> AgentReplyPrefix.apply(outcome.agentName, outcome.markdown)
            is Outcome.Question ->
                withLink("${outcome.markdown?.let { AgentReplyPrefix.apply(outcome.agentName, it) } ?: confirmationFallback}\n\n$continueOnWeb", link)
            Outcome.Failed -> withLink(error, link)
            Outcome.CostLimit -> withLink(costLimit, link)
            Outcome.StillRunning -> withLink(stillRunning, link)
            Outcome.ConversationEnded -> withLink(deleteConversation, link)
            Outcome.Stuck -> withLink(stuck, link)
            Outcome.Authorization -> withLink(authorizationFallback, link)
        }
}
