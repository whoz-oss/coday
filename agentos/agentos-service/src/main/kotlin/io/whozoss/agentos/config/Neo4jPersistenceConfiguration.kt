package io.whozoss.agentos.config

import tools.jackson.databind.ObjectMapper
import io.whozoss.agentos.agentConfig.AgentConfigNodeNeo4jRepository
import io.whozoss.agentos.agentConfig.AgentConfigRepository
import io.whozoss.agentos.agentConfig.FilesystemAgentConfigRepository
import io.whozoss.agentos.agentConfig.Neo4jAgentConfigRepository
import io.whozoss.agentos.aiModel.AiModelAdvancedExecutionMigration
import io.whozoss.agentos.aiModel.AiModelNodeNeo4jRepository
import io.whozoss.agentos.aiModel.AiModelRepository
import io.whozoss.agentos.aiModel.FilesystemAiModelRepository
import io.whozoss.agentos.aiModel.Neo4JAiModelRepository
import io.whozoss.agentos.aiProvider.AiProviderNodeNeo4jRepository
import io.whozoss.agentos.aiProvider.AiProviderRepository
import io.whozoss.agentos.aiProvider.Neo4jAiProviderRepository
import io.whozoss.agentos.authSetting.AuthSettingNodeNeo4jRepository
import io.whozoss.agentos.authSetting.AuthSettingRepository
import io.whozoss.agentos.authSetting.Neo4jAuthSettingRepository
import io.whozoss.agentos.caseEvent.CaseEventNodeMapper
import io.whozoss.agentos.caseEvent.CaseEventNodeNeo4jRepository
import io.whozoss.agentos.caseEvent.CaseEventRepository
import io.whozoss.agentos.caseEvent.MessageContentSerializer
import io.whozoss.agentos.caseEvent.Neo4jCaseEventRepository
import io.whozoss.agentos.caseFlow.CaseNodeNeo4jRepository
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.Neo4jCaseRepository
import io.whozoss.agentos.credential.CredentialNodeNeo4jRepository
import io.whozoss.agentos.credential.CredentialRepository
import io.whozoss.agentos.credential.Neo4jCredentialRepository
import io.whozoss.agentos.encryption.FieldEncryptor
import io.whozoss.agentos.feedback.FeedbackNodeNeo4jRepository
import io.whozoss.agentos.feedback.FeedbackRepository
import io.whozoss.agentos.feedback.Neo4jFeedbackRepository
import io.whozoss.agentos.git.CaseResourceBindingNodeNeo4jRepository
import io.whozoss.agentos.git.CaseResourceBindingRepository
import io.whozoss.agentos.git.Neo4jCaseResourceBindingRepository
import io.whozoss.agentos.git.Neo4jRepositoryCheckoutRepository
import io.whozoss.agentos.git.RepositoryCheckoutNodeNeo4jRepository
import io.whozoss.agentos.git.RepositoryCheckoutRepository
import io.whozoss.agentos.integrationConfig.FilesystemIntegrationConfigRepository
import io.whozoss.agentos.integrationConfig.IntegrationConfigNodeNeo4jRepository
import io.whozoss.agentos.integrationConfig.IntegrationConfigRepository
import io.whozoss.agentos.integrationConfig.Neo4jIntegrationConfigRepository
import io.whozoss.agentos.namespace.NamespaceNodeNeo4jRepository
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.namespace.Neo4jNamespaceRepository
import io.whozoss.agentos.notification.Neo4jNotificationPreferenceRepository
import io.whozoss.agentos.notification.Neo4jNotificationRepository
import io.whozoss.agentos.notification.NotificationDeliveryNodeNeo4jRepository
import io.whozoss.agentos.notification.NotificationNodeNeo4jRepository
import io.whozoss.agentos.notification.NotificationPreferenceNodeNeo4jRepository
import io.whozoss.agentos.notification.NotificationPreferenceRepository
import io.whozoss.agentos.notification.NotificationRepository
import io.whozoss.agentos.notification.admin.Neo4jNotificationSettingRepository
import io.whozoss.agentos.notification.admin.NotificationChannelSettingNodeNeo4jRepository
import io.whozoss.agentos.notification.admin.NotificationSettingRepository
import io.whozoss.agentos.notification.admin.NotificationTypeSettingNodeNeo4jRepository
import io.whozoss.agentos.permissions.FavoriteRepository
import io.whozoss.agentos.permissions.Neo4jFavoriteRepository
import io.whozoss.agentos.permissions.Neo4jPermissionRepository
import io.whozoss.agentos.permissions.PermissionNodeNeo4jRepository
import io.whozoss.agentos.permissions.PermissionRepository
import io.whozoss.agentos.persistence.Neo4jChildLinkService
import io.whozoss.agentos.prompt.FilesystemPromptRepository
import io.whozoss.agentos.prompt.Neo4jPromptRepository
import io.whozoss.agentos.prompt.PromptNodeNeo4jRepository
import io.whozoss.agentos.prompt.PromptRepository
import io.whozoss.agentos.scheduledPrompt.Neo4jScheduledPromptRepository
import io.whozoss.agentos.scheduledPrompt.Neo4jScheduledPromptRunRepository
import io.whozoss.agentos.scheduledPrompt.Neo4jScheduledPromptUserRunRepository
import io.whozoss.agentos.scheduledPrompt.ScheduledPromptNodeNeo4jRepository
import io.whozoss.agentos.scheduledPrompt.ScheduledPromptRepository
import io.whozoss.agentos.scheduledPrompt.ScheduledPromptRunNodeNeo4jRepository
import io.whozoss.agentos.scheduledPrompt.ScheduledPromptRunRepository
import io.whozoss.agentos.scheduledPrompt.ScheduledPromptUserRunNodeNeo4jRepository
import io.whozoss.agentos.scheduledPrompt.ScheduledPromptUserRunRepository
import io.whozoss.agentos.skill.FilesystemSkillRepository
import io.whozoss.agentos.skill.Neo4jSkillRepository
import io.whozoss.agentos.skill.SkillNodeNeo4jRepository
import io.whozoss.agentos.skill.SkillRepository
import io.whozoss.agentos.usage.Neo4jUsageRecordRepository
import io.whozoss.agentos.usage.UsageRecordNodeNeo4jRepository
import io.whozoss.agentos.usage.UsageRecordRepository
import io.whozoss.agentos.user.Neo4jUserRepository
import io.whozoss.agentos.user.UserNodeNeo4jRepository
import io.whozoss.agentos.user.UserRepository
import io.whozoss.agentos.userGroup.Neo4jUserGroupRepository
import io.whozoss.agentos.userGroup.UserGroupNodeNeo4jRepository
import io.whozoss.agentos.userGroup.UserGroupRepository
import mu.KLogging
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.CommandLineRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.data.neo4j.config.EnableNeo4jAuditing
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.data.neo4j.core.Neo4jTemplate
import org.springframework.data.neo4j.repository.config.EnableNeo4jRepositories
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * Registers Neo4j-backed repository beans.
 *
 * Active for both persistence modes that use a live Neo4j engine:
 * - `neo4j`           standalone server (Docker / remote); Driver from Spring Boot auto-config
 * - `embedded-neo4j`  in-process engine; Driver from EmbeddedNeo4jConfiguration
 *
 * In both cases a Driver bean is present before this configuration runs,
 * so Spring Data Neo4j SDN repositories resolve correctly.
 *
 * For `neo4j` mode configure:
 *   spring.neo4j.uri / spring.neo4j.authentication.*
 * Start a local server: `docker compose up neo4j`
 *
 */
