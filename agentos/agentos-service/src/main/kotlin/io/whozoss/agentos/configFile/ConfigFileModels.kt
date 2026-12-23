package io.whozoss.agentos.configFile

import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.FilesystemAgentConfigRepository
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.plugin.filesystem.FilesystemEntityKind
import io.whozoss.agentos.plugin.filesystem.tokenizeConfigPath
import io.whozoss.agentos.prompt.FilesystemPromptRepository
import io.whozoss.agentos.prompt.Prompt
import io.whozoss.agentos.prompt.PromptParameter
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.skill.Skill
import tools.jackson.databind.ObjectMapper


/*
 * What a config looks like in its file under a namespace's `configPath`: one model per kind, shared by
 * the YAML exports and by the comparison between a file and the database copy that masks it, so that
 * both always agree.
 *
 * Each model holds only the fields its filesystem repository reads, built explicitly with `buildMap`
 * so that null, blank and empty values are omitted without a mapper-level inclusion policy. Doing it
 * here keeps the filtering out of nested values that must survive verbatim: the `integrations` map of
 * an agent (a null value means all tools of the integration, an empty list an explicit opt-out) and the
 * empty `defaultValue` of a prompt parameter (a free-form optional parameter).
 */

/**
 * The file model of an agent, read by [FilesystemAgentConfigRepository].
 *
 * Scope fields (`id`, `namespaceId`, `enabled`, `externalMetadata`) are persistence artefacts with no
 * meaning in a file. The mode is written as `executionMode`, and only when it is not the default
 * `SIMPLE`: the legacy `advancedExecution` flag resolves to it.
 *
 * `docs` are written as stored: absolute paths, resolved by the repository against the agent's file.
 * The comparison with a file leaves them out (see [AGENT_FILE_ONLY_KEYS]).
 *
 * [orderOf] is the agent read from that file. The integrations, sub-agents and skill selectors of
 * [entity] are written in the order the file gives them, the ones the file lacks last: the agent form
 * rebuilds them in its own order, which AgentOS ignores, so neither the differences nor a write show a
 * move that nobody made.
 */
internal fun agentFileModel(
    entity: AgentConfig,
    orderOf: AgentConfig? = null,
): Map<String, Any?> =
    buildMap {
        put("name", entity.name)
        entity.description?.takeIf { it.isNotBlank() }?.let { put("description", it) }
        entity.instructions?.takeIf { it.isNotBlank() }?.let { put("instructions", it) }
        entity.modelName?.takeIf { it.isNotBlank() }?.let { put("modelName", it) }
        entity.resolvedExecutionMode.takeIf { it != ExecutionMode.SIMPLE }?.let { put("executionMode", it.name) }
        entity.integrations?.takeIf { it.isNotEmpty() }?.let { put("integrations", it.inKeyOrderOf(orderOf?.integrations)) }
        entity.subAgents?.takeIf { it.isNotEmpty() }?.let { put("subAgents", it.inOrderOf(orderOf?.subAgents)) }
        entity.delegationModels?.takeIf { it.isNotEmpty() }?.let { put("delegationModels", it) }
        entity.delegationTimeoutSeconds?.let { put("delegationTimeoutSeconds", it) }
        entity.docs?.takeIf { it.isNotEmpty() }?.let { put("docs", it) }
        entity.skillSelectors?.takeIf { it.isNotEmpty() }?.let { put("skillSelectors", it.inOrderOf(orderOf?.skillSelectors)) }
        entity.loopConfig?.let { put("loopConfig", it) }
    }

/** This list with the items of [reference] first, in its order, then the others in their own order. */
private fun <T> List<T>.inOrderOf(reference: List<T>?): List<T> {
    if (reference.isNullOrEmpty()) return this
    val rank = HashMap<T, Int>()
    reference.forEachIndexed { index, item -> rank.putIfAbsent(item, index) }
    return sortedBy { rank[it] ?: Int.MAX_VALUE }
}

/** This map with the keys of [reference] first, in its order, then the others in their own order. */
private fun <V> Map<String, V>.inKeyOrderOf(reference: Map<String, *>?): Map<String, V> =
    if (reference.isNullOrEmpty()) this else keys.toList().inOrderOf(reference.keys.toList()).associateWith { getValue(it) }

/**
 * The file model of an integration, read by
 * [io.whozoss.agentos.integrationConfig.FilesystemIntegrationConfigRepository].
 *
 * `parameters` is a JSON tree the YAML mapper writes natively. When [configPath] is given (the model is
 * rendered for a namespace), every occurrence of it goes back to the `{{NAMESPACE_CONFIG_PATH}}` token
 * a run resolves, so a database copy that spells the path out compares equal to a file that uses the
 * token, and is written back with it. `autoGrant` is only written when set: `false` is the default.
 */
