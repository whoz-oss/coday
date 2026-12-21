package io.whozoss.agentos.exchange

import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.git.GitMetadataEntries
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolPlugin
import io.whozoss.agentos.tool.ToolRegistryService
import io.whozoss.agentos.tool.ToolResolverService
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Unit tests for [ExchangeToolGrantService]: the enablement rules of the two built-in exchange
 * integrations, and the configuration node handed to the file plugin.
 *
 * The node assertions mirror how `FileToolProvider.provideTools` actually reads each key — notably
 * `asDouble().toFloat()` for the JPEG quality and `isArray` for the deny patterns — so a change in
 * the JSON representation shows up here rather than at runtime inside a tool call.
 */
class ExchangeToolGrantServiceUnitSpec : StringSpec() {
    private val toolRegistryService: ToolRegistryService = mockk()
    private val toolResolverService: ToolResolverService = mockk()

    private fun service(
        properties: ExchangeToolsConfigProperties = ExchangeToolsConfigProperties(),
        storageProperties: ExchangeStorageConfigProperties = ExchangeStorageConfigProperties(),
        reservedEntries: List<ExchangeReservedEntries> = listOf(GitMetadataEntries()),
    ) = ExchangeToolGrantService(
        properties = properties,
        storageProperties = storageProperties,
        reservedEntries = reservedEntries,
        toolRegistryService = toolRegistryService,
        toolResolverService = toolResolverService,
        objectMapper = ObjectMapper(),
    )

    /**
     * The same service with the real [ToolResolverService] instead of the mock, so the allowlist
     * questions run through the matcher production uses rather than through a stub. Its only
     * dependency is the registry, and `isToolAllowed` is pure.
     */
    private fun serviceWithRealMatcher() =
        ExchangeToolGrantService(
            properties = ExchangeToolsConfigProperties(),
            storageProperties = ExchangeStorageConfigProperties(),
            reservedEntries = listOf(GitMetadataEntries()),
            toolRegistryService = toolRegistryService,
            toolResolverService = ToolResolverService(toolRegistryService, io.whozoss.agentos.auth.ConnectionPolicyFixtures.none(),
                io.whozoss.agentos.auth.ConnectionPolicyFixtures.noAuthSettings()),
            objectMapper = ObjectMapper(),
        )

    private val toolContext =
        ToolContext(
            namespaceId = UUID.randomUUID(),
            userId = null,
            userExternalId = null,
            caseEvents = emptyList(),
            agentName = "my-agent",
        )

    private fun tool(name: String): StandardTool<*> {
        val standardTool = mockk<StandardTool<*>>()
        every { standardTool.name } returns name
        return standardTool
    }

    /** A path that does not exist yet, so a test can assert whether the grant materialised it. */
    private fun unmaterialisedRoot(prefix: String): Path = Files.createTempDirectory(prefix).resolve("scope")

    private fun captureConfig(
        grantService: ExchangeToolGrantService,
        root: Path = unmaterialisedRoot("grant-config"),
        readOnly: Boolean = false,
        scopeGuidance: String? = null,
    ): JsonNode {
        val filePlugin = mockk<ToolPlugin>(relaxed = true)
        every { toolRegistryService.findPlugin("FILE_ACCESS") } returns filePlugin
        grantService.grantTools(
            root = root,
            readOnly = readOnly,
            configName = ExchangeIntegrationTypes.CASE_CONFIG_NAME,
            allowedTools = null,
            toolContext = toolContext,
            scopeGuidance = scopeGuidance,
        )
        val cfg = slot<JsonNode>()
        verify { filePlugin.provideTools(capture(cfg), ExchangeIntegrationTypes.CASE_CONFIG_NAME, any()) }
        return cfg.captured
    }