@Configuration
@EnableNeo4jAuditing
@EnableConfigurationProperties(PersistenceConfigProperties::class)
@ConditionalOnExpression(
    "'\${agentos.persistence.mode:embedded-neo4j}' == 'neo4j' " +
        "or '\${agentos.persistence.mode:embedded-neo4j}' == 'embedded-neo4j'",
)
@EnableNeo4jRepositories(
    basePackages = [
        "io.whozoss.agentos.agentConfig",
        "io.whozoss.agentos.aiModel",
        "io.whozoss.agentos.aiProvider",
        "io.whozoss.agentos.user",
        "io.whozoss.agentos.namespace",
        "io.whozoss.agentos.caseFlow",
        "io.whozoss.agentos.caseEvent",
        "io.whozoss.agentos.feedback",
        "io.whozoss.agentos.git",
        "io.whozoss.agentos.integrationConfig",
        "io.whozoss.agentos.permissions",
        "io.whozoss.agentos.prompt",
        "io.whozoss.agentos.skill",
        "io.whozoss.agentos.userGroup",
        "io.whozoss.agentos.authSetting",
        "io.whozoss.agentos.credential",
        "io.whozoss.agentos.scheduledPrompt",
        "io.whozoss.agentos.usage",
        "io.whozoss.agentos.notification",
    ],
)
class Neo4jPersistenceConfiguration {
    @Bean
    fun neo4jAgentConfigRepository(
        agentConfigNodeNeo4jRepository: AgentConfigNodeNeo4jRepository,
        childLinkService: Neo4jChildLinkService,
        namespaceRepository: NamespaceRepository,
        @Qualifier("yamlMapper") yamlMapper: ObjectMapper,
    ): AgentConfigRepository {
        logger.info { "[Persistence] Neo4jAgentConfigRepository active (filesystem augmentation enabled)" }
        return FilesystemAgentConfigRepository(
            delegate = Neo4jAgentConfigRepository(agentConfigNodeNeo4jRepository, childLinkService),
            namespaceRepository = namespaceRepository,
            yamlMapper = yamlMapper,
        )
    }