internal fun integrationFileModel(
    entity: IntegrationConfig,
    configPath: String? = null,
): Map<String, Any?> =
    buildMap {
        put("name", entity.name)
        put("integrationType", entity.integrationType)
        entity.description?.takeIf { it.isNotBlank() }?.let { put("description", it) }
        entity.parameters?.let { put("parameters", if (configPath == null) it else tokenizeConfigPath(it, configPath)) }
        entity.authSettingName?.takeIf { it.isNotBlank() }?.let { put("authSettingName", it) }
        entity.environmentName?.let { put("environmentName", it) }
        if (entity.autoGrant) put("autoGrant", true)
    }

/**
 * The file model of a prompt, read by [FilesystemPromptRepository]: `name`, `description`, `content`,
 * `parameters`. Scope metadata, `externalMetadata`, `title`, `sourceLanguage` and translations have no
 * place in it.
 *
 * **`agentConfigId` is left out even when set**: a file prompt cannot target an agent (see
 * [FilesystemPromptRepository]), and the raw id would mean nothing outside this database. The targeting
 * can be kept by starting the content with `@agentName`, which
 * [io.whozoss.agentos.caseFlow.CaseServiceImpl] resolves when the prompt is expanded.
 */
internal fun promptFileModel(entity: Prompt): Map<String, Any?> =
    buildMap {
        put("name", entity.name)
        entity.description?.takeIf { it.isNotBlank() }?.let { put("description", it) }
        put("content", entity.content)
        entity.parameters.takeIf { it.isNotEmpty() }?.let { params -> put("parameters", params.map { it.fileModel() }) }
    }

private fun PromptParameter.fileModel(): Map<String, Any?> =
    buildMap {
        put("name", name)
        description?.takeIf { it.isNotBlank() }?.let { put("description", it) }
        put("defaultValue", defaultValue)
    }

/**
 * What of [entity] its file cannot hold, in words for the user. Its translations are not listed: they are
 * a cache, translated again from the content when needed.
 */
internal fun promptFileLosses(entity: Prompt): List<String> =
    listOfNotNull(
        entity.agentConfigId?.let {
            "A prompt file cannot target an agent: start its content with @agentName to keep the targeting."
        },
        entity.title
            ?.takeIf { it.isNotBlank() }
            ?.let { "The prompt file format has no title: the file cannot hold it." },
        entity.sourceLanguage.takeIf { it != DEFAULT_PROMPT_LANGUAGE }?.let {
            "The prompt file format has no source language: the file cannot say that this prompt is written in '$it'."
        },
    )

/** The language of a prompt read from a file: the default of [Prompt.sourceLanguage]. */
private const val DEFAULT_PROMPT_LANGUAGE = "en"

/**
 * The `SKILL.md` of a skill, as [io.whozoss.agentos.skill.SkillFileParser] reads it: a YAML frontmatter
 * with `name` and `description`, a blank line, then the body verbatim. The parser drops that one blank
 * line, so the body survives a round trip unchanged.
 */
internal fun skillFileContent(
    entity: Skill,
    yamlMapper: ObjectMapper,
): String =
    "---\n" +
        yamlMapper.writeValueAsString(mapOf("name" to entity.name, "description" to entity.description)) +
        "---\n\n" +
        entity.body

// ---------------------------------------------------------------- compared with a file

/*
 * The forms trim the free texts of a config when they save it, while a YAML block keeps its final line
 * break (`|`): a copy saved without touching them would differ from its file. The comparison with a file,
 * and so the write, take both sides with these texts trimmed. The exports keep them as stored.
 */

/** [this] with its description, instructions and model name as the agent form saves them. */
internal fun AgentConfig.withTrimmedTexts(): AgentConfig =
    copy(description = description.trimmedText(), instructions = instructions.trimmedText(), modelName = modelName.trimmedText())

/** [this] with its description as the integration form saves it. */
internal fun IntegrationConfig.withTrimmedTexts(): IntegrationConfig = copy(description = description.trimmedText())

/** [this] with its description, contents and parameters as the prompt form saves them. */
internal fun Prompt.withTrimmedTexts(): Prompt =
    copy(
        description = description.trimmedText(),
        content = content.map { it.trim() },
        parameters = parameters.map { it.copy(description = it.description.trimmedText(), defaultValue = it.defaultValue.trim()) },
    )

/** [this] with its description as the skill form saves it. The body is saved as typed. */
internal fun Skill.withTrimmedTexts(): Skill = copy(description = description.trim())

