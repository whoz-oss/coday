package io.whozoss.agentos.casePlugin

import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.effectiveConversation
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import org.springframework.stereotype.Service
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** Where the confirmation of a message stands. [questionId] is the question that was answered, when there is one. */
data class CaseMessageConfirmation(
    val status: Status,
    val questionId: UUID? = null,
) {
    enum class Status { NONE, CONFIRMED, DECLINED }
}

/**
 * The confirmation that `SendCaseMessage` asks of the user for every message to another case, and its check.
 *
 * An agent that writes in another case is steered by what it reads, so the user, and nothing the agent controls,
 * decides each time. The tool suspends the run on a question to the user, written by [question] (a fixed template, no
 * LLM involved, showing the exact text), and the agent then calls the tool again with the same arguments. That call
 * sends only when the history of the run case ([askedInCaseId], the case the tool runs in) holds, in this order: a
 * proposal frozen by a `SendCaseMessage` call for exactly the same user, target, agent and text, the question that
 * proposal announces, addressed to the user, and the user's answer [CaseMessageOptions.CONFIRM]. Any other answer
 * declines the message. The confirmation is single use (a successful `SendCaseMessage` response after the answer
 * closes it), valid for [CONFIRMATION_TTL], and ends when the user posts a message that starts an agent turn.
 *
 * It is the protocol of `ShareCase` for guests ([CaseSharingService]), with the same trust assumption: only the service
 * writes `ToolResponseEvent`s and `QuestionEvent`s, no API lets a client write events, and only in-service tools raise
 * the interrupt that records them, so a proposal read back from the history is trusted when it comes from this tool and
 * its question follows it. Reading the history is a pure read: it writes no event. Unlike the generic tool
 * confirmation of [io.whozoss.agentos.sdk.tool.StandardTool.getConfirmationMode], which only the advanced agent honours,
 * this one holds for every agent that can call the tool.
 */