    @Bean
    fun neo4jNamespaceRepository(namespaceNodeNeo4jRepository: NamespaceNodeNeo4jRepository): NamespaceRepository {
        logger.info { "[Persistence] Neo4jNamespaceRepository active" }
        return Neo4jNamespaceRepository(namespaceNodeNeo4jRepository)
    }

    @Bean
    fun neo4jRepositoryCheckoutRepository(
        repositoryCheckoutNodeNeo4jRepository: RepositoryCheckoutNodeNeo4jRepository,
        childLinkService: Neo4jChildLinkService,
    ): RepositoryCheckoutRepository {
        logger.info { "[Persistence] Neo4jRepositoryCheckoutRepository active" }
        return Neo4jRepositoryCheckoutRepository(repositoryCheckoutNodeNeo4jRepository, childLinkService)
    }

    /** Case-family workspace bindings: registered only with `agentos.git.workspaces.enabled`. */
    @Bean
    @ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
    fun neo4jCaseResourceBindingRepository(
        caseResourceBindingNodeNeo4jRepository: CaseResourceBindingNodeNeo4jRepository,
    ): CaseResourceBindingRepository {
        logger.info { "[Persistence] Neo4jCaseResourceBindingRepository active" }
        return Neo4jCaseResourceBindingRepository(caseResourceBindingNodeNeo4jRepository)
    }

    @Bean
    fun neo4jCaseRepository(
        caseNodeNeo4jRepository: CaseNodeNeo4jRepository,
        childLinkService: Neo4jChildLinkService,
        clock: Clock,
    ): CaseRepository {
        logger.info { "[Persistence] Neo4jCaseRepository active" }
        return Neo4jCaseRepository(
            caseNodeNeo4jRepository = caseNodeNeo4jRepository,
            childLinkService = childLinkService,
            clock = clock,
        )
    }

    @Bean
    fun neo4jCaseEventRepository(
        caseEventNodeNeo4jRepository: CaseEventNodeNeo4jRepository,
        objectMapper: ObjectMapper,
        childLinkService: Neo4jChildLinkService,
    ): CaseEventRepository {
        logger.info { "[Persistence] Neo4jCaseEventRepository active" }
        val mapper = CaseEventNodeMapper(MessageContentSerializer(objectMapper))
        return Neo4jCaseEventRepository(caseEventNodeNeo4jRepository, mapper, childLinkService)
    }

    @Bean
    fun neo4jUserRepository(
        userNodeNeo4jRepository: UserNodeNeo4jRepository,
        neo4jTemplate: Neo4jTemplate,
    ): UserRepository {
        logger.info { "[Persistence] Neo4jUserRepository active" }
        return Neo4jUserRepository(userNodeNeo4jRepository, neo4jTemplate)
    }