private fun String?.trimmedText(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

// ---------------------------------------------------------------- what AgentOS does not read

/** The keys of an agent file that [FilesystemAgentConfigRepository] reads into the agent. */
internal val AGENT_FILE_KEYS =
    setOf(
        "name",
        "description",
        "instructions",
        "executionMode",
        "advancedExecution",
        "modelName",
        "integrations",
        "subAgents",
        "delegationModels",
        "delegationTimeoutSeconds",
        "docs",
        "skillSelectors",
        "loopConfig",
    )

/**
 * The keys of an agent file that only a file holds: a database copy has no place for them, so it runs
 * without them. They are left out of the comparison with a copy, and a write keeps them in the file.
 */
internal val AGENT_FILE_ONLY_KEYS = setOf("docs")

/** The keys of an agent file that the model writes under another name: the legacy flag of the mode. */
internal val AGENT_FILE_ALIASES = mapOf("advancedExecution" to "executionMode")

/** The keys of an integration file that its repository reads. */
internal val INTEGRATION_FILE_KEYS =
    setOf("name", "integrationType", "description", "parameters", "authSettingName", "environmentName", "autoGrant")

/** The keys of a prompt file, and of each of its parameters, that [FilesystemPromptRepository] reads. */
internal val PROMPT_FILE_KEYS = setOf("name", "description", "content", "parameters")
private val PROMPT_PARAMETER_KEYS = setOf("name", "description", "defaultValue")

/** The keys of a `SKILL.md` frontmatter that [io.whozoss.agentos.skill.SkillFileParser] reads. */
internal val SKILL_FRONTMATTER_KEYS = setOf("name", "description")

/** The fields of an agent file that only a file holds, among those of [entity], the agent read from it. */
internal fun agentFileOnlyFields(entity: AgentConfig): List<String> =
    listOfNotNull("docs".takeIf { !entity.docs.isNullOrEmpty() })

/** [this] without what only its file holds, as a database copy of it would be. */
internal fun AgentConfig.withoutFileOnlyFields(): AgentConfig = copy(docs = null)

/** How [unreadSkillFields] names a description that AgentOS reads reformatted or shortened. */
internal const val SKILL_DESCRIPTION_REFORMATTED = "description (AgentOS reads it reformatted or shortened)"

/**
 * The fields of the agent, integration or prompt file [content] that AgentOS does not read. A write keeps
 * them, except those inside a field that the copy changes (the extra key of a prompt parameter).
 */
internal fun unreadYamlFields(
    kind: FilesystemEntityKind,
    content: String,
    yamlMapper: ObjectMapper,
): List<String> {
    val tree = runCatching { yamlMapper.readTree(content) }.getOrNull()?.takeIf { it.isObject } ?: return emptyList()
    val known =
        when (kind) {
            FilesystemEntityKind.AGENT -> AGENT_FILE_KEYS
            FilesystemEntityKind.INTEGRATION -> INTEGRATION_FILE_KEYS
            FilesystemEntityKind.PROMPT -> PROMPT_FILE_KEYS
            FilesystemEntityKind.SKILL -> return emptyList()
        }
    val topLevel = tree.properties().map { it.key }.filter { it !in known }
    val parameters = tree["parameters"]?.takeIf { kind == FilesystemEntityKind.PROMPT && it.isArray } ?: return topLevel
    return topLevel +
        parameters.flatMapIndexed { index, parameter ->
            parameter
                .properties()
                .map { it.key }
                .filter { it !in PROMPT_PARAMETER_KEYS }
                .map { "parameters[$index].$it" }
        }
}

/**
 * The frontmatter fields of the `SKILL.md` [content] that AgentOS does not read, and its description when
 * AgentOS reads it changed (whitespace collapsed, shortened) from what [parsed] holds.
 */
internal fun unreadSkillFields(
    content: String,
    parsed: Skill,
    yamlMapper: ObjectMapper,
): List<String> {
    val lines = content.trimStart().lines()
    if (lines.firstOrNull()?.trim() != "---") return emptyList()
    val end = lines.drop(1).indexOfFirst { it.trim() == "---" }.takeIf { it >= 0 } ?: return emptyList()
    val frontmatter =
        runCatching { yamlMapper.readTree(lines.subList(1, end + 1).joinToString("\n")) }
            .getOrNull()
            ?.takeIf { it.isObject }
            ?: return emptyList()
    val unknown = frontmatter.properties().map { it.key }.filter { it !in SKILL_FRONTMATTER_KEYS }
    val description = frontmatter["description"]?.asText()
    val reformatted = description != null && description != parsed.description
    return unknown + listOfNotNull(SKILL_DESCRIPTION_REFORMATTED.takeIf { reformatted })
}
