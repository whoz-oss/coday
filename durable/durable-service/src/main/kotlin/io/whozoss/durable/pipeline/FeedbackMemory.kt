package io.whozoss.durable.pipeline

import io.whozoss.durable.agentos.AppToolAnswers
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.domain.FeedbackClass
import io.whozoss.durable.domain.FeedbackPrecedent
import io.whozoss.durable.domain.FeedbackState
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import mu.KLogging
import org.springframework.stereotype.Component
import java.security.MessageDigest

/**
 * The triagers' corrections kept in coday-memory (docs/slack-feedback-design.md § 8), through the AgentOS integration the watch names
 * ([io.whozoss.durable.domain.FeedbackRouting.memoryIntegration], blank = off), as the watch owner: the memory is theirs (their token in
 * AgentOS), scoped to the watch's namespace. So the corrections of one watch help the triage of the others of the namespace, and the
 * supervisor and the other agents of that person see them too, as PREFERENCE memories.
 *
 * - [remember]: one memory per corrected message (`feedback-triage-<hash>`), saved, or updated when a triager changes the class again;
 *   [forget] withdraws it when the triager goes back to the judge's class.
 * - [precedents]: the memories found for a new message (search by meaning on its first line), read back as precedents for the judge.
 *
 * Memory is a help, never a condition: every failure is logged and ignored, the triage and the corrections go on without it.
 */
@Component
class FeedbackMemory(private val tools: AppTools) {
    private fun integrationOf(watch: Watch): String? = watch.actions.feedbackRouting.memoryIntegration?.trim()?.takeIf { it.isNotEmpty() }

    fun enabled(watch: Watch): Boolean = integrationOf(watch) != null

    /** Saves (or updates) the memory of a corrected message. True when coday-memory took it. */
    fun remember(watch: Watch, item: WorkItem, state: FeedbackState): Boolean {
        val integration = integrationOf(watch) ?: return false
        val judge = state.judgeClassification ?: return false
        val name = nameOf(watch, item)
        val text = textOf(item)
        val fields = mapOf(
            "description" to "Slack feedback triage: \"${text.lineSequence().first().take(DESCRIPTION_TEXT)}\" is ${state.classification}, not $judge".take(300),
            "content" to buildString {
                appendLine("Message: ${text.replace('\n', ' ').take(MESSAGE_MAX)}")
                appendLine("Class: ${state.classification} (the judge said $judge).")
                appendLine("Why: corrected by a triager (${state.correctedBy ?: "unknown"}) of the Slack feedback watch \"${watch.name}\" on ${state.correctedAt?.take(10) ?: "?"}.")
                append("How to apply: classify similar messages of this team's feedback channels as ${state.classification}.")
            },
        )
        val known = call(watch, "${integration}__$READ", mapOf("id" to name))?.let { AppToolAnswers.tree(it) != null && it.success } == true
        val result = if (known) {
            call(watch, "${integration}__$UPDATE", mapOf("id" to name, "body" to fields))
        } else {
            call(watch, "${integration}__$SAVE", mapOf("body" to fields + mapOf("name" to name, "type" to TYPE, "namespace" to watch.namespaceId, "agent" to AGENT)))
        }
        return result?.success == true
    }

    /** Withdraws the memory of a message whose correction was undone. */
    fun forget(watch: Watch, item: WorkItem) {
        val integration = integrationOf(watch) ?: return
        call(watch, "${integration}__$INVALIDATE", mapOf("id" to nameOf(watch, item), "body" to mapOf("reason" to "the triager went back to the judge's class")))
    }

    /** The corrections coday-memory holds for messages like [text], as precedents; empty when off, or on any failure. */
    fun precedents(watch: Watch, text: String): List<FeedbackPrecedent> {
        val integration = integrationOf(watch) ?: return emptyList()
        val query = text.lineSequence().firstOrNull { it.isNotBlank() }?.take(QUERY_MAX)?.takeIf { it.isNotBlank() } ?: return emptyList()
        val result = call(
            watch, "${integration}__$SEARCH",
            mapOf("query" to query, "type" to TYPE, "namespace" to watch.namespaceId, "limit" to SEARCH_LIMIT),
        ) ?: return emptyList()
        if (!result.success) return emptyList()
        val results = AppToolAnswers.tree(result)?.path("results") ?: return emptyList()
        return results.mapNotNull { r -> parse(r.path("name").asText(), r.path("description").asText(), r.path("excerpt").asText()) }
    }

    private fun call(watch: Watch, tool: String, payload: Map<String, Any?>) = try {
        tools.call(watch.namespaceId, watch.owner, tool, payload).also {
            if (!it.success) logger.info { "[Feedback] memory $tool: ${AppToolAnswers.describe(it)}" }
        }
    } catch (e: Exception) {
        logger.warn { "[Feedback] memory $tool: ${e.message}" }
        null
    }

    companion object : KLogging() {
        const val PREFIX = "feedback-triage-"
        const val TYPE = "PREFERENCE"
        const val AGENT = "coday-durable"
        private const val SAVE = "memory_save"
        private const val UPDATE = "memory_update"
        private const val READ = "memory_read"
        private const val INVALIDATE = "memory_invalidate"
        private const val SEARCH = "memory_search"
        private const val SEARCH_LIMIT = 5
        private const val QUERY_MAX = 200
        private const val MESSAGE_MAX = 300
        private const val DESCRIPTION_TEXT = 80
        private val CLASSES = FeedbackClass.entries.joinToString("|") { it.name }
        private val DESCRIPTION = Regex("is ($CLASSES), not ($CLASSES)$")
        private val MESSAGE = Regex("^Message: (.*)$", RegexOption.MULTILINE)

        /** One memory per message: the same name whoever saves it, so a second save is an update. */
        fun nameOf(watch: Watch, item: WorkItem): String =
            PREFIX + MessageDigest.getInstance("SHA-256").digest("${watch.id}|${item.fingerprint}".toByteArray())
                .joinToString("") { "%02x".format(it) }.take(16)

        private fun textOf(item: WorkItem): String = (item.samples.firstOrNull()?.message ?: item.title.orEmpty()).trim()

        /** A memory durable wrote, read back; anything else (other memories, edited by hand beyond recognition) is skipped. Pure. */
        fun parse(name: String, description: String, excerpt: String): FeedbackPrecedent? {
            if (!name.startsWith(PREFIX)) return null
            val classes = DESCRIPTION.find(description.trim()) ?: return null
            val text = MESSAGE.find(excerpt)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return FeedbackPrecedent(text, FeedbackClass.valueOf(classes.groupValues[1]), FeedbackClass.valueOf(classes.groupValues[2]))
        }
    }
}
