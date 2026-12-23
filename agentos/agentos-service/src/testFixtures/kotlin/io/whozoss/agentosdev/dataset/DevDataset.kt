package io.whozoss.agentosdev.dataset

import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.aiProvider.AiProviderService
import io.whozoss.agentos.memory.MemoryFileProvisioner
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.aiProvider.ModelPricing
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.UserService
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.UUID

/**
 * The dev dataset (#2292): what a developer needs in a fresh AgentOS to work on this repository.
 *
 * [apply] is **create-only**, each piece keyed by a stable identifier: it creates what is absent and never updates what
 * exists (the contract of the other startup seeders: existence, not content). What a developer changed afterwards
 * stays as they left it, and applying twice changes nothing. Every piece logs one INFO line, `created ...` or
 * `... already exists, left untouched`, and a piece whose setting is blank is skipped with a WARN naming the property.
 *
 * It writes through the domain services, like [io.whozoss.agentos.user.PersonalNamespaceProvisioner]: they carry no
 * method security (the `@PreAuthorize` checks sit on the controllers), so a dataset applied at startup, without any
 * request, needs no `unsecured*` method. Their own invariants apply: the unique key of a provider, the unique alias of
 * a model in its provider, the scope of a model taken from its provider.
 *
 * @param adminExternalId the external id of the user who administers what the dataset creates: the OS user that
 *   [io.whozoss.agentos.bootstrap.BootstrapServiceImpl] creates, see [adminExternalId].
 */