    @Bean
    fun neo4jPermissionRepository(permissionNodeNeo4jRepository: PermissionNodeNeo4jRepository): PermissionRepository {
        logger.info { "[Persistence] Neo4jPermissionRepository active" }
        return Neo4jPermissionRepository(permissionNodeNeo4jRepository)
    }

    @Bean
    fun neo4jFavoriteRepository(
        caseNodeNeo4jRepository: CaseNodeNeo4jRepository,
        namespaceNodeNeo4jRepository: NamespaceNodeNeo4jRepository,
    ): FavoriteRepository {
        logger.info { "[Persistence] Neo4jFavoriteRepository active" }
        return Neo4jFavoriteRepository(caseNodeNeo4jRepository, namespaceNodeNeo4jRepository)
    }

    /**
     * Inner Neo4j-backed bean, declared explicitly so that Spring AOP can proxy it and honour
     * the [org.springframework.transaction.annotation.Transactional] boundaries declared on
     * [Neo4jIntegrationConfigRepository.save] and [Neo4jIntegrationConfigRepository.deleteByParent].
     *
     * If this bean were constructed inline (via `Neo4jIntegrationConfigRepository(...)` inside
     * the outer factory method), it would not be managed by Spring and the AOP proxy would never
     * be applied, silently disabling rollback semantics.
     */
    @Bean
    fun neo4jIntegrationConfigRepositoryDelegate(
        integrationConfigNodeNeo4jRepository: IntegrationConfigNodeNeo4jRepository,
        objectMapper: ObjectMapper,
        childLinkService: Neo4jChildLinkService,
    ): Neo4jIntegrationConfigRepository =
        Neo4jIntegrationConfigRepository(integrationConfigNodeNeo4jRepository, objectMapper, childLinkService)

    @Bean
    @Primary
    fun neo4jIntegrationConfigRepository(
        neo4jIntegrationConfigRepositoryDelegate: Neo4jIntegrationConfigRepository,
        namespaceRepository: NamespaceRepository,
        @Qualifier("yamlMapper") yamlMapper: ObjectMapper,
    ): IntegrationConfigRepository {
        logger.info { "[Persistence] Neo4jIntegrationConfigRepository active (filesystem augmentation enabled)" }
        return FilesystemIntegrationConfigRepository(
            delegate = neo4jIntegrationConfigRepositoryDelegate,
            namespaceRepository = namespaceRepository,
            yamlMapper = yamlMapper,
        )
    }

    @Bean
    fun neo4jCredentialRepository(
        credentialNodeNeo4jRepository: CredentialNodeNeo4jRepository,
        fieldEncryptor: FieldEncryptor,
        objectMapper: ObjectMapper,
    ): CredentialRepository {
        logger.info { "[Persistence] Neo4jCredentialRepository active" }
        return Neo4jCredentialRepository(credentialNodeNeo4jRepository, fieldEncryptor, objectMapper)
    }

    @Bean
    fun neo4jAuthSettingRepository(
        authSettingNodeNeo4jRepository: AuthSettingNodeNeo4jRepository,
        childLinkService: Neo4jChildLinkService,
        fieldEncryptor: FieldEncryptor,
    ): AuthSettingRepository {
        logger.info { "[Persistence] Neo4jAuthSettingRepository active" }
        return Neo4jAuthSettingRepository(authSettingNodeNeo4jRepository, childLinkService, fieldEncryptor)
    }

    @Bean
    fun neo4jAiProviderRepository(
        aiProviderNodeNeo4JRepository: AiProviderNodeNeo4jRepository,
        childLinkService: Neo4jChildLinkService,
    ): AiProviderRepository {
        logger.info { "[Persistence] Neo4jAiProviderRepository active" }
        return Neo4jAiProviderRepository(aiProviderNodeNeo4JRepository, childLinkService)
    }

    @Bean
    fun neo4jUserGroupRepository(
        userGroupNodeNeo4jRepository: UserGroupNodeNeo4jRepository,
        childLinkService: Neo4jChildLinkService,
        neo4jClient: Neo4jClient,
    ): UserGroupRepository {
        logger.info { "[Persistence] Neo4jUserGroupRepository active" }
        return Neo4jUserGroupRepository(userGroupNodeNeo4jRepository, childLinkService, neo4jClient)
    }

