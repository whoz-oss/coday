package io.whozoss.durable.agentos

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.config.DurableProperties
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException

/**
 * One event of an AgentOS case, reduced to what the failure analysis reads. [type] is AgentOS's (`MessageEvent`, `CaseStatusEvent`,
 * `QuestionEvent`, `AnswerEvent`...), [role] the actor role of a message (`USER` / `AGENT`), [status] the status of a `CaseStatusEvent`
 * (`RUNNING`, `IDLE`, `KILLED`, `ERROR`...), [text] the text of a message or question, [questionId] what an `AnswerEvent` answers.
 */
data class CaseEventView(
    val id: String?,
    val type: String,
    val role: String? = null,
    val status: String? = null,
    val text: String = "",
    val questionId: String? = null,
    /** `AgentSelectedEvent`: the agent AgentOS selected for the turn (what really answers, whatever `@name` was written). */
    val agentName: String? = null,
    /** `ToolRequestEvent` / `ToolResponseEvent` / `PendingConfirmationEvent`: tool identifier, name, args, success and duration. */
    val toolRequestId: String? = null,
    val toolName: String? = null,
    val toolArgs: String? = null,
    val toolSuccess: Boolean? = null,
    val durationMs: Long? = null,
    val timestamp: String? = null,
    /** `QuestionEvent`: options offered to the user (`SINGLE_CHOICE` / `OPEN_CHOICE`) and the question type (`FREE_TEXT`, `SINGLE_CHOICE`, `OPEN_CHOICE`, `OAUTH_AUTHORIZE`). */
    val options: List<String>? = null,
    val questionType: String? = null,
    /** `ConfirmationResolvedEvent`: id of the `PendingConfirmationEvent` it closes, and whether it was confirmed. */
    val pendingEventId: String? = null,
    val confirmed: Boolean? = null,
    /** `ToolResponseEvent`: `structuredOutput.questionId` when `structuredOutput.schema == "agentos.config-change/1"`. */
    val configChangeQuestionId: String? = null,
    /** `AgentFinishedEvent`: tokens of the context of the last LLM call of the run, and the context window of its model (null when not tracked). */
    val contextTokens: Long? = null,
    val contextWindow: Long? = null,
)

/**
 * A read or write on an AgentOS case that failed, with what AgentOS (or the network) said.
 * [ambiguous] (writes only): the request MAY have been processed (timeout, connection lost, 5xx), so repeating it could duplicate its effect.
 * False means AgentOS refused it before storing anything (4xx), which is safe to repeat once its cause is fixed.
 */
class AgentOsCaseException(message: String, cause: Throwable? = null, val ambiguous: Boolean = false) : RuntimeException(message, cause)

/**
 * The slice of AgentOS that runs ONE agent on ONE question and reads its answer: a case, a message, the events. It is how coday-durable asks an
 * architect agent to analyse a failure WITHOUT starting a Factory workflow (no run, no step, nothing that can fail and be analysed again).
 *
 * Every call runs as [owner] (the watch owner, the same identity header as the scheduled prompt), so the agent is one the owner may use and
 * the case belongs to the owner. Never throws anything but [AgentOsCaseException].
 */
interface AgentOsCases {
    /**
     * Creates the case [caseId] in [namespaceId] (optionally as a sub-case of [parentCaseId]), idempotently: the id is chosen by the caller,
     * so a creation that succeeded but whose answer was lost is found again instead of duplicated. A case that exists in ANOTHER namespace
     * is refused, never reused.
     *
     * [worktree] only applies to top-level cases (`parentCaseId == null`): `false` (default, read-only agents) creates a plain case,
     * `true` requests a Git worktree, `null` defers to the namespace setting.
     */
    fun open(
        namespaceId: String,
        owner: String?,
        caseId: String,
        title: String,
        parentCaseId: String? = null,
        worktree: Boolean? = false,
    )

    /**
     * Whether [name] is an enabled agent of [namespaceId] (exact name, case-insensitive) that no other agent's name starts with, or null when AgentOS
     * could not tell. AgentOS resolves an `@name` by PREFIX and falls back to the namespace default agent when it finds none, so the caller verifies
     * the name BEFORE posting anything.
     */
    fun agentAvailable(namespaceId: String, owner: String?, name: String): Boolean?

    /**
     * Posts a user message (`@Agent ...`) in the case, or answers a `QuestionEvent` when [answerToEventId] is given.
     * Not idempotent by itself: the caller checks [events] for its own marker first, and never repeats a post that
     * failed with an [AgentOsCaseException.ambiguous] outcome: it only looks for the marker of that message.
     */
    fun post(caseId: String, owner: String?, content: String, answerToEventId: String? = null)