class DevDataset(
    private val properties: DevDatasetProperties,
    private val namespaceService: NamespaceService,
    private val permissionService: PermissionService,
    private val userService: UserService,
    private val memoryFileProvisioner: MemoryFileProvisioner,
    private val aiProviderService: AiProviderService,
    private val aiModelService: AiModelService,
    private val adminExternalId: String,
) {
    fun apply() {
        ensureCodayNamespace()
        ensureRequesty()
    }

    // -- the Coday namespace --------------------------------------------------------------------------------------

    private fun ensureCodayNamespace() {
        when {
            properties.repoPath.isBlank() -> {
                log.warn("[DevDataset] namespace '{}' skipped: set agentos.dev-dataset.repo-path to the root of the repository", CODAY_NAME)
            }

            else -> {
                val namespace =
                    when (val existing = namespaceService.findByExternalId(CODAY_EXTERNAL_ID)) {
                        null -> createCodayNamespace()
                        else -> existing.also { log.info("[DevDataset] namespace '{}' already exists, left untouched", CODAY_NAME) }
                    }
                ensureAdmin(namespace)
            }
        }
    }

    private fun createCodayNamespace(): Namespace {
        require(Path.of(properties.repoPath).isAbsolute) { "agentos.dev-dataset.repo-path must be an absolute path" }
        val namespace =
            namespaceService.create(
                Namespace(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    name = CODAY_NAME,
                    description = "The Coday repository: its agents, integrations, skills and models come from its files (dev dataset).",
                    // The agents, integrations, skills, prompts and ai-models of the repository are read from here.
                    configPath = properties.repoPath,
                    externalId = CODAY_EXTERNAL_ID,
                    defaultAgentName = CODAY_DEFAULT_AGENT,
                ),
            )
        // Like the provisioner of a personal namespace: only the creator writes it.
        memoryFileProvisioner.ensureNamespaceMemory(namespace.id)
        log.info("[DevDataset] created namespace '{}' ({}), configPath={}", CODAY_NAME, namespace.id, properties.repoPath)
        return namespace
    }

    /** ADMIN for the OS user, unless they already hold a relation on the namespace (then it is left as it is). */
    private fun ensureAdmin(namespace: Namespace) {
        val user = userService.findByExternalId(adminExternalId)
        when (user) {
            null -> {
                log.warn("[DevDataset] no ADMIN grant on namespace '{}': user '{}' does not exist (yet)", CODAY_NAME, adminExternalId)
            }

            else -> {
                val userId = user.id.toString()
                val current =
                    permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespace.id.toString(), listOf(userId))[userId]
                when (current) {
                    null -> {
                        permissionService.grantPermission(userId, EntityType.NAMESPACE, namespace.id.toString(), PermissionRelation.ADMIN)
                        log.info("[DevDataset] granted ADMIN on namespace '{}' to user '{}'", CODAY_NAME, adminExternalId)
                    }

                    else -> {
                        log.info(
                            "[DevDataset] user '{}' already is {} of namespace '{}', left untouched",
                            adminExternalId,
                            current,
                            CODAY_NAME,
                        )
                    }
                }
            }
        }
    }

    // -- the platform provider and its models ---------------------------------------------------------------------

    private fun ensureRequesty() {
        when {
            properties.requestyApiKey.isBlank() -> {
                log.warn(
                    "[DevDataset] provider '{}' and its models skipped: set agentos.dev-dataset.requesty-api-key",
                    REQUESTY_NAME,
                )
            }

            else -> {
                val provider = ensureRequestyProvider()
                REQUESTY_MODELS.forEach { ensureModel(provider, it) }
            }
        }
    }

    /** Platform level (no namespace, no user), keyed by its name: the key of `findByTriple`. */
    private fun ensureRequestyProvider(): AiProvider =
        when (val existing = aiProviderService.findByTriple(null, null, REQUESTY_NAME)) {
            null -> {
                aiProviderService
                    .create(
                        AiProvider(
                            metadata = EntityMetadata(id = UUID.randomUUID()),
                            name = REQUESTY_NAME,
                            description = "Requesty, the AI router of the dev stack (dev dataset)",
                            apiType = AiApiType.OpenAI,
                            baseUrl = REQUESTY_BASE_URL,
                            apiKey = properties.requestyApiKey,
                        ),
                    ).also { log.info("[DevDataset] created platform provider '{}' ({})", REQUESTY_NAME, it.id) }
            }

            else -> {
                existing.also { log.info("[DevDataset] platform provider '{}' already exists, left untouched", REQUESTY_NAME) }
            }
        }

    /** Keyed by its alias within the provider: the key of `findByAiProviderAndAlias`. */
    private fun ensureModel(
        provider: AiProvider,
        model: RequestyModel,
    ) {
        when (aiModelService.findByAiProviderAndAlias(provider.id, model.alias)) {
            null -> {
                aiModelService.create(
                    AiModel(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        aiProviderId = provider.id,
                        apiModelName = model.apiModelName,
                        description = model.description,
                        alias = model.alias,
                        priority = REQUESTY_PRIORITY,
                        contextWindow = model.contextWindow,
                        pricing = model.pricing,
                    ),
                )
                log.info("[DevDataset] created platform model '{}' -> {}", model.alias, model.apiModelName)
            }

            else -> {
                log.info("[DevDataset] platform model '{}' already exists, left untouched", model.alias)
            }
        }
    }

    /** A model of the dataset: what [ensureModel] creates. */
    private data class RequestyModel(
        val alias: String,
        val apiModelName: String,
        val description: String,
        val contextWindow: Long,
        val pricing: ModelPricing,
    )

    companion object {
        private val log = LoggerFactory.getLogger(DevDataset::class.java)

        const val REQUESTY_NAME = "requesty"
        const val REQUESTY_BASE_URL = "https://router.eu.requesty.ai"

        /**
         * Priority of the models, as the first-run wizard gives it to its only provider (`priorityForRank(1, 1)`, the
         * `priority: 10` of the files of `ai-models/`). It only ranks models of the same scope sharing an alias, i.e. of several
         * providers; with one provider it decides nothing.
         */
        const val REQUESTY_PRIORITY = 10

        /**
         * DUPLICATED, ON PURPOSE (accepted debt), from the wizard catalogue `apps/server/src/lib/setup/model-catalogue.ts`:
         * `REQUESTY_PRICING` and `requestyModels` (BIG and SMALL), and `defaultModelOf` for `default` (a copy of SMALL
         * under the `default` alias, with its description prefixed). Keep them aligned by hand.
         */
        private val REQUESTY_SMALL_PRICING = ModelPricing(inputMTokens = 1.0, outputMTokens = 5.0, cacheRead = 0.1, cacheWrite = 1.25)
        private const val REQUESTY_SMALL_DESCRIPTION = "Claude Haiku tier via your Requesty policy; backing model may change"

        private val REQUESTY_MODELS =
            listOf(
                RequestyModel(
                    alias = "BIG",
                    apiModelName = "policy/claude-sonnet",
                    description = "Claude Sonnet tier via your Requesty policy; backing model may change",
                    contextWindow = 1_000_000,
                    pricing = ModelPricing(inputMTokens = 2.0, outputMTokens = 10.0, cacheRead = 0.2),
                ),
                RequestyModel(
                    alias = "SMALL",
                    apiModelName = "policy/claude-haiku",
                    description = REQUESTY_SMALL_DESCRIPTION,
                    contextWindow = 200_000,
                    pricing = REQUESTY_SMALL_PRICING,
                ),
                RequestyModel(
                    alias = "default",
                    apiModelName = "policy/claude-haiku",
                    description = "Default model, the smallest of Requesty: $REQUESTY_SMALL_DESCRIPTION",
                    contextWindow = 200_000,
                    pricing = REQUESTY_SMALL_PRICING,
                ),
            )

        const val CODAY_NAME = "Coday"

        /** Stable key of the namespace. `externalId` is unique among active namespaces (`namespace_external_id_unique`), `name` is not. */
        const val CODAY_EXTERNAL_ID = "dev-dataset:coday"

        /**
         * The agent a message without `@mention` reaches. No file of the repository declares a default agent; the one
         * the repository itself calls its entry agent is Archay (`agents/Archay.yaml`: "Entry agent for wide-ranging,
         * code-focused topics"), which is also the first step of the delivery workflows.
         */
        const val CODAY_DEFAULT_AGENT = "Archay"

        /**
         * The user the dataset administers for: the same rule as `BootstrapServiceImpl.effectiveAdminExternalId`, which is
         * private there. The configured admin external id, else the JVM user name (the OS user, which is who
         * `LocalSecurityService` resolves), else `admin`.
         */
        fun adminExternalId(
            configuredAdminExternalId: String,
            jvmUserName: String,
        ): String =
            configuredAdminExternalId.takeIf { it.isNotBlank() }
                ?: jvmUserName.takeIf { it.isNotBlank() }
                ?: "admin"
    }
}