    @Bean
    fun neo4jFeedbackRepository(
        feedbackNodeNeo4jRepository: FeedbackNodeNeo4jRepository,
        childLinkService: Neo4jChildLinkService,
    ): FeedbackRepository {
        logger.info { "[Persistence] Neo4jFeedbackRepository active" }
        return Neo4jFeedbackRepository(feedbackNodeNeo4jRepository, childLinkService)
    }

    /**
     * Inner Neo4j-backed bean, declared explicitly so that Spring AOP can proxy it and honour
     * the [org.springframework.transaction.annotation.Transactional] boundaries declared on
     * [Neo4jPromptRepository.save] and [Neo4jPromptRepository.deleteByParent].
     *
     * If this bean were constructed inline (via `Neo4jPromptRepository(...)` inside the outer
     * factory method), it would not be managed by Spring and the AOP proxy would never be
     * applied, silently disabling rollback semantics. This matters for [Neo4jPromptRepository.save]
     * in particular: it creates the Prompt node then the BELONGS_TO edges to the namespace and
     * the agent as two separate Neo4j operations — without a transaction, a failure on the edge
     * step would leave an orphan Prompt node behind.
     */
    @Bean
    fun neo4jPromptRepositoryDelegate(
        promptNodeNeo4jRepository: PromptNodeNeo4jRepository,
        objectMapper: ObjectMapper,
        childLinkService: Neo4jChildLinkService,
    ): Neo4jPromptRepository = Neo4jPromptRepository(promptNodeNeo4jRepository, objectMapper, childLinkService)

    @Bean
    @Primary
    fun neo4jPromptRepository(
        neo4jPromptRepositoryDelegate: Neo4jPromptRepository,
        namespaceRepository: NamespaceRepository,
        @Qualifier("yamlMapper") yamlMapper: ObjectMapper,
    ): PromptRepository {
        logger.info { "[Persistence] Neo4jPromptRepository active (filesystem augmentation enabled)" }
        return FilesystemPromptRepository(
            delegate = neo4jPromptRepositoryDelegate,
            namespaceRepository = namespaceRepository,
            yamlMapper = yamlMapper,
        )
    }

    /**
     * Inner Neo4j-backed bean, declared explicitly so that Spring AOP can proxy it and honour
     * the [org.springframework.transaction.annotation.Transactional] boundaries declared on
     * [Neo4jSkillRepository.save] and [Neo4jSkillRepository.deleteByParent].
     *
     * If this bean were constructed inline (via `Neo4jSkillRepository(...)` inside the outer
     * factory method), it would not be managed by Spring and the AOP proxy would never be
     * applied, silently disabling rollback semantics. This matters for [Neo4jSkillRepository.save]
     * in particular: it creates the Skill node then the BELONGS_TO edge to the namespace as two
     * separate Neo4j operations — without a transaction, a failure on the edge step would leave
     * an orphan Skill node behind.
     */
    @Bean
    fun neo4jSkillRepositoryDelegate(
        skillNodeNeo4jRepository: SkillNodeNeo4jRepository,
        childLinkService: Neo4jChildLinkService,
    ): Neo4jSkillRepository = Neo4jSkillRepository(skillNodeNeo4jRepository, childLinkService)

    @Bean
    @Primary
    fun neo4jSkillRepository(
        neo4jSkillRepositoryDelegate: Neo4jSkillRepository,
        namespaceRepository: NamespaceRepository,
        @Qualifier("yamlMapper") yamlMapper: ObjectMapper,
    ): SkillRepository {
        logger.info { "[Persistence] Neo4jSkillRepository active (filesystem augmentation enabled)" }
        return FilesystemSkillRepository(
            delegate = neo4jSkillRepositoryDelegate,
            namespaceRepository = namespaceRepository,
            yamlMapper = yamlMapper,
        )
    }

    @Bean
    fun neo4jScheduledPromptRepository(
        scheduledPromptNodeNeo4jRepository: ScheduledPromptNodeNeo4jRepository,
        childLinkService: Neo4jChildLinkService,
    ): ScheduledPromptRepository {
        logger.info { "[Persistence] Neo4jScheduledPromptRepository active" }
        return Neo4jScheduledPromptRepository(scheduledPromptNodeNeo4jRepository, childLinkService)
    }