    /** The events of the case, oldest first (at most the last [MAX_EVENTS]). */
    fun events(caseId: String, owner: String?): List<CaseEventView>

    /** Stops the case (best effort: the caller never depends on it succeeding). */
    fun kill(caseId: String, owner: String?)

    /** `GET /api/cases/{caseId}/config-changes/{questionId}`: reads a frozen AgentOS config-change plan as [owner]. */
    fun viewConfigChange(caseId: String, questionId: String, owner: String?): JsonNode? = null

    /** `POST /api/cases/{caseId}/config-changes/{questionId}/apply`: applies the frozen plan as [owner] and answers the agent. */
    fun applyConfigChange(
        caseId: String,
        questionId: String,
        owner: String?,
        expectedPlanHash: String,
        secrets: Map<String, String> = emptyMap(),
    ): JsonNode = throw AgentOsCaseException("Config-change apply is not supported by this AgentOsCases implementation")

    /** `POST /api/cases/{caseId}/config-changes/{questionId}/reject`: rejects the frozen plan as [owner] and answers the agent. */
    fun rejectConfigChange(caseId: String, questionId: String, owner: String?, comment: String? = null) {
        throw AgentOsCaseException("Config-change reject is not supported by this AgentOsCases implementation")
    }

    companion object {
        const val MAX_EVENTS = 2000
        const val CONFIG_CHANGE_SCHEMA = "agentos.config-change/1"

        /**
         * The rule [agentAvailable] applies to the names AgentOS lists: [name] is one of them (case-insensitive) and no OTHER name starts with it.
         * AgentOS resolves an `@mention` by prefix, so `Arch` next to `Archay` (an agent that can write) would be a coin toss.
         */
        fun isUnambiguous(names: List<String>, name: String): Boolean =
            names.any { it.equals(name, ignoreCase = true) } &&
                names.none { !it.equals(name, ignoreCase = true) && it.startsWith(name, ignoreCase = true) }
    }
}

/**
 * AgentOS REST, the routes Factory already uses for an agent turn: `POST /api/cases` (client-chosen id), `POST /api/cases/{id}/messages`,
 * `GET /api/case-events/by-parentId/{id}`, `POST /api/cases/{id}/kill`. No worktree is requested: the architect reads, it never has a workspace.
 */
@Component
class HttpAgentOsCases(properties: DurableProperties) : AgentOsCases {
    private val props = properties.agentos

    private val rest: RestClient by lazy {
        val builder = RestClient.builder().baseUrl(props.url.trimEnd('/'))
        if (props.bearerToken.isNotBlank()) builder.defaultHeader("Authorization", "Bearer ${props.bearerToken}")
        builder.build()
    }

    override fun open(
        namespaceId: String,
        owner: String?,
        caseId: String,
        title: String,
        parentCaseId: String?,
        worktree: Boolean?,
    ) {
        try {
            val payload = if (parentCaseId != null) {
                // In AgentOS, a sub-case shares its root case's worktree and requires `worktree = null` (otherwise 400 Bad Request).
                mapOf("id" to caseId, "namespaceId" to namespaceId, "title" to title.take(80), "parentCaseId" to parentCaseId)
            } else {
                buildMap<String, Any> {
                    put("id", caseId)
                    put("namespaceId", namespaceId)
                    put("title", title.take(80))
                    if (worktree != null) put("worktree", worktree)
                }
            }
            rest.post().uri("/api/cases").contentType(MediaType.APPLICATION_JSON)
                .apply { if (!owner.isNullOrBlank()) header(props.userHeader, owner) }
                .body(payload)
                .retrieve().toBodilessEntity()
        } catch (e: RestClientResponseException) {
            if (e.statusCode.value() != 409) throw AgentOsCaseException("AgentOS ${e.statusCode.value()} on the creation of the case: ${e.responseBodyAsString.take(200)}", e)
            // The id is already taken: ours (an earlier creation whose answer was lost) or somebody else's. Only ours is reused.
            val existing = existing(caseId, owner)
            val where = existing.path("namespaceId").asText("")
            if (!where.equals(namespaceId, ignoreCase = true)) {
                throw AgentOsCaseException("AgentOS case $caseId exists in another namespace: refused")
            }
        } catch (e: Exception) {
            throw AgentOsCaseException("AgentOS unreachable on the creation of the case: ${e.message}", e)
        }
    }

    private fun existing(caseId: String, owner: String?): JsonNode = try {
        rest.get().uri("/api/cases/{id}", caseId)
            .apply { if (!owner.isNullOrBlank()) header(props.userHeader, owner) }
            .retrieve().body(JsonNode::class.java) ?: throw AgentOsCaseException("AgentOS returned no case $caseId")
    } catch (e: AgentOsCaseException) {
        throw e
    } catch (e: RestClientResponseException) {
        throw AgentOsCaseException("AgentOS ${e.statusCode.value()} on the read of the case $caseId", e)
    } catch (e: Exception) {
        throw AgentOsCaseException("AgentOS unreachable on the read of the case $caseId: ${e.message}", e)
    }

