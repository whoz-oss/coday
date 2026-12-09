package io.whozoss.durable.support

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.durable.agentos.AgentOsCaseException
import io.whozoss.durable.agentos.AgentOsCases
import io.whozoss.durable.agentos.CaseEventView
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.tracker.DiagnosisTickets
import io.whozoss.durable.tracker.TicketCreation
import io.whozoss.durable.tracker.TicketLookup

/** How the fake AgentOS answers the post of a message. */
enum class PostMode {
    /** Stored, answered. */
    OK,

    /** Stored, then the answer is lost (timeout): the caller cannot tell. */
    LANDS_THEN_TIMEOUT,

    /** Never stored, and the answer is lost (timeout): the caller cannot tell either. */
    LOST_TIMEOUT,

    /** Refused before anything was stored (4xx). */
    REFUSED,
}

/**
 * A tiny stateful AgentOS behind [AgentOsCases], with the event shapes of the real one (`MessageEvent` with an actor role, `AgentSelectedEvent`,
 * `CaseStatusEvent` RUNNING then IDLE...). Case ids are chosen by the caller (idempotent open). Failures are injected, nothing is mocked away:
 * a test reads what AgentOS would hold (events, landed messages, kills).
 */
class FakeAgentOsCases(private val journal: MutableList<String> = mutableListOf()) : AgentOsCases {
    class Case(
        val namespaceId: String,
        val owner: String?,
        val parentCaseId: String? = null,
        val events: MutableList<CaseEventView> = mutableListOf(),
        var killed: Boolean = false,
    )

    val cases = linkedMapOf<String, Case>()

    /** The agents the namespace lists. */
    var agents = mutableListOf("Architect", "Archay")

    /** What AgentOS selects when the mention matches nothing. */
    var defaultAgent = "Archay"

    /** Forces the agent AgentOS selects (a fallback or a redirect), whatever the mention says. */
    var selectsAs: String? = null
    var listFails = false
    var eventsFail = false
    var postMode = PostMode.OK

    /** The next N creations fail with a refusal (a 5xx on a creation is safe to repeat: the id is ours). */
    var openFailures = 0

    /** Creations of these case ids are refused (a 5xx), whatever the counter says. */
    val openRefused = mutableSetOf<String>()
    val openCalls = mutableListOf<String>()
    val availabilityChecks = mutableListOf<String>()
    val postAttempts = mutableListOf<Pair<String, String>>()
    val kills = mutableListOf<String>()
    val configChangeViews = mutableMapOf<String, JsonNode>()
    val configChangeApplies = mutableListOf<Triple<String, String, Map<String, String>>>()
    val configChangeRejects = mutableListOf<Pair<String, String?>>()
    private val mapper = jacksonObjectMapper()
    private var counter = 0

    /** The messages that were really stored in a case. */
    fun landed(caseId: String): List<String> = cases[caseId]?.events.orEmpty().filter { it.type == "MessageEvent" && it.role == "USER" }.map { it.text }

    fun caseId(): String = cases.entries.lastOrNull { it.value.events.isNotEmpty() }?.key ?: cases.keys.last()

    private fun event(type: String, role: String? = null, status: String? = null, text: String = "", questionId: String? = null, agent: String? = null) =
        CaseEventView("e${++counter}", type, role, status, text, questionId, agent)

    override fun open(
        namespaceId: String,
        owner: String?,
        caseId: String,
        title: String,
        parentCaseId: String?,
        worktree: Boolean?,
    ) {
        openCalls += caseId
        if (caseId in openRefused) throw AgentOsCaseException("AgentOS 503 on the creation of the case")
        if (openFailures > 0) {
            openFailures--
            throw AgentOsCaseException("AgentOS 503 on the creation of the case")
        }
        val existing = cases[caseId]
        if (existing != null && !existing.namespaceId.equals(namespaceId, ignoreCase = true)) {
            throw AgentOsCaseException("AgentOS case $caseId exists in another namespace: refused")
        }
        if (existing == null) cases[caseId] = Case(namespaceId, owner, parentCaseId)
    }

    override fun agentAvailable(namespaceId: String, owner: String?, name: String): Boolean? {
        availabilityChecks += name
        if (listFails) return null
        return AgentOsCases.isUnambiguous(agents, name)
    }

    override fun post(caseId: String, owner: String?, content: String, answerToEventId: String?) {
        postAttempts += caseId to content
        when (postMode) {
            PostMode.REFUSED -> throw AgentOsCaseException("AgentOS 400 on the message", ambiguous = false)
            PostMode.LOST_TIMEOUT -> throw AgentOsCaseException("AgentOS gave no clear answer", ambiguous = true)
            PostMode.LANDS_THEN_TIMEOUT -> {
                land(caseId, content, answerToEventId)
                throw AgentOsCaseException("AgentOS gave no clear answer", ambiguous = true)
            }
            PostMode.OK -> land(caseId, content, answerToEventId)
        }
    }

