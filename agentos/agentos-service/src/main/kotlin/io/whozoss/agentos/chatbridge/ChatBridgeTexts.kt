package io.whozoss.agentos.chatbridge

/**
 * The texts AgentOS itself writes to a chat user, English only for now. [product] and [assistant] are substituted when
 * the sentences are built, never over a final text, so that a text written by the agent is never altered. Only a text
 * an agent wrote is prefixed with its name (`[Name] `); the sentences of AgentOS never are.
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

    /** Derived. Not [error]: "Please try again" would be dropped as busy while the turn still runs. */
    val stillRunning = "$assistant is still working on your request. You'll find the answer in $assistant on $product."

    val costLimit = "$assistant paused this request: it reached its cost limit. You can continue it in $assistant on $product."

    val busy = "$assistant is still answering your previous message in this conversation. Please send this one again once it has replied."

    val authorization = "$assistant needs you to authorize an access to continue. You'll find this conversation in $assistant on $product."

    val cannotContinue =
        "$assistant couldn't continue this conversation. You can find it in $assistant on $product; delete it there to start a new one."

    /** Derived. Said when the assistant waits for a confirmation and wrote no text. */
    val confirmationFallback = "$assistant needs your confirmation to continue."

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
            is Outcome.Answer -> prefixed(outcome.markdown, outcome.agentName)
            is Outcome.Question -> {
                val wording = outcome.markdown?.let { prefixed(it, outcome.agentName) } ?: confirmationFallback
                withLink("$wording\n\n$continueOnWeb", link)
            }
            Outcome.Authorization -> withLink(authorization, link)
            Outcome.Failed -> withLink(error, link)
            Outcome.CostLimit -> withLink(costLimit, link)
            Outcome.StillRunning -> withLink(stillRunning, link)
            Outcome.Busy -> withLink(busy, link)
            Outcome.CannotContinue -> withLink(cannotContinue, link)
        }

    private fun prefixed(
        text: String,
        agentName: String?,
    ): String = sanitizedName(agentName)?.let { "[$it] $text" } ?: text

    /** Letters and digits of any script, spaces and `-_.` only: a name can neither close the brackets nor mention anyone. */
    private fun sanitizedName(name: String?): String? =
        name
            ?.codePoints()
            ?.filter { Character.isLetterOrDigit(it) || Character.isWhitespace(it) || it == '-'.code || it == '_'.code || it == '.'.code }
            ?.toArray()
            ?.let { String(it, 0, it.size) }
            ?.replace(WHITESPACES, " ")
            ?.replace(UNDERSCORES, "_")
            ?.trim()
            ?.let { clean -> clean.codePoints().limit(MAX_NAME_CODE_POINTS).toArray().let { String(it, 0, it.size) } }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private companion object {
        const val MAX_NAME_CODE_POINTS = 64L
        val WHITESPACES = Regex("\\s+")
        val UNDERSCORES = Regex("_+")
    }
}
