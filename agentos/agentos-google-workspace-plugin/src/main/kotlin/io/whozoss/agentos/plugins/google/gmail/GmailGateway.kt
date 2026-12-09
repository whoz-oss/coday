package io.whozoss.agentos.plugins.google.gmail

import io.whozoss.agentos.plugins.google.Page

/** The body of a message, as the read policy sees it. */
internal sealed interface GmailBody {
    /** Text the agent may read. */
    data class Text(val text: String) : GmailBody

    /** A body the plugin does not hand over as text (REST: HTML, multipart or an attachment). */
    data object Unreadable : GmailBody
}

/**
 * What the plugin knows of a message: its live labels (selection facts, never returned), the four headers an agent
 * may see (`subject`, `from`, `to`, `date`, those present) and, when asked for, its body.
 */
internal data class GmailMessage(
    val id: String,
    val labels: List<String>,
    val headers: Map<String, String>,
    val body: GmailBody? = null,
)

/**
 * Gmail as the policy needs it. A gateway translates and fails closed on a malformed answer (`UPSTREAM_ERROR`); it
 * takes no authorization decision: the policy checks the labels of every message it returns, on the live message.
 */
internal interface GmailGateway {
    /**
     * One page of the IDs of the messages matching [query]. [label] narrows the search at Google's side when the
     * protocol can (REST); the policy checks the labels of every candidate anyway.
     */
    fun search(query: String?, label: String?, cursor: String?): Page<String>

    fun message(id: String, withBody: Boolean): GmailMessage

    /** One page of the IDs of the drafts matching [query]. Drafts have no label filter at Google's side. */
    fun drafts(query: String?, cursor: String?): Page<String>

    /** A draft as a [GmailMessage] whose ID is the draft ID, with the live labels and headers of its message. */
    fun draft(id: String, withBody: Boolean): GmailMessage

    /** Creates a plain-text draft, never sent; answers its ID. The addresses and the subject were checked by the policy. */
    fun createDraft(to: List<String>, cc: List<String>, subject: String, body: String): String

    /** The address of the connected account. */
    fun accountAddress(): String
}

/** The headers an agent may see, by their lower-case name. */
internal val GMAIL_HEADERS = setOf("subject", "from", "to", "date")
