package io.whozoss.agentos.exchange

import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.util.SensitiveFileDetector
import io.whozoss.agentos.tool.ToolRegistryService
import io.whozoss.agentos.tool.ToolResolverService
import mu.KLogging
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.Path

/**
 * A resolved decision to expose one exchange scope to an agent.
 *
 * Only ever produced by [ExchangeToolGrantService]; the absence of an instance (a null
 * [ExchangeGrant]) *is* the "not granted" case, so the tools of a scope an agent opted out of cannot
 * be built by accident.
 *
 * [allowedTools] mirrors the value carried by the agent's `integrations` map: null exposes every
 * tool the file-plugin provides, a non-empty list restricts to those names (bare or
 * `<configName>__<tool>`). An empty list never reaches here — it is the opt-out and yields no grant.
 */
data class ExchangeGrant(
    val allowedTools: List<String>?,
)

/**
 * Owns the exchange → file-plugin grant: whether a scope is exposed to an agent, and with which
 * plugin configuration.
 *
 * Split out of [io.whozoss.agentos.agent.AgentServiceImpl] so that the Spring-bound tuning
 * ([ExchangeToolsConfigProperties]) and the JSON node it produces live next to the rest of the
 * exchange and can be exercised without standing up an agent. `AgentServiceImpl` keeps what only it
 * knows — the run's case id and the invoking user's Namespace READ/WRITE rights — and calls
 * [resolveCaseGrant] / [resolveNamespaceGrant], then [grantTools].
 *
 * Deciding and granting are two calls on purpose: resolving costs only an in-memory plugin-registry
 * lookup, whereas [grantTools] creates the scope directory and the namespace caller needs
 * permission queries before it can call [grantTools]. A scope nobody was granted must cost neither.
 * That is also why resolution already denies when the file-plugin is absent: on a plugin-less
 * instance no grant could ever produce a tool, so no caller should pay a permission query for one.
 */