    private fun land(caseId: String, content: String, answerToEventId: String? = null) {
        val case = cases[caseId] ?: throw AgentOsCaseException("AgentOS 404 on the message", ambiguous = false)
        journal += "post"
        if (answerToEventId != null) {
            case.events += CaseEventView(
                id = "e${++counter}",
                type = "AnswerEvent",
                role = "USER",
                text = content,
                questionId = answerToEventId,
            )
            case.events += event("CaseStatusEvent", status = "RUNNING")
            return
        }
        case.events += event("MessageEvent", role = "USER", text = content)
        val mention = Regex("^@([\\w-]+)").find(content.trim())?.groupValues?.get(1).orEmpty()
        // AgentOS: a prefix match among the agents, else the namespace default agent.
        val resolved = selectsAs ?: agents.firstOrNull { it.startsWith(mention, ignoreCase = true) } ?: defaultAgent
        case.events += event("AgentSelectedEvent", agent = resolved)
        case.events += event("CaseStatusEvent", status = "RUNNING")
    }

    /** The agent answers and the case goes back to IDLE. */
    fun respond(caseId: String, text: String) {
        val case = cases.getValue(caseId)
        case.events += event("MessageEvent", role = "AGENT", text = text)
        case.events += event("CaseStatusEvent", status = "IDLE")
    }

    /** The case ends without an answer (KILLED, ERROR). */
    fun end(caseId: String, status: String) {
        cases.getValue(caseId).events += event("CaseStatusEvent", status = status)
    }

    /** The agent asks the user something and stops (never answers it). */
    fun ask(caseId: String, question: String) {
        val case = cases.getValue(caseId)
        case.events += event("QuestionEvent", text = question)
        case.events += event("CaseStatusEvent", status = "IDLE")
    }

    override fun events(caseId: String, owner: String?): List<CaseEventView> {
        if (eventsFail) throw AgentOsCaseException("AgentOS 503 on the events")
        return cases[caseId]?.events?.toList() ?: throw AgentOsCaseException("AgentOS 404 on the events")
    }

    override fun kill(caseId: String, owner: String?) {
        kills += caseId
        cases[caseId]?.killed = true
    }

    override fun viewConfigChange(caseId: String, questionId: String, owner: String?): JsonNode? =
        configChangeViews[questionId]

    override fun applyConfigChange(
        caseId: String,
        questionId: String,
        owner: String?,
        expectedPlanHash: String,
        secrets: Map<String, String>,
    ): JsonNode {
        configChangeApplies += Triple(questionId, expectedPlanHash, secrets)
        cases[caseId]?.events?.add(
            CaseEventView(
                id = "e${++counter}",
                type = "AnswerEvent",
                role = "USER",
                text = "[AGENTOS_CONFIG change $questionId APPLIED]",
                questionId = questionId,
            ),
        )
        return mapper.readTree("""{"decision":"APPLIED","results":[],"answerPosted":true}""")
    }

    override fun rejectConfigChange(caseId: String, questionId: String, owner: String?, comment: String?) {
        configChangeRejects += questionId to comment
        cases[caseId]?.events?.add(
            CaseEventView(
                id = "e${++counter}",
                type = "AnswerEvent",
                role = "USER",
                text = "[AGENTOS_CONFIG change $questionId REJECTED]",
                questionId = questionId,
            ),
        )
    }
}

/** How the fake Jira answers the creation of a ticket. */
enum class CreateMode {
    OK,

    /** Refused before anything was created (an authorisation or a 4xx). */
    REFUSED,

    /** Created, then the answer is lost: the caller cannot tell. */
    UNKNOWN_LANDED,

    /** Not created, and the answer is lost: the caller cannot tell either. */
    UNKNOWN_LOST,
}

/**
 * A tiny stateful Jira behind [DiagnosisTickets]: tickets with their label, a search that only sees the ones the index knows ([lag] = an index
 * that is late, [index] = it caught up), and a creation whose outcome can be lost.
 */
class FakeDiagnosisTickets(private val journal: MutableList<String> = mutableListOf()) : DiagnosisTickets {
    class Issue(val key: String, val labels: List<String>, var visible: Boolean, val summary: String, val body: String)

    val issues = mutableListOf<Issue>()
    val finds = mutableListOf<String>()
    val creates = mutableListOf<List<String>>()
    var createMode = CreateMode.OK
    var searchFails = false
    var lag = false

    /** The index caught up: every ticket is found by its label. */
    fun index() = issues.forEach { it.visible = true }

    override fun find(watch: Watch, project: String, label: String): TicketLookup {
        finds += label
        if (searchFails) return TicketLookup.Unknown("Jira: the search failed")
        val found = issues.firstOrNull { it.visible && label in it.labels }
        return if (found != null) TicketLookup.Found(found.key) else TicketLookup.NotFound
    }

    override fun create(watch: Watch, project: String, summary: String, body: String, labels: List<String>): TicketCreation {
        creates += labels
        return when (createMode) {
            CreateMode.REFUSED -> TicketCreation.NotCreated("Jira: could not create (AUTHORIZATION_REQUIRED)")
            CreateMode.UNKNOWN_LOST -> TicketCreation.Unknown("Jira: timeout")
            CreateMode.UNKNOWN_LANDED -> {
                store(project, labels, summary, body)
                TicketCreation.Unknown("Jira: timeout")
            }
            CreateMode.OK -> TicketCreation.Created(store(project, labels, summary, body))
        }
    }

    private fun store(project: String, labels: List<String>, summary: String, body: String): String {
        journal += "jira-create"
        val key = "$project-${issues.size + 1}"
        issues += Issue(key, labels, visible = !lag, summary = summary, body = body)
        return key
    }
}
