package io.whozoss.agentos.caseDebugExport

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.TextNode
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.configFile.agentFileModel
import io.whozoss.agentos.configFile.integrationFileModel
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.integrationConfig.IntegrationConfigService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseStartedEvent
import io.whozoss.agentos.usage.UsageRecord
import io.whozoss.agentos.usage.UsageRecordService
import io.whozoss.agentos.user.User
import kotlinx.coroutines.CancellationException
import mu.KLogging
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Service
import java.io.ByteArrayOutputStream
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Builds the debug export of a case: a ZIP archive with everything AgentOS stores about the case and the cases
 * delegated from it, so that someone without access to the database can investigate a failure and reproduce it.
 *
 * What it holds:
 * - `README.md` and `manifest.json`: the case tree, the anomalies found ([CaseDebugAnomalies]), the agents and
 *   integrations, and what the archive cannot tell;
 * - `cases/<case id>/`: for the exported case and each sub-case the user may read, the case itself (`case.json`), every
 *   stored event, complete (`events.jsonl`, one record per line, as the REST API serialises them), a readable
 *   timeline ([CaseDebugTimeline]) and the usage records (`usage.json`);
 * - `agents/<agent>.resolved.json`: for each agent that ran, the prompt, model and tool schemas a run is given now;
 * - `config/agents/`, `config/integrations/`: those agents and the integrations they use, in the namespace file
 *   format, credentials masked ([redactCredentials]).
 *
 * It shows nothing the exporting user cannot already read: sub-cases, agents and integrations are kept only when the
 * user may READ them, the same rule as their own endpoints (a platform admin reads everything, as in
 * [io.whozoss.agentos.caseEvent.CaseEventRestController]). The READ on the exported case is checked by the controller.
 */