    @Bean
    fun neo4jAiModelRepository(
        aiModelNodeNeo4JRepository: AiModelNodeNeo4jRepository,
        childLinkService: Neo4jChildLinkService,
        namespaceRepository: NamespaceRepository,
        aiProviderRepository: AiProviderRepository,
        @Qualifier("yamlMapper") yamlMapper: ObjectMapper,
    ): AiModelRepository {
        logger.info { "[Persistence] Neo4jAiModelRepository active (filesystem augmentation enabled)" }
        return FilesystemAiModelRepository(
            delegate = Neo4JAiModelRepository(aiModelNodeNeo4JRepository, childLinkService),
            namespaceRepository = namespaceRepository,
            aiProviderRepository = aiProviderRepository,
            yamlMapper = yamlMapper,
        )
    }

    @Bean
    fun neo4jScheduledPromptRunRepository(
        scheduledPromptRunNodeNeo4jRepository: ScheduledPromptRunNodeNeo4jRepository,
    ): ScheduledPromptRunRepository {
        logger.info { "[Persistence] Neo4jScheduledPromptRunRepository active" }
        return Neo4jScheduledPromptRunRepository(scheduledPromptRunNodeNeo4jRepository)
    }

    @Bean
    fun neo4jUsageRecordRepository(
        usageRecordNodeNeo4jRepository: UsageRecordNodeNeo4jRepository,
        childLinkService: Neo4jChildLinkService,
    ): UsageRecordRepository {
        logger.info { "[Persistence] Neo4jUsageRecordRepository active" }
        return Neo4jUsageRecordRepository(usageRecordNodeNeo4jRepository, childLinkService)
    }

    @Bean
    fun neo4jNotificationRepository(
        notificationNodeNeo4jRepository: NotificationNodeNeo4jRepository,
        notificationDeliveryNodeNeo4jRepository: NotificationDeliveryNodeNeo4jRepository,
        childLinkService: Neo4jChildLinkService,
        objectMapper: ObjectMapper,
    ): NotificationRepository {
        logger.info { "[Persistence] Neo4jNotificationRepository active" }
        return Neo4jNotificationRepository(
            notificationNodeNeo4jRepository,
            notificationDeliveryNodeNeo4jRepository,
            childLinkService,
            objectMapper,
        )
    }

    @Bean
    fun neo4jNotificationPreferenceRepository(
        notificationPreferenceNodeNeo4jRepository: NotificationPreferenceNodeNeo4jRepository,
    ): NotificationPreferenceRepository {
        logger.info { "[Persistence] Neo4jNotificationPreferenceRepository active" }
        return Neo4jNotificationPreferenceRepository(notificationPreferenceNodeNeo4jRepository)
    }

    @Bean
    fun neo4jNotificationSettingRepository(
        channelSettingNodeNeo4jRepository: NotificationChannelSettingNodeNeo4jRepository,
        typeSettingNodeNeo4jRepository: NotificationTypeSettingNodeNeo4jRepository,
        fieldEncryptor: FieldEncryptor,
        objectMapper: ObjectMapper,
    ): NotificationSettingRepository {
        logger.info { "[Persistence] Neo4jNotificationSettingRepository active" }
        return Neo4jNotificationSettingRepository(
            channelSettingNodeNeo4jRepository,
            typeSettingNodeNeo4jRepository,
            fieldEncryptor,
            objectMapper,
        )
    }

    @Bean
    fun neo4jScheduledPromptUserRunRepository(
        scheduledPromptUserRunNodeNeo4jRepository: ScheduledPromptUserRunNodeNeo4jRepository,
    ): ScheduledPromptUserRunRepository {
        logger.info { "[Persistence] Neo4jScheduledPromptUserRunRepository active" }
        return Neo4jScheduledPromptUserRunRepository(scheduledPromptUserRunNodeNeo4jRepository)
    }

