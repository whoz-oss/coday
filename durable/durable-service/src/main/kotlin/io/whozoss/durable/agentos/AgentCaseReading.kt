package io.whozoss.durable.agentos

/**
 * Where an agent's turn stands in an AgentOS case, read from its events after the message durable posted (found by its [marker]). Pure: the
 * same rules as the failure analysis (`FailureDiagnosisService.analyse`), for the other places durable asks an agent something.
 *
 * - only the agent asked for may answer: AgentOS resolves an `@name` by prefix and falls back to the namespace default agent, so another
 *   selected agent makes the turn [Failed];
 * - the turn is over once the case went RUNNING then quiescent (IDLE, KILLED, ERROR) after the marker; only IDLE counts as an answer;
 * - a question the agent asked instead of answering, or no agent message, is [Failed]. The text is returned as is: the caller checks it.
 */
object AgentCaseReading {
    sealed interface Reading {
        /** No end of turn yet after the marker (or the marker is not in the case yet). */
        data object Running : Reading

        data class Answered(val text: String) : Reading

        data class Failed(val reason: String) : Reading
    }

    fun read(events: List<CaseEventView>, marker: String, agent: String): Reading {
        val at = events.indexOfLast { it.role == USER && marker in it.text }
        if (at < 0) return Reading.Running
        val tail = events.drop(at + 1)
        tail.filter { it.type == AGENT_SELECTED }.firstOrNull { !it.agentName.equals(agent, ignoreCase = true) }?.let {
            return Reading.Failed("AgentOS selected the agent '${it.agentName}' instead of '$agent': its answer is not used")
        }
        val lastRunning = tail.indexOfLast { it.type == CASE_STATUS && it.status == RUNNING }
        val ended = if (lastRunning >= 0) tail.drop(lastRunning + 1).lastOrNull { it.type == CASE_STATUS && it.status in QUIESCENT } else null
        ended ?: return Reading.Running
        if (ended.status != IDLE) return Reading.Failed("the case ended in ${ended.status}")
        if (tail.none { it.type == AGENT_SELECTED }) return Reading.Failed("no agent answered in the case")
        val answered = tail.filter { it.type == ANSWER }.mapNotNull { it.questionId }.toSet()
        if (tail.any { it.type == QUESTION && it.id !in answered }) return Reading.Failed("the agent asked a question instead of answering")
        val text = tail.lastOrNull { it.type == MESSAGE && it.role == AGENT && it.text.isNotBlank() }?.text
            ?: return Reading.Failed("the agent gave no answer")
        return Reading.Answered(text)
    }

    /** The agent messages of a case, newest first (a Factory step's case, read once the run is over). */
    fun agentMessages(events: List<CaseEventView>): List<String> =
        events.filter { it.type == MESSAGE && it.role == AGENT && it.text.isNotBlank() }.map { it.text }.reversed()

    /** Whether the message carrying [marker] is already in the case (a post whose outcome was unknown did land). */
    fun posted(events: List<CaseEventView>, marker: String): Boolean = events.any { it.role == USER && marker in it.text }

    private const val USER = "USER"
    private const val AGENT = "AGENT"
    private const val CASE_STATUS = "CaseStatusEvent"
    private const val AGENT_SELECTED = "AgentSelectedEvent"
    private const val MESSAGE = "MessageEvent"
    private const val QUESTION = "QuestionEvent"
    private const val ANSWER = "AnswerEvent"
    private const val RUNNING = "RUNNING"
    private const val IDLE = "IDLE"
    private val QUIESCENT = setOf("IDLE", "KILLED", "ERROR")
}
