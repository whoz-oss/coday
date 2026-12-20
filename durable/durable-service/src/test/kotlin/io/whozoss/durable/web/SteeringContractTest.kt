package io.whozoss.durable.web

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import org.springframework.core.io.ClassPathResource
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins the agent-facing HTTP contract: which operations exist, which can be bound to which agent, and that nothing
 * can stop, delete, cancel or resume a watch. Reads the real files, no Spring context.
 */
class SteeringContractTest {
    private val steeringOperations = setOf(
        "inspect_source", "propose_watch", "create_watch", "start_watch", "stop_watch", "update_watch", "update_watch_rules", "update_watch_feedback",
        "update_watch_workflow", "sweep_watch", "list_watches", "get_watch", "get_feedback_quality", "get_activity", "list_items", "get_item",
        "sequence_item", "attach_run", "reset_item_workflow", "resolve_item", "reopen_item",
        "dispatch_case", "get_dispatched_case",
    )
    private val sweepOperations = setOf("run_log_sweep", "record_pull_request", "send_activity_digest")

    private val yaml = YAMLMapper()

    private fun contract(): JsonNode = ClassPathResource("openapi/durable-agent-http-api.yaml").inputStream.use { yaml.readTree(it) }

    /** (method, path, operationId) of every operation of the contract. */
    private fun operations(): List<Triple<String, String, String>> = buildList {
        contract().path("paths").properties().forEach { (path, item) ->
            item.properties().forEach { (method, op) ->
                if (method in setOf("get", "post", "put", "patch", "delete")) add(Triple(method, path, op.path("operationId").asText()))
            }
        }
    }

    private fun repoFile(relative: String): File {
        // Gradle runs tests from the module directory (durable/durable-service).
        val candidates = listOf(File(relative), File("..").resolve(relative), File("../..").resolve(relative))
        return candidates.firstOrNull { it.exists() } ?: error("$relative not found from ${File(".").absoluteFile}")
    }

    @Test
    fun `the contract exposes exactly the sweep and the steering operations`() {
        assertEquals(sweepOperations + steeringOperations, operations().map { it.third }.toSet())
    }

    @Test
    fun `no operation can delete or purge, and no steering route is a DELETE, PUT or PATCH`() {
        val forbidden = Regex("(delete|remove|cancel|purge)", RegexOption.IGNORE_CASE)
        operations().forEach { (method, path, id) ->
            assertTrue(method in setOf("get", "post"), "$method $path ($id) is neither a read nor a post")
            assertTrue(!forbidden.containsMatchIn(id), "operation $id looks like a destructive delete / cancel")
            if (path.startsWith("/api/durable/steering/")) assertTrue(!forbidden.containsMatchIn(path), "route $path")
        }
    }

    @Test
    fun `the steering controller exposes only the documented steering handlers`() {
        val methods = SteeringController::class.java.declaredMethods.map { it.name }.toSet()
        assertEquals(
            setOf(
                "inspectSource", "proposeWatch", "createWatch", "startWatch", "stopWatch", "updateWatch", "updateWatchRules", "updateWatchFeedback",
                "updateWatchWorkflow", "sweepWatch", "listWatches", "getWatch", "getFeedbackQuality", "getActivity", "listItems", "getItem",
                "sequenceItem", "attachRun", "resetItemWorkflow", "resolveItem", "reopenItem",
                "dispatchCase", "getDispatchedCase",
            ),
            methods,
        )
        // The destructive handlers of the cockpit (delete / put) are not reachable through the steering prefix.
        val steeringPaths = operations().filter { it.second.startsWith("/api/durable/steering/") }
        assertEquals(steeringOperations, steeringPaths.map { it.third }.toSet())
    }

    @Test
    fun `a Factory executions watch needs no address, and the contract and the skill say so, with the optional workstream filter and no destination`() {
        val request = contract().path("components").path("schemas").path("WatchRequest")
        assertEquals(listOf("name", "namespaceId"), request.path("required").map { it.asText() }, "url is optional: Factory executions have none")
        assertTrue(request.path("properties").has("factoryWorkstream") && request.path("properties").has("url"))
        // The scope is derived by the service, never asked from the model.
        assertTrue(!request.path("properties").has("factoryScope"))
        val inspect = contract().path("paths").path("/api/durable/steering/sources/inspect").path("post")
            .path("requestBody").path("content").path("application/json").path("schema")
        assertEquals(listOf("namespaceId"), inspect.path("required").map { it.asText() })
        val destination = request.path("properties").path("destinationNamespaceId").path("description").asText()
        assertTrue("NOT used by FACTORY_RUNS" in destination, destination)

        val skill = repoFile("agentos-config/skills/coday-pilotage/SKILL.md").readText()
        assertTrue("factoryWorkstream" in skill && "never pass `destinationNamespaceId`" in skill, "the skill names the optional filter and forbids a destination")
        assertTrue("authorizes nobody" in skill && "does **not** limit which" in skill, "the skill says who decides, and that the host namespace is not the scope")
        assertTrue("paste the word" !in skill.lowercase() && "`destinationNamespaceId` when given" !in skill, "the former behaviours are gone from the skill")
    }

    @Test
    fun `the existing scheduled integration binds the sweep tools only, with no personal token binding`() {
        val integration = yaml.readTree(repoFile("agentos-config/integrations/CODAY_DURABLE.yaml"))
        val included = integration.path("parameters").path("includeOperations").map { it.asText() }.toSet()
        assertEquals(sweepOperations, included)
        assertEquals("CODAY_DURABLE", integration.path("name").asText())
        // The scheduled integration is not forced onto a personal token: no auth setting is bound by default.
        assertTrue(integration.path("authSettingName").isMissingNode, "CODAY_DURABLE must not bind a personal credential")
    }

