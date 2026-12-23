package io.whozoss.agentosdev.dataset

import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.aiProvider.AiProviderService
import io.whozoss.agentos.bootstrap.BootstrapService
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
import io.whozoss.agentos.sdk.logging.safeDescription
import io.whozoss.agentos.user.UserService
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.UUID

/**
 * The dev dataset (#2292): what a developer needs in a fresh AgentOS to work on this repository.
 *
 * [apply] is **create-only**, each piece keyed by a stable identifier: it creates what is absent and never updates what
 * exists (the contract of the other startup seeders: existence, not content). What a developer changed afterwards
 * stays as they left it, and applying twice changes nothing. Every piece logs one INFO line, `created ...` or
 * `... already exists, left untouched`, and a piece whose setting is blank or invalid is skipped with a WARN naming the
 * property.
 *
 * The pieces, the Coday namespace (with its admin grant), the email of the admin user and the Requesty provider (with its
 * models), are **independent**: each runs in its own guard, so a failure of one never hides the others. [apply] throws
 * [DevDatasetException], naming the failed pieces, once all have run.
 *
 * It writes through the domain services, like [io.whozoss.agentos.user.PersonalNamespaceProvisioner]: they carry no
 * method security (the `@PreAuthorize` checks sit on the controllers), so a dataset applied at startup, without any
 * request, needs no `unsecured*` method. Their own invariants apply: the unique key of a provider, the unique alias of
 * a model in its provider, the scope of a model taken from its provider.
 *
 * @param bootstrapService absent when `agentos.bootstrap.enabled` is false: the namespace is then created without a grant.
 *   Otherwise it says who the user to administer for is. The bootstrap is an `ApplicationRunner`, so that user exists
 *   before `ApplicationReadyEvent`, when this runs.
 */