@Service
class CaseDebugExportService(
    private val caseService: CaseService,
    private val caseRepository: CaseRepository,
    private val caseEventService: CaseEventService,
    private val usageRecordService: UsageRecordService,
    private val agentConfigService: AgentConfigService,
    private val agentService: AgentService,
    private val integrationConfigService: IntegrationConfigService,
    private val permissionService: PermissionService,
    private val objectMapper: ObjectMapper,
    @Qualifier("yamlExportMapper") private val yamlExportMapper: ObjectMapper,
    private val clock: Clock,
) {
    /** One exported case with what was read for it. */
    private class ExportedCase(
        val case: Case,
        val depth: Int,
        val events: List<CaseEvent>,
        val usage: List<UsageRecord>,
    ) {
        val directory = "cases/${case.id}"
    }

    suspend fun export(
        caseId: UUID,
        caller: User,
    ): CaseDebugExport {
        val root = caseService.findById(caseId) ?: throw ResourceNotFoundException("Case not found: $caseId")
        val (tree, omitted) = readableTree(root, caller)
        val cases =
            tree.map { (case, depth) ->
                ExportedCase(
                    case = case,
                    depth = depth,
                    events = caseEventService.findByParent(case.id),
                    usage = usageRecordService.findByCaseId(case.id),
                )
            }
        val files = LinkedHashMap<String, ByteArray>()
        val agents = exportAgents(cases, caller, files)
        val integrations = exportIntegrations(agents.map { it.second }, cases.first().case.namespaceId, caller, files)
        val anomalies = cases.flatMap { CaseDebugAnomalies.detect(it.case, it.events) }

        cases.forEach { exported ->
            files["${exported.directory}/case.json"] = json(exported.case)
            files["${exported.directory}/${CaseDebugReadme.EVENTS_FILE}"] = jsonLines(exported.events)
            files["${exported.directory}/${CaseDebugTimeline.FILE_NAME}"] =
                CaseDebugTimeline.render(exported.case, exported.events).toByteArray()
            files["${exported.directory}/usage.json"] = json(exported.usage)
        }
        val manifest =
            CaseDebugManifest(
                exportedAt = Instant.now(clock),
                exportedBy = caller.id,
                agentosVersion = CaseDebugExportService::class.java.`package`?.implementationVersion,
                rootCaseId = root.id,
                cases =
                    cases.map {
                        CaseDebugManifest.Case(
                            id = it.case.id,
                            parentCaseId = it.case.parentCaseId,
                            title = it.case.title,
                            status = it.case.status,
                            namespaceId = it.case.namespaceId,
                            depth = it.depth,
                            directory = it.directory,
                            eventCount = it.events.size,
                            usageRecordCount = it.usage.size,
                        )
                    },
                omittedSubCases = omitted,
                agents = agents.map { it.first },
                integrations = integrations,
                anomalies = anomalies,
            )
        val archive =
            linkedMapOf(
                CaseDebugReadme.FILE_NAME to CaseDebugReadme.render(manifest).toByteArray(),
                CaseDebugManifest.FILE_NAME to json(manifest),
            ) + files
        logger.info {
            "Debug export of case ${root.id} by user ${caller.id}: ${cases.size} case(s), $omitted omitted, " +
                "${agents.size} agent(s), ${integrations.size} integration(s), ${anomalies.size} anomaly(ies)"
        }
        return CaseDebugExport(fileName = "agentos-case-${root.id.toString().take(8)}-debug.zip", content = zip(archive))
    }

    /**
     * The exported case and, depth first, the sub-cases below it that [caller] may read, each with its depth; and how
     * many were left out. A sub-case the caller may not read is left out with everything below it.
     */
    private fun readableTree(
        root: Case,
        caller: User,
    ): Pair<List<Pair<Case, Int>>, Int> {
        val descendants = caseRepository.findDescendants(root.id)
        val readable =
            if (caller.isAdmin) {
                descendants.mapTo(HashSet()) { it.id }
            } else {
                permissionService
                    .filterVisibleIds(caller.id.toString(), EntityType.CASE, descendants.map { it.id.toString() }, Action.READ)
                    .mapTo(HashSet()) { UUID.fromString(it) }
            }
        val children =
            descendants
                .filter { it.parentCaseId != null }
                .groupBy { it.parentCaseId!! }
                .mapValues { (_, list) -> list.sortedBy { it.metadata.created } }
        val tree = mutableListOf<Pair<Case, Int>>()

        fun visit(
            case: Case,
            depth: Int,
        ) {
            tree += case to depth
            children[case.id].orEmpty().filter { it.id in readable }.forEach { visit(it, depth + 1) }
        }
        visit(root, 0)
        return tree to (descendants.size - (tree.size - 1))
    }

    /**
     * Writes the config and the resolved definition of every agent that ran in [cases] and that [caller] may read.
     * Returns, for each, its manifest entry and its config.
     */
    private suspend fun exportAgents(
        cases: List<ExportedCase>,
        caller: User,
        files: MutableMap<String, ByteArray>,
    ): List<Pair<CaseDebugManifest.Agent, AgentConfig>> {
        val found = LinkedHashMap<UUID, Pair<AgentConfig, UUID>>()
        cases.forEach { exported ->
            val namespaceId = exported.case.namespaceId
            agentsOf(exported.events).forEach { (id, name) ->
                val config =
                    id?.let { agentConfigService.findById(it) }
                        ?: agentConfigService.findByName(namespaceId, name)
                        ?: agentConfigService.findByName(null, name)
                if (config != null) found.putIfAbsent(config.id, config to namespaceId)
            }
        }
        val visible =
            if (caller.isAdmin) {
                found.keys
            } else {
                permissionService
                    .filterVisibleIds(caller.id.toString(), EntityType.AGENT_CONFIG, found.keys.map { it.toString() }, Action.READ)
                    .mapTo(HashSet()) { UUID.fromString(it) }
            }
        val names = FileNames()
        return found.values.filter { (config, _) -> config.id in visible }.map { (config, namespaceId) ->
            val slug = names.next(config.name)
            val configFile = "config/agents/$slug.yaml"
            files[configFile] = yamlExportMapper.writeValueAsBytes(agentFileModel(config))
            val resolution = resolve(config, namespaceId, caller)
            val resolvedFile =
                resolution.getOrNull()?.let { resolved ->
                    "agents/$slug.resolved.json".also { files[it] = json(resolved) }
                }
            CaseDebugManifest.Agent(
                name = config.name,
                agentConfigId = config.id,
                platformLevel = config.namespaceId == null,
                configFile = configFile,
                resolvedFile = resolvedFile,
                resolutionError = resolution.exceptionOrNull()?.let { it.message ?: it::class.simpleName },
            ) to config
        }
    }

    /** The agents named in [events]: the config id when the event carries one, and the name. */
    private fun agentsOf(events: List<CaseEvent>): Set<Pair<UUID?, String>> =
        events
            .mapNotNull { event ->
                when (event) {
                    // The id of a selection may be derived from the name only: the name decides.
                    is AgentSelectedEvent -> null to event.agentName
                    is AgentRunningEvent -> event.agentId to event.agentName
                    is AgentFinishedEvent -> event.agentId to event.agentName
                    is SubCaseStartedEvent -> null to event.agentName
                    else -> null
                }
            }.toCollection(LinkedHashSet())

    private suspend fun resolve(
        config: AgentConfig,
        namespaceId: UUID,
        caller: User,
    ): Result<CaseDebugResolvedAgent> =
        try {
            val definition = agentService.resolveDefinition(config.id, config.namespaceId ?: namespaceId, caller.id)
            Result.success(
                CaseDebugResolvedAgent(
                    resolvedFor =
                        "Resolved at export time for the exporting user, in namespace ${definition.namespaceId}, " +
                            "without the case: case paths stay unresolved and case-only tools may be missing.",
                    agentConfigId = definition.agentConfigId,
                    name = definition.name,
                    namespaceId = definition.namespaceId,
                    executionMode = definition.executionMode,
                    model = definition.resolvedModelApiName,
                    provider = definition.resolvedProviderName,
                    maxToolRounds = definition.maxToolRounds,
                    systemPrompt = definition.systemPrompt,
                    instructions = definition.instructions,
                    tools =
                        definition.tools.map {
                            CaseDebugResolvedAgent.Tool(name = it.name, description = it.description, inputSchema = schema(it.inputSchema))
                        },
                    skills = definition.skills.map { it.name },
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn { "Debug export: agent '${config.name}' (${config.id}) could not be resolved: ${e.message}" }
            Result.failure(e)
        }

    private fun schema(inputSchema: String): JsonNode = runCatching { objectMapper.readTree(inputSchema) }.getOrElse { TextNode(inputSchema) }

    /**
     * Writes the integrations used by [agents] (named by one of them, or granted to every agent) that [caller] may
     * read, as the namespace of the exported case resolves them for the caller, with their credentials masked.
     */
    private fun exportIntegrations(
        agents: List<AgentConfig>,
        namespaceId: UUID,
        caller: User,
        files: MutableMap<String, ByteArray>,
    ): List<CaseDebugManifest.Integration> {
        if (agents.isEmpty()) return emptyList()
        val used = agents.flatMap { it.integrations?.keys.orEmpty() }.toSet()
        val configs = integrationConfigService.findEffective(namespaceId, caller.id).filter { it.name in used || it.autoGrant }
        val visible =
            if (caller.isAdmin) {
                configs.mapTo(HashSet()) { it.id }
            } else {
                permissionService
                    .filterVisibleIds(caller.id.toString(), EntityType.INTEGRATION_CONFIG, configs.map { it.id.toString() }, Action.READ)
                    .mapTo(HashSet()) { UUID.fromString(it) }
            }
        val names = FileNames()
        return configs.filter { it.id in visible }.map { config ->
            val (parameters, redacted) = redactCredentials(config.parameters)
            val file = "config/integrations/${names.next(config.name)}.yaml"
            files[file] = yamlExportMapper.writeValueAsBytes(integrationFileModel(config.copy(parameters = parameters)))
            CaseDebugManifest.Integration(
                name = config.name,
                integrationType = config.integrationType,
                file = file,
                redactedParameters = redacted,
            )
        }
    }

    private fun json(value: Any): ByteArray = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(value)

    /** One compact JSON record per line, typed like the REST API ([CaseEvent] carries its own `type`). */
    private fun jsonLines(events: List<CaseEvent>): ByteArray {
        val writer = objectMapper.writerFor(CaseEvent::class.java)
        return events.joinToString("") { writer.writeValueAsString(it) + "\n" }.toByteArray()
    }

    private fun zip(entries: Map<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            entries.forEach { (path, content) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    /** File names made from config names: lower case, dashes, and a number when two names give the same one. */
    private class FileNames {
        private val taken = HashSet<String>()

        fun next(name: String): String {
            val base = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "unnamed" }
            var candidate = base
            var index = 2
            while (!taken.add(candidate)) candidate = "$base-${index++}"
            return candidate
        }
    }

    companion object : KLogging()
}