    init {
        // Resolution requires the file-plugin: on a plugin-less instance no grant can ever produce
        // a tool, so resolveGrant denies before any caller pays a permission query. Loaded by
        // default here; the plugin-absent tests override this.
        every {
            toolRegistryService.findPlugin(ExchangeIntegrationTypes.FILE_ACCESS)
        } returns mockk<ToolPlugin>(relaxed = true)

        // -------------------------------------------------------------------------
        // Enablement — the agent's declaration wins, the platform default is the fallback
        // -------------------------------------------------------------------------

        "no case grant when the key is absent and the platform default is off" {
            service(ExchangeToolsConfigProperties(caseEnabledByDefault = false))
                .resolveCaseGrant(emptyMap()) shouldBe null
        }

        "no case grant when the agent declares no integrations at all and the platform default is off" {
            service(ExchangeToolsConfigProperties(caseEnabledByDefault = false))
                .resolveCaseGrant(null) shouldBe null
        }

        "the platform default grants every tool when the key is absent" {
            val grant = service(ExchangeToolsConfigProperties(caseEnabledByDefault = true)).resolveCaseGrant(emptyMap())

            grant.shouldNotBeNull()
            grant.allowedTools shouldBe null
        }

        "the platform default also applies to an agent that declares no integrations at all" {
            val grant = service(ExchangeToolsConfigProperties(caseEnabledByDefault = true)).resolveCaseGrant(null)

            grant.shouldNotBeNull()
            grant.allowedTools shouldBe null
        }

        "a key declared with no list grants every tool" {
            val grant = service().resolveCaseGrant(mapOf(ExchangeIntegrationTypes.CASE to null))

            grant.shouldNotBeNull()
            grant.allowedTools shouldBe null
        }

        "a key declared with a list restricts to those tool names" {
            val grant = service().resolveCaseGrant(mapOf(ExchangeIntegrationTypes.CASE to listOf("readFile", "ls")))

            grant.shouldNotBeNull()
            grant.allowedTools shouldBe listOf("readFile", "ls")
        }

        "an empty list opts the agent out even when the platform default is on" {
            // The central opt-out case: isToolAllowed would already reject every tool, but grantTools
            // creates the scope directory before that filter runs — so the decision short-circuits here.
            val grantService = service(ExchangeToolsConfigProperties(caseEnabledByDefault = true))

            grantService.resolveCaseGrant(mapOf(ExchangeIntegrationTypes.CASE to emptyList())) shouldBe null
        }

        "an empty list opts the agent out of the namespace exchange too" {
            val grantService = service(ExchangeToolsConfigProperties(namespaceEnabledByDefault = true))

            grantService.resolveNamespaceGrant(mapOf(ExchangeIntegrationTypes.NAMESPACE to emptyList())) shouldBe null
        }

        "the namespace exchange is granted by default: every tool when the key is absent, still opt-out with an empty list" {
            // The shipped default, deliberately through the no-argument properties so that a flip of
            // the compiled default shows up here. The Namespace READ gate is not this service's: it
            // stays in AgentServiceImpl, which is where a missing user is denied.
            val grantService = service()

            grantService.resolveNamespaceGrant(null).shouldNotBeNull().allowedTools shouldBe null
            grantService.resolveNamespaceGrant(emptyMap()).shouldNotBeNull().allowedTools shouldBe null
            grantService.resolveNamespaceGrant(mapOf(ExchangeIntegrationTypes.NAMESPACE to emptyList())) shouldBe null
        }

        "the namespace exchange is not granted when the operator turns its platform default off" {
            val grantService = service(ExchangeToolsConfigProperties(namespaceEnabledByDefault = false))

            grantService.resolveNamespaceGrant(null) shouldBe null
            grantService.resolveNamespaceGrant(emptyMap()) shouldBe null
            // A declaration still wins over the switched-off default.
            grantService
                .resolveNamespaceGrant(mapOf(ExchangeIntegrationTypes.NAMESPACE to null))
                .shouldNotBeNull()
                .allowedTools shouldBe null
        }

        "each scope reads its own platform default" {
            val grantService =
                service(
                    ExchangeToolsConfigProperties(caseEnabledByDefault = false, namespaceEnabledByDefault = true),
                )

            grantService.resolveCaseGrant(null) shouldBe null
            grantService.resolveNamespaceGrant(null).shouldNotBeNull()
        }

        "the project exchange is granted by default, an empty list opts out, and the operator can switch the default off" {
            val on = service()
            on.resolveProjectGrant(null).shouldNotBeNull().allowedTools shouldBe null
            on.resolveProjectGrant(mapOf(ExchangeIntegrationTypes.PROJECT to emptyList())) shouldBe null
            on.resolveProjectGrant(mapOf(ExchangeIntegrationTypes.PROJECT to listOf("readFile"))).shouldNotBeNull().allowedTools shouldBe
                listOf("readFile")

            val off = service(ExchangeToolsConfigProperties(projectEnabledByDefault = false))
            off.resolveProjectGrant(null) shouldBe null
            off.resolveProjectGrant(mapOf(ExchangeIntegrationTypes.PROJECT to null)).shouldNotBeNull()
        }

        "no grant on any path when the FILE_ACCESS plugin is not loaded" {
            // The plugin check sits in the resolution on purpose: a resolved grant is what makes
            // AgentServiceImpl pay the namespace permission queries, and on a plugin-less instance
            // that cost would buy nothing. grantTools keeps its own check as defence in depth.
            every { toolRegistryService.findPlugin(ExchangeIntegrationTypes.FILE_ACCESS) } returns null
            val grantService =
                service(
                    ExchangeToolsConfigProperties(caseEnabledByDefault = true, namespaceEnabledByDefault = true),
                )

            grantService.resolveCaseGrant(mapOf(ExchangeIntegrationTypes.CASE to null)) shouldBe null
            grantService.resolveNamespaceGrant(mapOf(ExchangeIntegrationTypes.NAMESPACE to null)) shouldBe null
            grantService.resolveCaseGrant(null) shouldBe null
            grantService.resolveNamespaceGrant(null) shouldBe null
        }

        // -------------------------------------------------------------------------
        // Plugin configuration node
        // -------------------------------------------------------------------------

        "every configured file-tool setting is carried into the plugin config" {
            val properties =
                ExchangeToolsConfigProperties(
                    imageMaxDimension = 1568,
                    imageJpegQuality = 0.55f,
                    imageMaxSourcePixels = 12_000_000L,
                    imagePassThroughMaxBytes = 2048L,
                    documentMaxOutputChars = 1234,
                    documentMaxAttachedImages = 3,
                    documentMaxTableColumns = 8,
                    documentMaxCellChars = 99,
                )

            val cfg = captureConfig(service(properties))

            cfg.get("imageMaxDimension").asInt() shouldBe 1568
            // The plugin reads this as asDouble()?.toFloat(); asserting the raw double would fail.
            cfg.get("imageJpegQuality").asDouble().toFloat() shouldBe 0.55f
            cfg.get("imageMaxSourcePixels").asLong() shouldBe 12_000_000L
            cfg.get("imagePassThroughMaxBytes").asLong() shouldBe 2048L
            cfg.get("documentMaxOutputChars").asInt() shouldBe 1234
            cfg.get("documentMaxAttachedImages").asInt() shouldBe 3
            cfg.get("documentMaxTableColumns").asInt() shouldBe 8
            cfg.get("documentMaxCellChars").asInt() shouldBe 99
        }

        "extraDenyPatterns is emitted as a JSON array" {
            val properties = ExchangeToolsConfigProperties(extraDenyPatterns = listOf("*.bak", "internal-*"))

            val patterns = captureConfig(service(properties)).get("extraDenyPatterns")

            patterns.isArray shouldBe true
            patterns.values().map { it.asText() } shouldBe listOf(".git", "*.bak", "internal-*")
        }

        "extraDenyPatterns denies git metadata by default" {
            // The plugin reads the key with `takeIf { it.isArray }`: a missing key or a scalar would
            // silently mean "no extra pattern", so the array itself is the contract.
            // `.git` is in it out of the box because a case scope can be a Git worktree that the
            // agent holds write access to, and `.git` there is a file that repoints the worktree.
            val patterns = captureConfig(service()).get("extraDenyPatterns")

            patterns.isArray shouldBe true
            patterns.values().map { it.asText() } shouldBe listOf(".git")
        }

        "a configured deny-list adds to the built-in git protection rather than replacing it" {
            // An instance hardening the list for its own conventions must not silently reopen `.git`.
            val properties = ExchangeToolsConfigProperties(extraDenyPatterns = listOf("*.bak"))

            val patterns = captureConfig(service(properties)).get("extraDenyPatterns").values().map { it.asText() }

            patterns shouldContain ".git"
        }

        "every reserved entry is denied first, whatever the instance configures" {
            val reserved = listOf(ExchangeReservedEntries { setOf(".cache-owned") }, GitMetadataEntries())
            val properties = ExchangeToolsConfigProperties(extraDenyPatterns = listOf(".git", "*.bak"))

            val patterns =
                captureConfig(service(properties, reservedEntries = reserved)).get("extraDenyPatterns").values().map { it.asText() }

            patterns shouldBe listOf(".cache-owned", ".git", "*.bak")
        }

        "an out-of-range jpeg quality is clamped rather than handed to the JPEG writer" {
            captureConfig(service(ExchangeToolsConfigProperties(imageJpegQuality = 1.5f)))
                .get("imageJpegQuality")
                .asDouble()
                .toFloat() shouldBe 1.0f

            captureConfig(service(ExchangeToolsConfigProperties(imageJpegQuality = -0.2f)))
                .get("imageJpegQuality")
                .asDouble()
                .toFloat() shouldBe 0.0f
        }

        "a non-positive table-column cap is floored at 1 rather than crashing every table read" {
            // ReadDocumentTool derives its column count via coerceIn(1, documentMaxTableColumns),
            // which throws on the empty range a zero or negative cap would produce.
            captureConfig(service(ExchangeToolsConfigProperties(documentMaxTableColumns = 0)))
                .get("documentMaxTableColumns")
                .asInt() shouldBe 1

            captureConfig(service(ExchangeToolsConfigProperties(documentMaxTableColumns = -3)))
                .get("documentMaxTableColumns")
                .asInt() shouldBe 1
        }

        "a non-positive output budget is floored at 1 so readDocument paging can advance" {
            // With a non-positive budget the render loop breaks immediately and the [truncated]
            // notice points the model at the same startElement forever.
            captureConfig(service(ExchangeToolsConfigProperties(documentMaxOutputChars = 0)))
                .get("documentMaxOutputChars")
                .asInt() shouldBe 1
        }

        "a negative cell cap is floored at 0 rather than handed to String.take" {
            captureConfig(service(ExchangeToolsConfigProperties(documentMaxCellChars = -1)))
                .get("documentMaxCellChars")
                .asInt() shouldBe 0
        }

        "readMaxSizeMb derives from the exchange read cap" {
            val storage = ExchangeStorageConfigProperties(readMaxSizeBytes = 50L * 1024 * 1024)

            captureConfig(service(storageProperties = storage)).get("readMaxSizeMb").asLong() shouldBe 50L
        }

        "readMaxSizeMb is floored at 1 MB" {
            val storage = ExchangeStorageConfigProperties(readMaxSizeBytes = 512L * 1024)

            captureConfig(service(storageProperties = storage)).get("readMaxSizeMb").asLong() shouldBe 1L
        }

        "the runtime rootPath and readOnly reach the plugin unchanged" {
            val root = unmaterialisedRoot("grant-runtime")

            val cfg = captureConfig(service(), root = root, readOnly = true)

            cfg.get("rootPath").asText() shouldBe root.toAbsolutePath().toString()
            cfg.get("readOnly").asBoolean() shouldBe true
        }

        "the scope guidance reaches the plugin as a plain string" {
            val cfg = captureConfig(service(), scopeGuidance = ExchangeScopeGuidance.NAMESPACE_TOOL_GUIDANCE)

            cfg.get("scopeGuidance").asText() shouldBe ExchangeScopeGuidance.NAMESPACE_TOOL_GUIDANCE
        }

        "no scopeGuidance key at all when the caller supplied none" {
            // The plugin reads this key with asText(), which turns a JSON null into the four-letter
            // string "null" — appended to the description of every write tool it builds. Absent is
            // also what a FILE_ACCESS integration configured by a user must get: the sentence talks
            // about cases and namespaces, and only the two exchange scopes are in one.
            val cfg = captureConfig(service())

            cfg.has("scopeGuidance") shouldBe false
        }

        // -------------------------------------------------------------------------
        // Materialisation
        // -------------------------------------------------------------------------

        "the scope root is created before the plugin tools are built" {
            // The file-plugin's BoundaryPathResolver canonicalises rootPath at construction and throws
            // when the directory is missing, so the grant has to materialise it first.
            val root = unmaterialisedRoot("grant-materialise")
            every { toolRegistryService.findPlugin("FILE_ACCESS") } returns mockk<ToolPlugin>(relaxed = true)

            service().grantTools(
                root = root,
                readOnly = false,
                configName = ExchangeIntegrationTypes.CASE_CONFIG_NAME,
                allowedTools = null,
                toolContext = toolContext,
            )

            Files.exists(root) shouldBe true
        }

        "no tools and no directory when the FILE_ACCESS plugin is not loaded" {
            val root = unmaterialisedRoot("grant-no-plugin")
            every { toolRegistryService.findPlugin("FILE_ACCESS") } returns null

            val tools =
                service().grantTools(
                    root = root,
                    readOnly = false,
                    configName = ExchangeIntegrationTypes.CASE_CONFIG_NAME,
                    allowedTools = null,
                    toolContext = toolContext,
                )

            tools.shouldBeEmpty()
            Files.exists(root) shouldBe false
        }

        "the plugin tools are filtered through the shared allowlist matcher" {
            // The allowlist is stubbed by value, not with any(): any() is a ConstantMatcher that also
            // matches null, so it would keep this test green even if grantTools stopped forwarding
            // the agent's list, which silently hands every write tool back to a restricted agent.
            val allowlist = listOf("readFile")
            val root = unmaterialisedRoot("grant-filter")
            val filePlugin = mockk<ToolPlugin>()
            every { toolRegistryService.findPlugin("FILE_ACCESS") } returns filePlugin
            every { filePlugin.provideTools(any(), any(), any()) } returns listOf(tool("readFile"), tool("editFiles"))
            every {
                toolResolverService.isToolAllowed("readFile", ExchangeIntegrationTypes.CASE_CONFIG_NAME, allowlist)
            } returns true
            every {
                toolResolverService.isToolAllowed("editFiles", ExchangeIntegrationTypes.CASE_CONFIG_NAME, allowlist)
            } returns false

            val tools =
                service().grantTools(
                    root = root,
                    readOnly = false,
                    configName = ExchangeIntegrationTypes.CASE_CONFIG_NAME,
                    allowedTools = allowlist,
                    toolContext = toolContext,
                )

            tools.map { it.name } shouldBe listOf("readFile")
            // Pins the forwarding itself: a strict mock would already throw on a null allowlist, and
            // this makes the intent explicit for the next reader.
            verify {
                toolResolverService.isToolAllowed("readFile", ExchangeIntegrationTypes.CASE_CONFIG_NAME, allowlist)
            }
        }

        // -------------------------------------------------------------------------
        // grantsMutatingTool: the stance ExchangeScopeGuidance asks for, through the real matcher
        // -------------------------------------------------------------------------

        "a null allowlist leaves the scope a way to write" {
            // Null is "all tools", the state of a scope the agent enabled without restricting it.
            serviceWithRealMatcher().grantsMutatingTool(
                ExchangeIntegrationTypes.CASE_CONFIG_NAME,
                allowedTools = null,
            ) shouldBe true
        }

        "an allowlist of read tools only leaves no way to write" {
            serviceWithRealMatcher().grantsMutatingTool(
                ExchangeIntegrationTypes.CASE_CONFIG_NAME,
                allowedTools = listOf("readFile", "listFiles", "searchFiles"),
            ) shouldBe false
        }

        "a bare tool name counts, as does the prefixed form" {
            // Both spellings are what the matcher accepts everywhere else, and an agent's YAML uses
            // either. A stance that only understood one of them would call a writable scope
            // read-only on half the configurations.
            val service = serviceWithRealMatcher()

            service.grantsMutatingTool(
                ExchangeIntegrationTypes.NAMESPACE_CONFIG_NAME,
                allowedTools = listOf("editFiles"),
            ) shouldBe true
            service.grantsMutatingTool(
                ExchangeIntegrationTypes.NAMESPACE_CONFIG_NAME,
                allowedTools = listOf("namespace-exchange__remove"),
            ) shouldBe true
        }

        "the prefix of another scope does not count" {
            // `case-exchange__editFiles` in the namespace scope's list is a configuration mistake,
            // not a write right on the namespace.
            serviceWithRealMatcher().grantsMutatingTool(
                ExchangeIntegrationTypes.NAMESPACE_CONFIG_NAME,
                allowedTools = listOf("case-exchange__editFiles"),
            ) shouldBe false
        }

        "an empty allowlist leaves no way to write" {
            // An empty list is the explicit opt-out resolveGrant catches upstream, so nothing is
            // granted at all. Answering false keeps the two consistent if it ever reaches here.
            serviceWithRealMatcher().grantsMutatingTool(
                ExchangeIntegrationTypes.CASE_CONFIG_NAME,
                allowedTools = emptyList(),
            ) shouldBe false
        }

        // -------------------------------------------------------------------------
        // grantsRemovingTool: a cross-scope move takes its source away, so it needs more than a write tool
        // -------------------------------------------------------------------------

        "a null allowlist leaves the scope a way to remove" {
            serviceWithRealMatcher().grantsRemovingTool(
                ExchangeIntegrationTypes.CASE_CONFIG_NAME,
                allowedTools = null,
            ) shouldBe true
        }

        "an allowlist that writes but cannot remove or move leaves no way to remove" {
            serviceWithRealMatcher().grantsRemovingTool(
                ExchangeIntegrationTypes.CASE_CONFIG_NAME,
                allowedTools = listOf("readFile", "editFiles"),
            ) shouldBe false
        }

        "remove and moveFile each leave a way to remove, bare or prefixed" {
            val service = serviceWithRealMatcher()

            service.grantsRemovingTool(ExchangeIntegrationTypes.CASE_CONFIG_NAME, listOf("remove")) shouldBe true
            service.grantsRemovingTool(
                ExchangeIntegrationTypes.CASE_CONFIG_NAME,
                listOf("case-exchange__moveFile"),
            ) shouldBe true
        }
    }
}