class DevDataset(
    private val properties: DevDatasetProperties,
    private val namespaceService: NamespaceService,
    private val permissionService: PermissionService,
    private val userService: UserService,
    private val memoryFileProvisioner: MemoryFileProvisioner,
    private val aiProviderService: AiProviderService,
    private val aiModelService: AiModelService,
    private val bootstrapService: BootstrapService?,
) {
    /** @throws DevDatasetException when a piece failed, after both have run. */
    fun apply() {
        val failed = PIECES.filter { (_, piece) -> runCatching { piece(this) }.onFailure { logFailure(it) }.isFailure }.map { it.first }
        if (failed.isNotEmpty()) throw DevDatasetException(failed)
    }

    private fun logFailure(e: Throwable) {
        // The description (classes, first line of our code) only: the message of a store or provider failure can echo what was written.
        log.error("[DevDataset] a piece failed ({})", e.safeDescription())
        log.debug("[DevDataset] detail of the failure", e)
    }

    // -- the Coday namespace --------------------------------------------------------------------------------------

    private fun ensureCodayNamespace() {
        when (val problem = repoPathProblem(properties.repoPath)) {
            null -> {
                val namespace =
                    when (val existing = namespaceService.findByExternalId(CODAY_EXTERNAL_ID)) {
                        null -> createCodayNamespace()
                        else -> existing.also { log.info("[DevDataset] namespace '{}' already exists, left untouched", CODAY_NAME) }
                    }
                ensureAdmin(namespace)
            }

            else -> {
                log.warn("[DevDataset] namespace '{}' skipped: agentos.dev-dataset.repo-path {}", CODAY_NAME, problem)
            }
        }
    }

    private fun createCodayNamespace(): Namespace {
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
        // Best effort, like the provisioner of a personal namespace, and only the creator writes it. Not retried here: the
        // MemoryFileBackfill creates the missing memory file of every namespace at each startup, so a failure heals itself.
        memoryFileProvisioner.ensureNamespaceMemory(namespace.id)
        log.info("[DevDataset] created namespace '{}' ({}), configPath={}", CODAY_NAME, namespace.id, properties.repoPath)
        return namespace
    }

    /** ADMIN for the user the bootstrap makes the first admin, unless they already hold a relation (then it is left as it is). */
    private fun ensureAdmin(namespace: Namespace) {
        val adminExternalId = bootstrapService?.adminExternalId()
        val user = adminExternalId?.let { userService.findByExternalId(it) }
        when {
            bootstrapService == null -> {
                log.warn("[DevDataset] no ADMIN grant on namespace '{}': the bootstrap is disabled (agentos.bootstrap.enabled)", CODAY_NAME)
            }

            user == null -> {
                log.warn("[DevDataset] no ADMIN grant on namespace '{}': user '{}' does not exist", CODAY_NAME, adminExternalId)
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

    // -- the email of the admin user ------------------------------------------------------------------------------

    /**
     * Gives the admin user the placeholder [ADMIN_EMAIL] when their email is blank, and leaves a non-blank one alone
     * (create-only, like every piece). Its own piece: it needs neither the namespace nor the provider, and each of them
     * must still run when it fails.
     *
     * Goes through [UserService.update], which carries no method security and saves the whole user: only the email changes
     * (`UserNode` trims and lowercases it). The existing email is never logged, it is personal data.
     */
    private fun ensureAdminEmail() {
        val adminExternalId = bootstrapService?.adminExternalId()
        val user = adminExternalId?.let { userService.findByExternalId(it) }
        when {
            bootstrapService == null -> {
                log.warn("[DevDataset] no email set on the admin user: the bootstrap is disabled (agentos.bootstrap.enabled)")
            }

            user == null -> {
                log.warn("[DevDataset] no email set: user '{}' does not exist", adminExternalId)
            }

            user.email.isNotBlank() -> {
                log.info("[DevDataset] user '{}' already has an email, left untouched", adminExternalId)
            }

            else -> {
                userService.update(user.copy(email = ADMIN_EMAIL))
                log.info("[DevDataset] set email of user '{}' to the placeholder {}", adminExternalId, ADMIN_EMAIL)
            }
        }
    }

    // -- the platform provider and its models ---------------------------------------------------------------------

    private fun ensureRequesty() {
        when {
            properties.requestyApiKey.isBlank() -> {
                log.warn(
                    "[DevDataset] provider '{}' and its models skipped: set {}",
                    REQUESTY_NAME,
                    "agentos.dev-dataset.requesty-api-key ($REQUESTY_KEY_VARIABLE with pnpm dev:stack)",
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

        /** The variable a caller of `pnpm dev:stack` sets: named in the WARN, so that whoever reads the log knows what to do. */
        const val REQUESTY_KEY_VARIABLE = "CODAY_DEV_REQUESTY_API_KEY"

        /**
         * The email given to the admin user of a dev stack when they have none: a placeholder for a disposable stack, and
         * nobody's address (`example.com` is reserved by RFC 2606, nothing can be delivered to it). It is only there to satisfy
         * the profile check of the welcome page, which asks for an email as soon as the platform offers a provider.
         *
         * It can also become the author identity of the commits the agents of the stack make: the Git tools author as the
         * user, with the no-reply address of the token's account on GitHub and the email of the profile elsewhere (see
         * `agentos/docs/git-workspaces.md`). So on a host other than GitHub a commit made from a dev stack may carry this
         * address, not the developer's own: set your own email in the profile of the stack if that matters.
         */
        const val ADMIN_EMAIL = "john.doe@example.com"

        /** The independent pieces, in order. The name is what a [DevDatasetException] lists. */
        private val PIECES: List<Pair<String, (DevDataset) -> Unit>> =
            listOf(
                "namespace" to { it.ensureCodayNamespace() },
                "admin email" to { it.ensureAdminEmail() },
                "requesty provider and models" to { it.ensureRequesty() },
            )

        /**
         * Why [repoPath] cannot be the `configPath` of the namespace, or null when it can: absolute and an existing
         * directory. Checked before any write, so that a wrong path creates nothing (a namespace on a path that does not
         * exist would never be updated, the dataset being create-only).
         */
        fun repoPathProblem(repoPath: String): String? =
            when {
                repoPath.isBlank() -> {
                    "is not set (the root of the repository clone)"
                }

                else -> {
                    runCatching { Path.of(repoPath) }.fold(
                        onSuccess = { path ->
                            when {
                                !path.isAbsolute -> "must be an absolute path"
                                !Files.isDirectory(path) -> "is not an existing directory"
                                else -> null
                            }
                        },
                        onFailure = { e -> if (e is InvalidPathException) "is not a valid path" else throw e },
                    )
                }
            }
    }
}

/** The pieces of the dev dataset that failed; the others did run. [pieces] only holds our own names, never a message. */
class DevDatasetException(
    val pieces: List<String>,
) : RuntimeException("dev dataset pieces failed: ${pieces.joinToString(", ")}")
