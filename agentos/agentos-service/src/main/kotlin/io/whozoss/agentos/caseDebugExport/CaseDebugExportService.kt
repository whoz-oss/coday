package io.whozoss.agentos.caseDebugExport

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
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.StringNode
import java.time.Clock
import java.time.Instant
import java.util.UUID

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
 *
 * It carries nothing personal to the exporting user either, since the archive is meant to be sent to someone else:
 * prompts, instructions and integrations are resolved at the namespace and platform levels only, without any user's
 * own settings; only the tool list of an agent is resolved with the caller's access (names and schemas).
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

    /** An agent the events name: the config ids the runs carried (none for a selection only), and a namespace. */
    private class NamedAgent(
        val name: String,
        val namespaceId: UUID,
    ) {
        val configIds = LinkedHashSet<UUID>()
    }

    /** The agents of the archive, those that could not be put in it, and the configs of the first ones. */
    private class ExportedAgents(
        val entries: List<CaseDebugManifest.Agent>,
        val missing: List<CaseDebugManifest.MissingAgent>,
        val configs: List<AgentConfig>,
    )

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
        val configFiles = LinkedHashMap<String, ByteArray>()
        val agents = exportAgents(cases, caller, configFiles)
        val integrations = exportIntegrations(agents.configs, root.namespaceId, caller, configFiles)
        val anomalies = cases.flatMap { CaseDebugAnomalies.detect(it.case, it.events) }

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
                agents = agents.entries,
                missingAgents = agents.missing,
                integrations = integrations,
                anomalies = anomalies,
            )
        val readme = CaseDebugReadme.render(manifest).toByteArray()
        val entries =
            buildList {
                add(bytes(CaseDebugReadme.FILE_NAME, readme))
                add(bytes(CaseDebugManifest.FILE_NAME, json(manifest)))
                configFiles.forEach { (path, content) -> add(bytes(path, content)) }
                cases.forEach { exported -> addAll(caseEntries(exported)) }
            }
        logger.info {
            "Debug export of case ${root.id} by user ${caller.id}: ${cases.size} case(s), $omitted omitted, " +
                "${agents.entries.size} agent(s), ${agents.missing.size} missing, ${integrations.size} integration(s), " +
                "${anomalies.size} anomaly(ies)"
        }
        return CaseDebugExport(fileName = "agentos-case-${root.id.toString().take(8)}-debug.zip", entries = entries)
    }

    /**
     * The files of one case. Their content is only produced when the archive is written, one file at a time: the
     * events, which may be large (images), are never turned into one big text.
     */
    private fun caseEntries(exported: ExportedCase): List<CaseDebugExport.Entry> {
        val directory = exported.directory
        return listOf(
            CaseDebugExport.Entry("$directory/case.json") { it.write(json(exported.case)) },
            CaseDebugExport.Entry("$directory/${CaseDebugReadme.EVENTS_FILE}") { out ->
                val writer = objectMapper.writerFor(CaseEvent::class.java)
                exported.events.forEach { event ->
                    out.write(writer.writeValueAsBytes(event))
                    out.write('\n'.code)
                }
            },
            CaseDebugExport.Entry("$directory/${CaseDebugTimeline.FILE_NAME}") {
                it.write(CaseDebugTimeline.render(exported.case, exported.events).toByteArray())
            },
            CaseDebugExport.Entry("$directory/usage.json") { it.write(json(exported.usage)) },
        )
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
                    .filterVisibleIds(
                        caller.id.toString(),
                        EntityType.CASE,
                        descendants.map { it.id.toString() },
                        Action.READ,
                    ).mapTo(HashSet()) { UUID.fromString(it) }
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
     * Writes the config and the resolved definition of every agent that ran in [cases] and that [caller] may read, and
     * reports the others.
     *
     * An agent is looked up by the config id its runs carried. Only an agent never run (selected, or named by a
     * delegation into a sub-case left out) is looked up by name: a config deleted since the run is reported missing,
     * never replaced by another config that now has its name.
     */
    private suspend fun exportAgents(
        cases: List<ExportedCase>,
        caller: User,
        files: MutableMap<String, ByteArray>,
    ): ExportedAgents {
        val named = LinkedHashMap<String, NamedAgent>()
        cases.forEach { exported ->
            agentsOf(exported.events).forEach { (id, name) ->
                val agent = named.getOrPut(name) { NamedAgent(name, exported.case.namespaceId) }
                id?.let { agent.configIds += it }
            }
        }
        val found = LinkedHashMap<UUID, Pair<AgentConfig, UUID>>()
        val missing = mutableListOf<CaseDebugManifest.MissingAgent>()
        named.values.forEach { agent ->
            if (agent.configIds.isEmpty()) {
                val config =
                    agentConfigService.findByName(agent.namespaceId, agent.name)
                        ?: agentConfigService.findByName(null, agent.name)
                if (config == null) {
                    missing +=
                        CaseDebugManifest.MissingAgent(
                            agent.name,
                            null,
                            CaseDebugManifest.MissingAgent.Reason.NOT_FOUND,
                        )
                } else {
                    found.putIfAbsent(config.id, config to agent.namespaceId)
                }
            } else {
                agent.configIds.forEach { id ->
                    val config = agentConfigService.findById(id)
                    if (config == null) {
                        missing +=
                            CaseDebugManifest.MissingAgent(
                                agent.name,
                                id,
                                CaseDebugManifest.MissingAgent.Reason.NOT_FOUND,
                            )
                    } else {
                        found.putIfAbsent(config.id, config to agent.namespaceId)
                    }
                }
            }
        }
        val visible =
            if (caller.isAdmin) {
                found.keys
            } else {
                permissionService
                    .filterVisibleIds(
                        caller.id.toString(),
                        EntityType.AGENT_CONFIG,
                        found.keys.map { it.toString() },
                        Action.READ,
                    ).mapTo(HashSet()) { UUID.fromString(it) }
            }
        val (readable, hidden) = found.values.partition { (config, _) -> config.id in visible }
        hidden.forEach { (config, _) ->
            missing +=
                CaseDebugManifest.MissingAgent(
                    config.name,
                    config.id,
                    CaseDebugManifest.MissingAgent.Reason.NOT_READABLE,
                )
        }
        val names = FileNames()
        val entries =
            readable.map { (config, namespaceId) ->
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
                )
            }
        return ExportedAgents(entries, missing, readable.map { it.first })
    }

    /** The agents named in [events]: the config id when the event carries one, and the name. */
    private fun agentsOf(events: List<CaseEvent>): Set<Pair<UUID?, String>> =
        events
            .mapNotNull { event ->
                when (event) {
                    // The id of a selection may be derived from the name only: it is not a config id.
                    is AgentSelectedEvent -> null to event.agentName

                    is AgentRunningEvent -> event.agentId to event.agentName

                    is AgentFinishedEvent -> event.agentId to event.agentName

                    is SubCaseStartedEvent -> null to event.agentName

                    else -> null
                }
            }.toCollection(LinkedHashSet())

    /**
     * Resolves [config] as a run would get it now, in two parts. The prompt, the instructions and the model are
     * resolved without any user: with one, the instructions carry that person's name, email and bio, and the model
     * their own overlay. The tools are resolved with the access of [caller], since several are only granted to a user
     * (the namespace files, tools that need a user's credentials); only their names, descriptions and schemas are kept.
     */
    private suspend fun resolve(
        config: AgentConfig,
        namespaceId: UUID,
        caller: User,
    ): Result<CaseDebugResolvedAgent> =
        try {
            val definition = agentService.resolveDefinition(config.id, config.namespaceId ?: namespaceId, userId = null)
            val tools =
                try {
                    agentService.resolveDefinition(config.id, definition.namespaceId, caller.id).tools
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn { "Debug export: tools of agent '${config.name}' (${config.id}) not resolved for the caller: ${e.message}" }
                    definition.tools
                }
            Result.success(
                CaseDebugResolvedAgent(
                    resolvedFor =
                        "Resolved at export time in namespace ${definition.namespaceId}, without the case: the prompt, " +
                            "instructions and model without any user's own settings, the tools with the access of the " +
                            "exporting user. Case paths stay unresolved and case-only tools are missing.",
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
                        tools.map {
                            CaseDebugResolvedAgent.Tool(
                                name = it.name,
                                description = it.description,
                                inputSchema = schema(it.inputSchema),
                            )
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

    private fun schema(inputSchema: String): JsonNode =
        runCatching { objectMapper.readTree(inputSchema) }.getOrElse { StringNode(inputSchema) }

    /**
     * Writes the integrations used by [agents] (named by one of them, or granted to every agent) that [caller] may
     * read, as the namespace of the exported case resolves them without any user layer, credentials masked.
     */
    private fun exportIntegrations(
        agents: List<AgentConfig>,
        namespaceId: UUID,
        caller: User,
        files: MutableMap<String, ByteArray>,
    ): List<CaseDebugManifest.Integration> {
        if (agents.isEmpty()) return emptyList()
        val used = agents.flatMap { it.integrations?.keys.orEmpty() }.toSet()
        // No user: the user layer holds a person's own settings (often their tokens), not to be sent with the archive.
        val configs =
            integrationConfigService.findEffective(namespaceId, null).filter { it.name in used || it.autoGrant }
        val visible =
            if (caller.isAdmin) {
                configs.mapTo(HashSet()) { it.id }
            } else {
                permissionService
                    .filterVisibleIds(
                        caller.id.toString(),
                        EntityType.INTEGRATION_CONFIG,
                        configs.map { it.id.toString() },
                        Action.READ,
                    ).mapTo(HashSet()) { UUID.fromString(it) }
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

    private fun bytes(
        path: String,
        content: ByteArray,
    ) = CaseDebugExport.Entry(path) { it.write(content) }

    /** File names made from config names: lower case, dashes, and a number when two names give the same one. */
    private class FileNames {
        private val taken = HashSet<String>()

        fun next(name: String): String {
            val base =
                name
                    .lowercase()
                    .replace(Regex("[^a-z0-9]+"), "-")
                    .trim('-')
                    .ifEmpty { "unnamed" }
            var candidate = base
            var index = 2
            while (!taken.add(candidate)) candidate = "$base-${index++}"
            return candidate
        }
    }

    companion object : KLogging()
}