@Service
class CaseMessageConfirmationService(
    private val caseEventService: CaseEventService,
    private val clock: Clock,
) {
    /** The proposal to freeze for [text] (already trimmed), asked in [askedInCaseId]. */
    fun proposal(
        askedInCaseId: UUID,
        callerUserId: UUID,
        targetCaseId: UUID,
        agentName: String?,
        text: String,
    ): CaseMessageProposal =
        CaseMessageProposal(
            questionId = UUID.randomUUID(),
            askedInCaseId = askedInCaseId,
            callerUserId = callerUserId,
            targetCaseId = targetCaseId,
            agentName = agentName,
            textSha256 = sha256(text),
            createdAtEpochMillis = clock.millis(),
        )

    /** The question shown to the user: a fixed template with the exact text, no LLM involved. */
    fun question(
        target: Case,
        agentName: String?,
        text: String,
    ): String {
        val effect =
            when (agentName) {
                null -> "It will be left as a note: the people of that case will read it, and no agent will start."
                else -> "The agent $agentName of that case will work on it, and the people of that case will read it."
            }
        return "Send this message to the case \"${target.title.oneLine().cutTo(MAX_TITLE_CHARS)}\" (${CaseReference.of(target.id)})?\n\n" +
            "$effect\n\nMessage:\n\"\"\"\n$text\n\"\"\"\n\n" +
            "Choose \"${CaseMessageOptions.CONFIRM}\" to send it, or \"${CaseMessageOptions.CANCEL}\" to send nothing."
    }

    /**
     * Where the confirmation of [callerUserId] stands in the history of [askedInCaseId], for exactly this message.
     * A pure read.
     *
     * 1. The proposal: the last `SendCaseMessage` response whose structuredOutput is a proposal of this schema, asked
     *    in this case, for this user, target, agent and text.
     * 2. The question it announces, after it, addressed to the user.
     * 3. The first answer to that question given by the user (only the addressee's answer counts).
     * 4. Still current: no message of the user that starts an agent turn and no successful `SendCaseMessage` response
     *    after the answer, and the proposal is not older than [CONFIRMATION_TTL].
     *
     * Anything missing or no longer current is [CaseMessageConfirmation.Status.NONE]. Otherwise [CaseMessageOptions.CONFIRM]
     * confirms, and any other answer declines.
     */
    fun confirmation(
        askedInCaseId: UUID,
        callerUserId: UUID,
        targetCaseId: UUID,
        agentName: String?,
        text: String,
    ): CaseMessageConfirmation {
        val events = caseEventService.findByParent(askedInCaseId).effectiveConversation()
        val wanted = Wanted(askedInCaseId, callerUserId, targetCaseId, agentName, sha256(text))

        val found = events.withIndex().lastOrNull { (_, event) -> readProposal(event, wanted) != null }
        val proposal = found?.let { readProposal(it.value, wanted) }
        val proposalIndex = found?.index ?: -1
        val questionIndex =
            proposal
                ?.let { p -> events.indexOfFirst { it is QuestionEvent && it.id == p.questionId && it.userId == callerUserId } }
                ?.takeIf { it > proposalIndex }
        val answered =
            questionIndex?.let { q ->
                events.withIndex().firstOrNull { (index, event) ->
                    index > q &&
                        event is AnswerEvent &&
                        event.questionId == proposal?.questionId &&
                        event.actor.id == callerUserId.toString()
                }
            }
        val answer = answered?.value as? AnswerEvent

        return when {
            proposal == null || answered == null || answer == null -> CaseMessageConfirmation(CaseMessageConfirmation.Status.NONE)
            isNoLongerCurrent(events.drop(answered.index + 1), proposal) -> CaseMessageConfirmation(CaseMessageConfirmation.Status.NONE)
            answer.answer.trim().equals(CaseMessageOptions.CONFIRM, ignoreCase = true) ->
                CaseMessageConfirmation(CaseMessageConfirmation.Status.CONFIRMED, proposal.questionId)
            else -> CaseMessageConfirmation(CaseMessageConfirmation.Status.DECLINED, proposal.questionId)
        }
    }

    private data class Wanted(
        val askedInCaseId: UUID,
        val callerUserId: UUID,
        val targetCaseId: UUID,
        val agentName: String?,
        val textSha256: String,
    )

    /** The proposal frozen by [event], when it is a `SendCaseMessage` response for exactly [wanted]. */
    private fun readProposal(
        event: CaseEvent,
        wanted: Wanted,
    ): CaseMessageProposal? =
        (event as? ToolResponseEvent)
            ?.takeIf { isSendCaseMessageTool(it.toolName) }
            ?.structuredOutput
            ?.let { json -> runCatching { objectMapper.treeToValue(json, CaseMessageProposal::class.java) }.getOrNull() }
            ?.takeIf {
                it.schema == CASE_MESSAGE_SCHEMA &&
                    it.askedInCaseId == wanted.askedInCaseId &&
                    it.callerUserId == wanted.callerUserId &&
                    it.targetCaseId == wanted.targetCaseId &&
                    it.agentName == wanted.agentName &&
                    it.textSha256 == wanted.textSha256
            }

    /** Whether a confirmation is spent: [afterAnswer] holds a turn started by the user or a sent message, or it is too old. */
    private fun isNoLongerCurrent(
        afterAnswer: List<CaseEvent>,
        proposal: CaseMessageProposal,
    ): Boolean =
        afterAnswer.any { it is MessageEvent && it.actor.role == ActorRole.USER && it.startsAgentTurn } ||
            afterAnswer.any { it is ToolResponseEvent && it.success && isSendCaseMessageTool(it.toolName) } ||
            clock.millis() - proposal.createdAtEpochMillis > CONFIRMATION_TTL.toMillis()

    private fun isSendCaseMessageTool(toolName: String): Boolean =
        toolName == SendCaseMessageTool.TOOL_NAME || toolName.endsWith("__${SendCaseMessageTool.TOOL_NAME}")

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    companion object {
        /** How long an answer of the user holds, as for the guests of `ShareCase`. */
        val CONFIRMATION_TTL: Duration = Duration.ofMinutes(30)

        private const val MAX_TITLE_CHARS = 80
        private val objectMapper = jacksonObjectMapper()
    }
}