    override fun agentAvailable(namespaceId: String, owner: String?, name: String): Boolean? = try {
        val body = rest.get().uri("/api/agent-configs/by-parentId/{id}", namespaceId)
            .apply { if (!owner.isNullOrBlank()) header(props.userHeader, owner) }
            .retrieve().body(JsonNode::class.java)
        if (body == null || !body.isArray) {
            null
        } else {
            val names = body.filter { it.path("enabled").asBoolean(true) }.map { it.path("name").asText("") }
            AgentOsCases.isUnambiguous(names, name)
        }
    } catch (e: Exception) {
        null
    }

    override fun post(caseId: String, owner: String?, content: String, answerToEventId: String?) {
        try {
            val payload = buildMap<String, Any> {
                put("content", content)
                if (!answerToEventId.isNullOrBlank()) put("answerToEventId", answerToEventId)
            }
            rest.post().uri("/api/cases/{id}/messages", caseId).contentType(MediaType.APPLICATION_JSON)
                .apply { if (!owner.isNullOrBlank()) header(props.userHeader, owner) }
                .body(payload)
                .retrieve().toBodilessEntity()
        } catch (e: RestClientResponseException) {
            // A 4xx (a request timeout excepted) was refused before anything was stored: safe to repeat. Anything else may have landed.
            val refused = e.statusCode.is4xxClientError && e.statusCode.value() != 408
            throw AgentOsCaseException(
                "AgentOS ${e.statusCode.value()} on the message to the case $caseId: ${e.responseBodyAsString.take(200)}", e, ambiguous = !refused,
            )
        } catch (e: Exception) {
            throw AgentOsCaseException("AgentOS gave no clear answer to the message to the case $caseId: ${e.message}", e, ambiguous = true)
        }
    }

    override fun events(caseId: String, owner: String?): List<CaseEventView> {
        val body = try {
            rest.get().uri("/api/case-events/by-parentId/{id}", caseId)
                .apply { if (!owner.isNullOrBlank()) header(props.userHeader, owner) }
                .retrieve().body(JsonNode::class.java)
        } catch (e: RestClientResponseException) {
            throw AgentOsCaseException("AgentOS ${e.statusCode.value()} on the events of the case $caseId", e)
        } catch (e: Exception) {
            throw AgentOsCaseException("AgentOS unreachable on the events of the case $caseId: ${e.message}", e)
        }
        if (body == null || !body.isArray) throw AgentOsCaseException("AgentOS answered no list of events for the case $caseId")
        return body.toList().takeLast(AgentOsCases.MAX_EVENTS).map { viewOf(it) }
    }

    override fun kill(caseId: String, owner: String?) {
        try {
            rest.post().uri("/api/cases/{id}/kill", caseId)
                .apply { if (!owner.isNullOrBlank()) header(props.userHeader, owner) }
                .retrieve().toBodilessEntity()
        } catch (e: Exception) {
            throw AgentOsCaseException("The case $caseId could not be stopped: ${e.message}", e)
        }
    }

    override fun viewConfigChange(caseId: String, questionId: String, owner: String?): JsonNode? = try {
        rest.get().uri("/api/cases/{caseId}/config-changes/{questionId}", caseId, questionId)
            .apply { if (!owner.isNullOrBlank()) header(props.userHeader, owner) }
            .retrieve().body(JsonNode::class.java)
    } catch (e: RestClientResponseException) {
        throw AgentOsCaseException("AgentOS ${e.statusCode.value()} on view config-change $questionId: ${e.responseBodyAsString.take(200)}", e)
    } catch (e: Exception) {
        throw AgentOsCaseException("AgentOS unreachable on view config-change $questionId: ${e.message}", e)
    }

    override fun applyConfigChange(
        caseId: String,
        questionId: String,
        owner: String?,
        expectedPlanHash: String,
        secrets: Map<String, String>,
    ): JsonNode = try {
        val body = mapOf("expectedPlanHash" to expectedPlanHash, "secrets" to secrets)
        rest.post().uri("/api/cases/{caseId}/config-changes/{questionId}/apply", caseId, questionId)
            .contentType(MediaType.APPLICATION_JSON)
            .apply { if (!owner.isNullOrBlank()) header(props.userHeader, owner) }
            .body(body)
            .retrieve().body(JsonNode::class.java)
            ?: throw AgentOsCaseException("AgentOS returned no report for config-change $questionId")
    } catch (e: AgentOsCaseException) {
        throw e
    } catch (e: RestClientResponseException) {
        throw AgentOsCaseException("AgentOS ${e.statusCode.value()} on apply config-change $questionId: ${e.responseBodyAsString.take(300)}", e)
    } catch (e: Exception) {
        throw AgentOsCaseException("AgentOS unreachable on apply config-change $questionId: ${e.message}", e)
    }