@Service
class ExchangeToolGrantService(
    private val properties: ExchangeToolsConfigProperties,
    private val storageProperties: ExchangeStorageConfigProperties,
    private val reservedEntries: List<ExchangeReservedEntries>,
    private val toolRegistryService: ToolRegistryService,
    private val toolResolverService: ToolResolverService,
    private val objectMapper: ObjectMapper,
) {
    /**
     * The case exchange grant implied by an agent's [integrations] map, or null when the scope must
     * not be exposed. See [resolveGrant] for the cases.
     */
    fun resolveCaseGrant(integrations: Map<String, List<String>?>?): ExchangeGrant? =
        resolveGrant(ExchangeIntegrationTypes.CASE, properties.caseEnabledByDefault, integrations)

    /** The namespace exchange grant implied by an agent's [integrations] map, or null. */
    fun resolveNamespaceGrant(integrations: Map<String, List<String>?>?): ExchangeGrant? =
        resolveGrant(ExchangeIntegrationTypes.NAMESPACE, properties.namespaceEnabledByDefault, integrations)

    /** The project exchange grant implied by an agent's [integrations] map, or null. */
    fun resolveProjectGrant(integrations: Map<String, List<String>?>?): ExchangeGrant? =
        resolveGrant(ExchangeIntegrationTypes.PROJECT, properties.projectEnabledByDefault, integrations)

    /**
     * Whether [allowedTools] leaves the scope a way to write, asked through the same matcher
     * [grantTools] filters with.
     *
     * An agent that restricted a scope to read tools must not be told that scope is where its
     * writes belong: it would find no tool there, and the next matching one is the other scope's
     * `editFiles` -- the very confusion [ExchangeScopeGuidance] exists to prevent. Answered from
     * the allowlist rather than from the granted tools so the stance is known before anything is
     * granted, which is what keeps the instructions buildable without the tool assembly.
     */
    fun grantsMutatingTool(
        configName: String,
        allowedTools: List<String>?,
    ): Boolean =
        ExchangeIntegrationTypes.MUTATING_TOOLS.any { tool ->
            toolResolverService.isToolAllowed("${configName}__$tool", configName, allowedTools)
        }

    /**
     * Whether [allowedTools] leaves the scope a way to remove a file (`moveFile` or `remove`), asked through
     * the same matcher as [grantsMutatingTool]. A scope restricted to `[readFile, editFiles]` can be written
     * into but not emptied, so a cross-scope move must not take its files away.
     */
    fun grantsRemovingTool(
        configName: String,
        allowedTools: List<String>?,
    ): Boolean =
        ExchangeIntegrationTypes.REMOVING_TOOLS.any { tool ->
            toolResolverService.isToolAllowed("${configName}__$tool", configName, allowedTools)
        }

    /**
     * The deny patterns the service-side [ExchangeTransferTool] applies to every path segment: the
     * plugin's built-in sensitive-file list plus the instance's [ExchangeToolsConfigProperties.extraDenyPatterns],
     * the same list the plugin tools of the scopes are given. The reserved entries are not repeated here:
     * [ExchangeStorageService] refuses them itself.
     */
    fun transferDenyPatterns(): List<String> =
        SensitiveFileDetector.DEFAULT_SENSITIVE_PATTERNS + properties.extraDenyPatterns

    /**
     * Builds the file-plugin tools for one exchange scope rooted at [root], filtered through
     * [allowedTools].
     *
     * Materialises [root] before building the tools even for a read-only grant: the file-plugin's
     * BoundaryPathResolver canonicalises `rootPath` (toRealPath) at construction, which throws if the
     * directory does not exist. This is why a read-only resolution (e.g. the debug getDefinition
     * endpoint) still creates an empty scope dir — and why an opt-out has to be caught by
     * [resolveGrant], upstream of this call, rather than by the tool-name filter.
     *
     * Fail-closed and side-effect free when the file-plugin is not loaded: no tools, no directory.
     * [resolveGrant] already denies in that case, so this check is defence in depth for a caller
     * that reaches [grantTools] without a resolution.
     *
     * [scopeGuidance] is the one sentence the plugin appends to the description of its write tools,
     * so that the model choosing between two identically-described tool sets can tell which surface
     * each one writes to ([ExchangeScopeGuidance]). It defaults to null, which is also what a
     * FILE_ACCESS integration configured by a user gets: the sentence talks about cases and
     * namespaces, and only the two exchange scopes are in one.
     */
    fun grantTools(
        root: Path,
        readOnly: Boolean,
        configName: String,
        allowedTools: List<String>?,
        toolContext: ToolContext,
        scopeGuidance: String? = null,
    ): List<StandardTool<*>> {
        val filePlugin = toolRegistryService.findPlugin(ExchangeIntegrationTypes.FILE_ACCESS)
        return when (filePlugin) {
            null -> emptyList()
            else -> {
                Files.createDirectories(root)
                // DEBUG: one line per exchange and per agent run, and the path holds the OS user name.
                logger.debug {
                    "Granting $configName (FILE_ACCESS, readOnly=$readOnly, " +
                        "scopeGuidance=${scopeGuidance != null}) " +
                        "to agent '${toolContext.agentName}' at $root"
                }
                // Honour the per-tool allowlist via the same matcher every other integration uses
                // (accepts both bare and `configName__tool` forms); null = all tools.
                filePlugin
                    .provideTools(buildFileToolConfig(root, readOnly, scopeGuidance), configName, toolContext)
                    .filter { toolResolverService.isToolAllowed(it.name, configName, allowedTools) }
            }
        }
    }

    /**
     * Resolves the enablement cases for one built-in exchange integration key:
     * - file-plugin absent   → no grant, whatever the declaration: no grant could produce a tool,
     *                          and resolving one anyway would make the namespace caller pay its
     *                          permission queries for nothing;
     * - key absent           → [enabledByDefault] decides; a default grant exposes every tool;
     * - key present, null    → the agent enables the scope with every tool;
     * - key present, `[]`    → the agent opts out: no grant, hence no scope directory;
     * - key present, filled  → the agent enables the scope, restricted to those tool names.
     *
     * The empty list is a genuine opt-out rather than an empty allow-list.
     * [ToolResolverService.isToolAllowed] would already reject every tool, but [grantTools] creates
     * the scope directory before that filter runs, so the decision has to short-circuit here to keep
     * the exchange free of phantom directories.
     *
     * `containsKey` and `get` are both needed: a key absent and a key mapped to null are
     * indistinguishable through `get` alone, yet they mean opposite things here.
     */
    private fun resolveGrant(
        integrationKey: String,
        enabledByDefault: Boolean,
        integrations: Map<String, List<String>?>?,
    ): ExchangeGrant? {
        val declared = integrations?.containsKey(integrationKey) == true
        val declaration = integrations?.get(integrationKey)
        return when {
            toolRegistryService.findPlugin(ExchangeIntegrationTypes.FILE_ACCESS) == null -> null
            !declared && enabledByDefault -> ExchangeGrant(allowedTools = null)
            !declared -> null
            declaration == null -> ExchangeGrant(allowedTools = null)
            declaration.isEmpty() -> null
            else -> ExchangeGrant(allowedTools = declaration)
        }
    }

    /**
     * The configuration node handed to the file-plugin's `provideTools`.
     *
     * Every key the plugin knows is emitted, so its compiled fallbacks only ever apply to a jar older
     * than a key. `scopeGuidance` is the one exception: it is written only when the caller supplied
     * one, because the plugin reads it with `asText()`, which would turn an emitted JSON null into
     * the four-letter string "null" appended to every write tool's description.
     *
     * [root] and [readOnly] come from the caller (computed per run); `readMaxSizeMb`
     * derives from the exchange read cap so the agent's read tools honour the same limit as the REST
     * read/download path rather than the plugin's smaller built-in default — the plugin key is
     * megabytes, floored at 1.
     *
     * Nothing validates the bound properties themselves, so the values whose out-of-range settings
     * would break the plugin's tools deep inside a tool call, far from the misconfiguration that
     * caused them, are clamped here. Only those: a value the tools degrade gracefully on (e.g. a
     * zero `documentMaxAttachedImages` or `imageMaxSourcePixels`) is passed through as configured.
     */
    private fun buildFileToolConfig(
        root: Path,
        readOnly: Boolean,
        scopeGuidance: String?,
    ): ObjectNode {
        val node =
            objectMapper
                .createObjectNode()
                .put("rootPath", root.toAbsolutePath().toString())
                .put("readOnly", readOnly)
                .put("readMaxSizeMb", (storageProperties.readMaxSizeBytes / (1024 * 1024)).coerceAtLeast(1))
                .put("imageMaxDimension", properties.imageMaxDimension)
                // Clamped: the JPEG writer rejects a quality outside [0, 1].
                .put("imageJpegQuality", properties.imageJpegQuality.coerceIn(0f, 1f))
                .put("imageMaxSourcePixels", properties.imageMaxSourcePixels)
                .put("imagePassThroughMaxBytes", properties.imagePassThroughMaxBytes)
                // Floored at 1: with a non-positive budget readDocument's paging never advances;
                // the [truncated] notice keeps pointing the model at the same startElement.
                .put("documentMaxOutputChars", properties.documentMaxOutputChars.coerceAtLeast(1))
                .put("documentMaxAttachedImages", properties.documentMaxAttachedImages)
                // Floored at 1: readDocument's column cap is a coerceIn(1, max) whose range is
                // empty below 1, throwing on every table-bearing document.
                .put("documentMaxTableColumns", properties.documentMaxTableColumns.coerceAtLeast(1))
                // Floored at 0: a negative cell cap makes readDocument call String.take with a
                // negative count, which throws; zero is a legal (if drastic) truncation.
                .put("documentMaxCellChars", properties.documentMaxCellChars.coerceAtLeast(0))
        scopeGuidance?.let { node.put("scopeGuidance", it) }
        // The plugin reads this key with `takeIf { it.isArray }`, so it must be a real ArrayNode —
        // never a missing key or a scalar. putArray returns the ArrayNode, hence the separate
        // statement.
        //
        // Reserved entries lead and are not configurable: a feature running inside the scope owns
        // them (a Git worktree's `.git` is a file the agent could otherwise rewrite to repoint the
        // worktree). They are prepended here rather than defaulted on
        // [ExchangeToolsConfigProperties.extraDenyPatterns] because a configured list replaces a
        // default instead of extending it, which would silently reopen them on any instance that
        // sets patterns of its own. The plugin matches every path segment, so this also covers
        // everything below them. The REST path refuses the same names, so both views of a scope
        // agree.
        val reserved = reservedEntries.flatMap { it.names() }.distinct()
        val denyPatterns = node.putArray("extraDenyPatterns")
        reserved.forEach { denyPatterns.add(it) }
        properties.extraDenyPatterns
            .filterNot { it in reserved }
            .forEach { denyPatterns.add(it) }
        return node
    }

    companion object : KLogging()
}