    @Test
    fun `the steering integration is separate, steering tools only, bound to its own personal credential`() {
        val integration = yaml.readTree(repoFile("agentos-config/integrations/CODAY_DURABLE_STEERING.yaml"))
        val included = integration.path("parameters").path("includeOperations").map { it.asText() }.toSet()
        assertEquals(steeringOperations, included)
        assertEquals("CODAY_DURABLE_STEERING", integration.path("name").asText())
        assertEquals("CODAY_DURABLE_STEERING_TOKEN", integration.path("authSettingName").asText())
        assertTrue(included.none { it in sweepOperations })
    }

    @Test
    fun `the local variant of the steering integration binds no credential, and is otherwise the same integration`() {
        val secure = yaml.readTree(repoFile("agentos-config/integrations/CODAY_DURABLE_STEERING.yaml"))
        val local = yaml.readTree(repoFile("agentos-config/integrations/CODAY_DURABLE_STEERING.local.yaml"))
        assertEquals("CODAY_DURABLE_STEERING", local.path("name").asText())
        assertTrue(local.path("authSettingName").isMissingNode, "the local variant must not bind an Auth Setting")
        // Same ten tools: no stop / delete / cancel, nothing of the sweep integration.
        assertEquals(steeringOperations, local.path("parameters").path("includeOperations").map { it.asText() }.toSet())
        assertEquals(secure.path("parameters").path("includeOperations"), local.path("parameters").path("includeOperations"))
        assertEquals(secure.path("parameters").path("baseUrl"), local.path("parameters").path("baseUrl"))
        // The secure variant keeps its credential binding.
        assertEquals("CODAY_DURABLE_STEERING_TOKEN", secure.path("authSettingName").asText())
    }

    @Test
    fun `every operation of the contract is bound by exactly one of the two integrations`() {
        val sweep = yaml.readTree(repoFile("agentos-config/integrations/CODAY_DURABLE.yaml"))
            .path("parameters").path("includeOperations").map { it.asText() }
        val steering = yaml.readTree(repoFile("agentos-config/integrations/CODAY_DURABLE_STEERING.yaml"))
            .path("parameters").path("includeOperations").map { it.asText() }
        assertEquals(operations().map { it.third }.sorted(), (sweep + steering).sorted())
    }

    @Test
    fun `the scheduled agent is a LOOP agent with no LLM, calling run_log_sweep (and the weekly digest) only, and no steering tool`() {
        val durablay = yaml.readTree(repoFile("agentos-config/agents/Durablay.yaml"))
        assertEquals("LOOP", durablay.path("executionMode").asText())
        assertEquals("CODAY_DURABLE__run_log_sweep", durablay.path("loopConfig").path("search").path("tool").asText())
        assertTrue(durablay.path("loopConfig").path("act").isMissingNode, "no act: nothing is fanned out, so no CASE integration is needed")
        val tools = durablay.path("integrations").path("CODAY_DURABLE").map { it.asText() }.toSet()
        assertEquals(setOf("run_log_sweep", "send_activity_digest"), tools)
        assertTrue(tools.none { it in steeringOperations })
        assertTrue(durablay.path("integrations").path("CODAY_DURABLE_STEERING").isMissingNode)
        // The built-in grants of an agent that stays silent are opted out of: a LOOP agent uses none.
        listOf("CASE_FILE_EXCHANGE", "NAMESPACE_FILE_EXCHANGE", "QUERY_USER").forEach {
            assertTrue(durablay.path("integrations").has(it) && durablay.path("integrations").path(it).isEmpty, "$it is not opted out")
        }
    }

    @Test
    fun `the agent-executor tools are gone from the contract and from both copies of Durablay`() {
        val removed = setOf("record_ticket", "record_workflow", "skip_action", "complete_sweep")
        assertTrue(operations().none { it.third in removed })
        assertTrue(operations().none { it.second.contains("/incidents/") || it.second.endsWith("/complete") })
        assertTrue(contract().path("components").path("schemas").path("Action").isMissingNode)
        listOf("agentos-config/agents/Durablay.yaml", "../agents/Durablay.yaml").forEach { path ->
            val file = runCatching { repoFile(path) }.getOrNull() ?: return@forEach
            assertEquals("LOOP", yaml.readTree(file).path("executionMode").asText(), path)
        }
    }

    @Test
    fun `the general agent template binds the steering integration only, never the sweep one, never a stop`() {
        val template = yaml.readTree(repoFile("agentos-config/agents/CodayPilot.template.yaml"))
        assertTrue(template.path("integrations").path("CODAY_DURABLE").isMissingNode, "the sweep integration must not be bound")
        val tools = template.path("integrations").path("CODAY_DURABLE_STEERING").map { it.asText() }.toSet()
        assertEquals(steeringOperations, tools)
        assertEquals(listOf("coday-pilotage", "coday-durable-setup"), template.path("skillSelectors").map { it.asText() })
        // Factory: one-off start and reads only, no retry / cancel.
        val factory = template.path("integrations").path("FACTORY_WORKSTREAM").map { it.asText() }.toSet()
        assertTrue("start_workflow" in factory)
        assertTrue(factory.none { Regex("(cancel|stop|delete|retry)", RegexOption.IGNORE_CASE).containsMatchIn(it) }, "factory tools: $factory")
    }
}