    /**
     * One-time migration: copies `maxTokens → maxCompletionTokens` on AiModel nodes that were
     * populated before the rename.
     *
     * The legacy `maxTokens` property is left untouched on the node so that any tooling or
     * rollback path that still reads it keeps working.
     *
     * A separate marker prevents a later restart from restoring the legacy value when
     * the user intentionally clears maxCompletionTokens to use the provider default.
     * Models with an explicit completion limit are marked too, preserving that limit.
     * SDN retains both unmapped properties when saving an AiModelNode.
     */
    @Bean
    fun migrateAiModelMaxTokens(neo4jClient: Neo4jClient): CommandLineRunner =
        CommandLineRunner {
            val result =
                neo4jClient
                    .query(
                        """
                        MATCH (m:AiModel)
                        WHERE m.maxTokens IS NOT NULL AND coalesce(m.maxCompletionTokensMigrated, false) = false
                        SET m.maxCompletionTokens = coalesce(m.maxCompletionTokens, m.maxTokens),
                            m.maxCompletionTokensMigrated = true
                        RETURN count(m) AS migrated
                        """.trimIndent(),
                    ).fetch()
                    .one()
            val count = result.map { it["migrated"] as Long }.orElse(0L) ?: 0L
            if (count > 0L) {
                logger.info { "[Migration] Migrated maxTokens → maxCompletionTokens on $count AiModel node(s)" }
            } else {
                logger.debug { "[Migration] No AiModel nodes needed maxTokens → maxCompletionTokens migration" }
            }
        }

    /**
     * One-time migration: sets `supportsAdvancedExecution` on AiModel nodes persisted before the
     * property existed. A model used by at least one persisted ADVANCED agent gets `true`, every other
     * one `false` (see [AiModelAdvancedExecutionMigration] for the linking rules).
     *
     * The missing property is the marker: each migrated node gets an explicit boolean, and nodes saved
     * by the current code always carry one, so a restart never overrides an admin's choice. The linking
     * rule (alias then apiName, scope then priority, per agent namespace) is too involved for a single
     * Cypher statement, hence a Kotlin runner reading nodes through [Neo4jClient].
     */
    @Bean
    fun migrateAiModelSupportsAdvancedExecution(neo4jClient: Neo4jClient): CommandLineRunner =
        CommandLineRunner { AiModelAdvancedExecutionMigration(neo4jClient).run() }

    /**
     * One-time migration: converts legacy `[:STARRED]` plain edges to
     * `[:WATCHES]` relationship-with-properties edges.
     *
     * Sets `favorite = true` on the new edge (the original edge carried no properties).
     * The migration is idempotent: `MERGE` on `[:WATCHES]` ensures that if the edge
     * already exists (from a previous partial migration), only `favorite` is SET —
     * `readAt` is left untouched.
     * The legacy `[:STARRED]` edge is deleted after the merge.
     *
     * Runs once at startup and is a no-op when no `[:STARRED]` edges remain.
     */
    @Bean
    fun migrateStarredEdges(neo4jClient: Neo4jClient): CommandLineRunner =
        CommandLineRunner {
            val result =
                neo4jClient
                    .query(
                        """
                        MATCH (u:User)-[s:STARRED]->(c:Case)
                        MERGE (u)-[state:WATCHES]->(c)
                        SET state.favorite = true
                        DELETE s
                        RETURN count(s) AS migrated
                        """.trimIndent(),
                    ).fetch()
                    .one()
            val count = result.map { it["migrated"] as Long }.orElse(0L) ?: 0L
            if (count > 0L) {
                logger.info { "[Migration] Converted $count [:STARRED] edges to [:WATCHES]" }
            } else {
                logger.debug { "[Migration] No legacy [:STARRED] edges found — nothing to migrate" }
            }
        }

