package io.whozoss.agentos.lumisdata

/**
 * The texts AgentOS itself writes to a Slack user: the ones that do not come from the agent. English only for now.
 *
 * A text that points the user to the web ends with the link of the case when the bridge is configured with one, and
 * with a full stop otherwise.
 */
object LumisdataTexts {
    const val ACCOUNT_NOT_FOUND =
        "We could not find your Astra account. Make sure you use the same email address in Slack and in Whoz, " +
            "or contact your administrator."

    const val ACCESS_DENIED = "You do not have access to Astra. Contact your administrator."

    /** Said when Astra waits for a confirmation and wrote no text to explain it. */
    const val CONFIRMATION_FALLBACK = "Astra needs your confirmation to continue."

    fun continueOnWeb(link: String?): String = "Astra is waiting for your answer: please continue in Astra on the web${ending(link)}"

    fun error(link: String?): String =
        "Sorry, Astra could not answer your request. Please try again later or continue in Astra on the web${ending(link)}"

    fun costLimit(link: String?): String =
        "Astra paused this request because it reached its cost limit. Please continue in Astra on the web${ending(link)}"

    fun stillRunning(link: String?): String =
        "Astra is still working on your request. You will find the answer in Astra on the web${ending(link)}"

    /** What is posted to the bridge for [outcome]; [link] is the link of the case on the web, when there is one. */
    fun render(
        outcome: Outcome,
        link: String?,
    ): String =
        when (outcome) {
            is Outcome.Answer -> outcome.markdown
            is Outcome.Question -> "${outcome.markdown}\n\n${continueOnWeb(link)}"
            Outcome.Failed -> error(link)
            Outcome.CostLimit -> costLimit(link)
            Outcome.StillRunning -> stillRunning(link)
        }

    private fun ending(link: String?): String = link?.let { ": $it" } ?: "."
}