    override fun rejectConfigChange(caseId: String, questionId: String, owner: String?, comment: String?) {
        try {
            val body = comment?.trim()?.takeIf { it.isNotEmpty() }?.let { mapOf("comment" to it) } ?: emptyMap<String, Any>()
            rest.post().uri("/api/cases/{caseId}/config-changes/{questionId}/reject", caseId, questionId)
                .contentType(MediaType.APPLICATION_JSON)
                .apply { if (!owner.isNullOrBlank()) header(props.userHeader, owner) }
                .body(body)
                .retrieve().toBodilessEntity()
        } catch (e: RestClientResponseException) {
            throw AgentOsCaseException("AgentOS ${e.statusCode.value()} on reject config-change $questionId: ${e.responseBodyAsString.take(300)}", e)
        } catch (e: Exception) {
            throw AgentOsCaseException("AgentOS unreachable on reject config-change $questionId: ${e.message}", e)
        }
    }

    private fun viewOf(n: JsonNode): CaseEventView {
        val rawType = n.path("type").asText("")
        val normalizedType = when (rawType.lowercase()) {
            "message", "messageevent" -> "MessageEvent"
            "status", "casestatusevent" -> "CaseStatusEvent"
            "agent_selected", "agentselectedevent" -> "AgentSelectedEvent"
            "agent_finished", "agentfinishedevent" -> "AgentFinishedEvent"
            "question", "questionevent" -> "QuestionEvent"
            "answer", "answerevent" -> "AnswerEvent"
            "tool_request", "toolrequestevent" -> "ToolRequestEvent"
            "tool_response", "toolresponseevent" -> "ToolResponseEvent"
            "pending_confirmation", "pendingconfirmationevent" -> "PendingConfirmationEvent"
            "confirmation_resolved", "confirmationresolvedevent" -> "ConfirmationResolvedEvent"
            "warn", "warnevent" -> "WarnEvent"
            "error", "errorevent" -> "ErrorEvent"
            else -> rawType
        }
        val options = n.path("options").takeIf { it.isArray }?.mapNotNull { it.textValue()?.takeIf(String::isNotBlank) }
            ?.takeIf { it.isNotEmpty() }
        val text = textOf(n.path("content"))
            .ifEmpty { textOf(n.path("output")) }
            .ifEmpty { n.path("question").asText("") }
            .ifEmpty { n.path("answer").asText("") }
            .ifEmpty { n.path("resultText").asText("") }
            .ifEmpty { n.path("message").asText("") }
        val structured = n.path("structuredOutput")
        val configChangeQuestionId = if (
            structured.isObject &&
            structured.path("schema").asText("") == AgentOsCases.CONFIG_CHANGE_SCHEMA
        ) {
            structured.path("questionId").textValue()?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        return CaseEventView(
            id = n.path("id").textValue(),
            type = normalizedType,
            role = n.path("actor").path("role").textValue()?.uppercase(),
            status = n.path("status").textValue()?.uppercase(),
            text = text,
            questionId = n.path("questionId").textValue(),
            agentName = n.path("agentName").textValue(),
            toolRequestId = n.path("toolRequestId").textValue(),
            toolName = n.path("toolName").textValue(),
            toolArgs = n.path("args").textValue() ?: n.path("inputJson").textValue(),
            toolSuccess = if (n.has("success")) n.path("success").asBoolean(true) else null,
            durationMs = if (n.has("durationMs") && !n.path("durationMs").isNull) n.path("durationMs").asLong() else null,
            timestamp = n.path("timestamp").textValue(),
            options = options,
            questionType = n.path("questionType").textValue()?.uppercase(),
            pendingEventId = n.path("pendingEventId").textValue(),
            confirmed = if (n.has("confirmed")) n.path("confirmed").asBoolean() else null,
            configChangeQuestionId = configChangeQuestionId,
            contextTokens = n.path("contextTokens").takeIf { it.isNumber }?.asLong(),
            contextWindow = n.path("contextWindow").takeIf { it.isNumber }?.asLong(),
        )
    }

    /** A message is a string, or a list of parts `{type, content}`: the texts are joined. */
    private fun textOf(content: JsonNode): String = when {
        content.isTextual -> content.asText()
        content.isArray -> content.joinToString("") { it.path("content").asText("") }
        else -> ""
    }
}