    /**
     * One-time initialisation: creates `[:WATCHES]` edges with `readAt = now` for every
     * `(User)-[:ADMIN|MEMBER]->(Case)` relation in the database that has no WATCHES edge yet.
     *
     * This prevents cases that existed before the read-state feature was introduced from
     * appearing as "unread" for all their members on first startup.
     *
     * Idempotency is guaranteed by a `(:CompletedMigration {id: 'readAtFeat20260908'})` flag
     * node in Neo4j: the node is created (MERGE ON CREATE) on the first run and the heavy
     * WATCHES backfill only executes when the node is brand-new. On every subsequent startup
     * the flag node already exists, the WITH/WHERE clause filters it out, and the body of the
     * migration is never reached.
     *
     * Runs after [migrateStarredEdges] (via bean dependency) so that edges converted from
     * `[:STARRED]` — which carry `readAt = null` — are also initialised here.
     */
    @Bean
    fun initCaseReadAt(
        neo4jClient: Neo4jClient,
        clock: Clock,
        @Suppress("UNUSED_PARAMETER") migrateStarredEdges: CommandLineRunner,
    ): CommandLineRunner =
        CommandLineRunner {
            // Neo4j driver does not accept java.time.Instant directly — convert to ZonedDateTime
            // (stored as a Neo4j DateTime value) so the driver can serialise it correctly.
            val now = Instant.now(clock).atZone(ZoneOffset.UTC)
            // The flag node ensures this migration runs exactly once across all restarts.
            // ON CREATE SET flag.isNew = true marks the node as brand-new; the WITH/WHERE
            // clause lets the rest of the query through only on that first creation.
            // On every subsequent startup the MERGE matches the existing node (isNew absent),
            // the WHERE filters it out, and the MATCH below never executes.
            val result =
                neo4jClient
                    .query(
                        $$"""
                        MERGE (flag:CompletedMigration {id: 'readAtFeat20260908'})
                        ON CREATE SET flag.isNew = true
                        WITH flag
                        WHERE flag.isNew = true
                        REMOVE flag.isNew
                        WITH count(flag) AS guard
                        MATCH (u:User)-[:ADMIN|MEMBER]->(c:Case)
                        WHERE (c.removed IS NULL OR c.removed = false) and guard > 0
                        MERGE (u)-[s:WATCHES]->(c)
                        ON CREATE SET s.readAt = $readAt
                        ON MATCH SET s.readAt = CASE WHEN s.readAt IS NULL THEN $readAt ELSE s.readAt END
                        RETURN count(c) AS initialised
                        """.trimIndent(),
                    ).bind(now)
                    .to("readAt")
                    .fetch()
                    .one()
            val count = result.map { it["initialised"] as Long }.orElse(0L) ?: 0L
            if (count > 0L) {
                logger.info { "[Migration] Initialised readAt on $count WATCHES edges" }
            } else {
                logger.debug { "[Migration] readAtFeat20260908 already applied — skipping" }
            }
        }

    /**
     * One-time migration: a user now has exactly one favorite namespace, so every namespace favorite stored under
     * the previous "several stars" rule is cleared. Case favorites (`WATCHES` to a `Case`) are not touched.
     *
     * The favorite is then resolved and persisted lazily by `NamespaceController.listAll`: from the user's next
     * load it is the first namespace of their list (personal first, then by name).
     *
     * Idempotency is guaranteed by a `(:CompletedMigration {id: 'singleNamespaceFavorite20261217'})` flag node, with
     * the same pattern as [initCaseReadAt]: a favorite set after the first run survives later restarts.
     */
    @Bean
    fun resetNamespaceFavorites(neo4jClient: Neo4jClient): CommandLineRunner =
        CommandLineRunner {
            val result =
                neo4jClient
                    .query(
                        """
                        MERGE (flag:CompletedMigration {id: 'singleNamespaceFavorite20261217'})
                        ON CREATE SET flag.isNew = true
                        WITH flag
                        WHERE flag.isNew = true
                        REMOVE flag.isNew
                        WITH count(flag) AS guard
                        OPTIONAL MATCH (:User)-[w:WATCHES]->(:Namespace)
                        WHERE guard > 0 AND w.favorite = true
                        SET w.favorite = false
                        RETURN count(w) AS reset
                        """.trimIndent(),
                    ).fetch()
                    .one()
            val count = result.map { it["reset"] as Long }.orElse(0L) ?: 0L
            when {
                count > 0L -> logger.info { "[Migration] Reset $count namespace favorite(s): one is now resolved per user" }
                else -> logger.debug { "[Migration] singleNamespaceFavorite20261217 nothing to reset" }
            }
        }

    companion object : KLogging()
}
