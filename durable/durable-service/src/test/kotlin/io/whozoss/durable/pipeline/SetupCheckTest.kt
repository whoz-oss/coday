package io.whozoss.durable.pipeline

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.agentos.AgentOsAgentOption
import io.whozoss.durable.agentos.AgentOsDirectory
import io.whozoss.durable.agentos.AgentOsNamespaceOption
import io.whozoss.durable.agentos.AgentOsRefusal
import io.whozoss.durable.agentos.AppConnections
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import io.whozoss.durable.domain.DurableSettings
import io.whozoss.durable.domain.FeedbackRouting
import io.whozoss.durable.domain.FeedbackRoutingMode
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Sweep
import io.whozoss.durable.domain.SweepStatus
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.factory.FactoryWorkflowOption
import io.whozoss.durable.support.FakeFactory
import io.whozoss.durable.support.FakeJudge
import io.whozoss.durable.support.InMemoryIncidentRepository
import io.whozoss.durable.support.InMemorySweepRepository
import io.whozoss.durable.support.MutableClock
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SetupCheckTest {
    private val at = Instant.parse("2026-01-01T10:00:00Z")
    private val settings = DurableSettings(schedulerAgentConfigId = "cfg")

    private fun watch(kind: SourceKind, actions: WatchActions = WatchActions()) = Watch(
        id = "w1", name = "w", namespaceId = "ns", owner = "alice",
        origin = WatchOrigin(kind = kind),
        sources = listOf(WatchSource("s1", kind, "s", "q")),
        actions = actions, createdAt = at, updatedAt = at,
    )

    private fun ops(needs: SetupNeeds, integration: String) = needs.tools.filter { it.integration == integration }.map { it.anyOf.first() }

    @Test
    fun `a Jira watch in FIX needs the search, the comment, the Factory run and its workflow`() {
        val needs = SetupNeeds.of(watch(SourceKind.JIRA, WatchActions(mode = WatchMode.FIX, workflowType = "bug-fix")), settings)

        assertEquals(listOf("searchIssues", "getIssue", "addComment"), ops(needs, "ATLASSIAN_JIRA"))
        assertEquals(listOf("searchIssues", "searchAndReconsileIssuesUsingJql"), needs.tools.first().anyOf)
        assertEquals(listOf("start_workflow", "get_workflow"), ops(needs, "FACTORY_WORKSTREAM"))
        assertEquals(listOf("bug-fix"), needs.workflows)
        assertTrue(needs.judge)
        assertEquals(listOf("supervisor"), needs.agents.map { it.role })
    }

    @Test
    fun `a Jira watch in ALERT only reads, and a Slack channel adds the post`() {
        val needs = SetupNeeds.of(watch(SourceKind.JIRA, WatchActions(slackChannel = "C1")), settings)

        assertEquals(listOf("searchIssues", "getIssue"), ops(needs, "ATLASSIAN_JIRA"))
        assertEquals(listOf("postMessage"), ops(needs, "SLACK"))
        assertFalse(needs.judge)
        assertTrue(needs.workflows.isEmpty())
        assertTrue(needs.agents.isEmpty())
        assertFalse(needs.schedulerDiscovery)
    }

    @Test
    fun `a Slack feedback watch under ON needs the replies, the reaction, the architect, the bug analysis and the memory`() {
        val routing = FeedbackRouting(mode = FeedbackRoutingMode.ON, architectAgent = "FeedbackArchitect", memoryIntegration = "CODAY_MEMORY")
        val needs = SetupNeeds.of(watch(SourceKind.SLACK_CHANNEL, WatchActions(feedbackRouting = routing)), settings.copy(schedulerAgentConfigId = ""))

        assertEquals(listOf("conversationsHistory", "conversationsReplies", "postMessage", "reactionsAdd"), ops(needs, "SLACK"))
        assertEquals(5, ops(needs, "CODAY_MEMORY").size)
        assertEquals(listOf("bug-analysis"), needs.workflows)
        assertEquals("FeedbackArchitect", needs.agents.single { it.role == "architect" }.name)
        assertEquals(listOf("askChat"), ops(needs, "JEV"))
        assertTrue(needs.schedulerDiscovery)
        assertTrue(needs.readsSlack)
    }

    // ---------------------------------------------------------------------------------------------

    private val mapper = ObjectMapper()

    private class Connections(
        val statuses: Map<String, String>,
        val granted: Map<String, List<String>>,
        val fails: Boolean = false,
    ) : AppConnections {
        private val mapper = ObjectMapper()
        override fun list(namespaceId: String, owner: String?): JsonNode {
            if (fails) throw AgentOsRefusal(502, "down")
            return mapper.createArrayNode().apply { statuses.forEach { (k, v) -> addObject().put("integration", k).put("status", v) } }
        }
        override fun authorize(namespaceId: String, owner: String?, integration: String): JsonNode = mapper.createObjectNode()
        override fun tools(namespaceId: String, owner: String?, integration: String): JsonNode {
            val names = granted[integration] ?: throw AgentOsRefusal(403, "not granted")
            return mapper.createArrayNode().apply { names.forEach { addObject().put("name", "${integration}__$it") } }
        }
    }

    private class Agents(val names: List<String>) : AgentOsDirectory {
        override fun namespaces(owner: String?): List<AgentOsNamespaceOption> = emptyList()
        override fun agents(namespaceId: String, owner: String?): List<AgentOsAgentOption> = names.map { AgentOsAgentOption(it, it) }
    }

    private fun service(
        connections: AppConnections,
        agents: List<String> = listOf("Supervisor"),
        workflows: List<String> = listOf("bug-fix"),
        sweeps: InMemorySweepRepository = InMemorySweepRepository(),
        judgeEnabled: Boolean = true,
        properties: DurableProperties = DurableProperties(),
    ): SetupCheckService {
        val store = io.whozoss.durable.support.InMemorySettingsRepository().apply { save(this@SetupCheckTest.settings) }
        return SetupCheckService(
            DurableSettingsService(properties, store),
            connections,
            Agents(agents),
            FakeFactory().apply { registered = workflows.map { FactoryWorkflowOption(it, "1") } },
            FakeJudge(enabled = judgeEnabled),
            sweeps,
            InMemoryIncidentRepository(),
            MutableClock(at),
            properties,
        )
    }

    @Test
    fun `everything granted and present is ready`() {
        val connections = Connections(
            mapOf("ATLASSIAN_JIRA" to "CONNECTED", "FACTORY_WORKSTREAM" to "CONNECTED", "JEV" to "NOT_NEEDED"),
            mapOf(
                "ATLASSIAN_JIRA" to listOf("searchAndReconsileIssuesUsingJql", "getIssue", "addComment"),
                "FACTORY_WORKSTREAM" to listOf("start_workflow", "get_workflow"),
                "JEV" to listOf("askChat"),
            ),
        )
        val view = service(connections).check(watch(SourceKind.JIRA, WatchActions(mode = WatchMode.FIX)))

        assertTrue(view.ready, view.checks.toString())
        assertTrue(view.checks.all { it.state == CheckState.OK })
    }

    @Test
    fun `a missing grant gives the lines to paste, a missing connection says where to connect`() {
        val connections = Connections(
            mapOf("ATLASSIAN_JIRA" to "CONNECTED", "JEV" to "AUTHORIZATION_REQUIRED"),
            mapOf("ATLASSIAN_JIRA" to listOf("searchIssues"), "JEV" to listOf("askChat")),
        )
        val view = service(connections, properties = DurableProperties()).check(watch(SourceKind.JIRA, WatchActions(mode = WatchMode.TICKET)))

        val jira = view.checks.single { it.id == "integration:ATLASSIAN_JIRA" }
        assertEquals(CheckState.MISSING, jira.state)
        assertEquals("- ATLASSIAN_JIRA__getIssue\n- ATLASSIAN_JIRA__addComment", jira.copy)
        assertTrue(jira.fix!!.contains("agentos.apps.registrations"))
        val judge = view.checks.single { it.id == "integration:JEV" }
        assertEquals(CheckState.MISSING, judge.state)
        assertTrue(judge.fix!!.contains("Connections page"))
        assertEquals(2, view.problems)
    }

    @Test
    fun `an integration coday-durable is not granted at all, an unknown agent and workflow, a judge without model`() {
        val connections = Connections(mapOf("FACTORY_WORKSTREAM" to "CONNECTED"), mapOf("FACTORY_WORKSTREAM" to listOf("start_workflow", "get_workflow")))
        val view = service(connections, agents = listOf("Other"), workflows = listOf("x"), judgeEnabled = false)
            .check(watch(SourceKind.JIRA, WatchActions(mode = WatchMode.FIX)))

        val byId = view.checks.associateBy { it.id }
        assertEquals("- ATLASSIAN_JIRA__searchIssues\n- ATLASSIAN_JIRA__getIssue\n- ATLASSIAN_JIRA__addComment", byId.getValue("integration:ATLASSIAN_JIRA").copy)
        assertEquals(CheckState.MISSING, byId.getValue("agent:supervisor").state)
        assertEquals(CheckState.MISSING, byId.getValue("workflow:bug-fix").state)
        assertEquals(CheckState.MISSING, byId.getValue("judge").state)
    }

    @Test
    fun `a pinned workflow version is looked for as Factory lists it, type and version apart`() {
        val connections = Connections(
            mapOf("ATLASSIAN_JIRA" to "CONNECTED", "FACTORY_WORKSTREAM" to "CONNECTED", "JEV" to "NOT_NEEDED"),
            mapOf(
                "ATLASSIAN_JIRA" to listOf("searchIssues", "getIssue", "addComment"),
                "FACTORY_WORKSTREAM" to listOf("start_workflow", "get_workflow"),
                "JEV" to listOf("askChat"),
            ),
        )
        fun check(type: String) = service(connections, workflows = listOf("coday-ticket-delivery"))
            .check(watch(SourceKind.JIRA, WatchActions(mode = WatchMode.FIX, workflowType = type))).checks.single { it.id == "workflow:$type" }

        assertEquals(CheckState.OK, check("coday-ticket-delivery@1").state)
        assertEquals(CheckState.OK, check("coday-ticket-delivery").state)
        val other = check("coday-ticket-delivery@1.1.0")
        assertEquals(CheckState.MISSING, other.state)
        assertTrue(other.label.contains("version 1.1.0 not registered (Factory has 1)"), other.label)
    }

    @Test
    fun `no JEV integration says a model is not enough, and a judge with its own endpoint needs none`() {
        val connections = Connections(mapOf("FACTORY_WORKSTREAM" to "CONNECTED", "JEV" to "NOT_CONFIGURED"), mapOf("FACTORY_WORKSTREAM" to listOf("start_workflow", "get_workflow")))
        val w = watch(SourceKind.JIRA, WatchActions(mode = WatchMode.FIX))
        val jev = service(connections).check(w).checks.single { it.id == "integration:JEV" }
        assertEquals(CheckState.MISSING, jev.state)
        assertTrue(jev.fix!!.contains("an AgentOS model is not enough") && jev.fix!!.contains("Requesty"), jev.fix)

        val unloaded = Connections(mapOf("FACTORY_WORKSTREAM" to "CONNECTED", "JEV" to "NOT_NEEDED"), mapOf("FACTORY_WORKSTREAM" to listOf("start_workflow", "get_workflow"), "JEV" to emptyList()))
        val noTool = service(unloaded).check(w).checks.single { it.id == "integration:JEV" }
        assertTrue(noTool.label.contains("offers coday-durable none of its tools"), noTool.label)
        assertTrue(noTool.fix!!.contains("HTTP_API integration 'JEV'") && noTool.fix!!.contains("agentos.apps.registrations"), noTool.fix)

        val direct = DurableProperties(judge = DurableProperties.Judge(baseUrl = "https://router.requesty.ai/v1/chat/completions", apiKey = "k"))
        assertTrue(service(connections, properties = direct).check(w).checks.none { it.id == "integration:JEV" })
    }

    @Test
    fun `AgentOS unreachable is unknown, not missing`() {
        val view = service(Connections(emptyMap(), emptyMap(), fails = true), agents = emptyList(), workflows = emptyList())
            .check(watch(SourceKind.JIRA, WatchActions(mode = WatchMode.FIX)))

        assertTrue(view.checks.filter { it.id.startsWith("integration:") || it.id.startsWith("agent:") || it.id.startsWith("workflow:") }
            .all { it.state == CheckState.UNKNOWN }, view.checks.toString())
    }

    @Test
    fun `Slack tells its refusal at the last check, before that it is unknown`() {
        val connections = Connections(mapOf("SLACK" to "CONNECTED", "JEV" to "NOT_NEEDED"), mapOf("SLACK" to listOf("conversationsHistory"), "JEV" to listOf("askChat")))
        val sweeps = InMemorySweepRepository()
        val w = watch(SourceKind.SLACK_CHANNEL)

        assertEquals(CheckState.UNKNOWN, service(connections, sweeps = sweeps).check(w).checks.single { it.id == "slack" }.state)

        sweeps.save(Sweep("s", "w1", "20260101T1000", status = SweepStatus.FAILED, error = "Slack: could not read (not_in_channel): x", createdAt = at, updatedAt = at))
        val slack = service(connections, sweeps = sweeps).check(w).checks.single { it.id == "slack" }
        assertEquals(CheckState.MISSING, slack.state)
        assertNotNull(slack.fix).let { assertTrue(it.contains("/invite")) }
    }

    @Test
    fun `get_watch gives the problems to fix and what could not be checked, the agent tells them`() {
        val f = io.whozoss.durable.support.SteeringFixture()
        val connections = Connections(mapOf("ATLASSIAN_JIRA" to "CONNECTED"), mapOf("ATLASSIAN_JIRA" to listOf("searchIssues")))
        val check = SetupCheckService(
            DurableSettingsService(f.properties), connections, Agents(emptyList()), FakeFactory(), FakeJudge(),
            f.sweeps, f.incidents, MutableClock(at), f.properties,
        )
        val steering = SteeringService(f.watchService, f.access, f.incidents, f.sweeps, f.judge, f.properties, setupCheck = check)
        val id = f.service.createWatch("alice", f.request().copy(slackChannel = "C1")).id

        val setup = assertNotNull(steering.getWatch("alice", id).setup)

        assertFalse(setup.ready)
        assertEquals(listOf("integration:ATLASSIAN_JIRA", "integration:SLACK"), setup.problems.map { it.id })
        assertEquals("- ATLASSIAN_JIRA__getIssue", setup.problems.first().copy)
        assertTrue(setup.unknown.any { it.startsWith("Slack") })
        // Without the check (fixtures, a service that cannot ask), get_watch still answers.
        assertEquals(null, f.service.getWatch("alice", id).setup)
    }
}
