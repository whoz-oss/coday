package io.whozoss.agentos.git

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.exchange.DefaultExchangeRootResolver
import io.whozoss.agentos.exchange.ExchangeRootResolver
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.integrationConfig.NamespaceConfigPathResolver
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.security.SuperAdminCallerSpec
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import java.util.UUID

/**
 * With `agentos.git.workspaces.enabled=true`, the exchange is still each case's own: the Git feature adds
 * a workspace resolver beside the exchange one, and replaces nothing of it.
 *
 * This is the Spring wiring of the decision that the exchange never depends on the case hierarchy nor on a
 * worktree. [CaseWorkspaceResolverSpec] covers the Git side.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
@TestPropertySource(properties = ["agentos.git.workspaces.enabled=true"])
class GitWorkspacesExchangeWiringSpec : SuperAdminCallerSpec() {
    @Autowired
    lateinit var context: ApplicationContext

    @Autowired
    lateinit var exchangeRootResolver: ExchangeRootResolver

    @Autowired
    lateinit var storage: ExchangeStorageService

    @Autowired
    lateinit var configPathResolver: NamespaceConfigPathResolver

    init {
        "the exchange resolver is the default one, and the Git workspace resolver is not an exchange resolver" {
            exchangeRootResolver.shouldBeInstanceOf<DefaultExchangeRootResolver>()
            context.getBeansOfType(ExchangeRootResolver::class.java).values.map { it::class } shouldBe
                listOf(DefaultExchangeRootResolver::class)
            context.getBeanNamesForType(CaseWorkspaceResolver::class.java).size shouldBe 1
            (context.getBean(CaseWorkspaceResolver::class.java) is ExchangeRootResolver) shouldBe false
        }

        "the exchange of a sub-case of an equipped family is its own directory, never its root's" {
            val namespaceId = UUID.randomUUID()
            val root = Case(metadata = EntityMetadata(), namespaceId = namespaceId, title = "Equipped root")
            val child = Case(metadata = EntityMetadata(), namespaceId = namespaceId, title = "Sub-case", parentCaseId = root.id, environmentId = root.id)
            // The family is equipped: nothing the exchange does may depend on that.
            val environments = context.getBean(WorkEnvironmentService::class.java)
            environments.create(
                WorkEnvironment(
                    metadata = EntityMetadata(id = root.id),
                    createdForCaseId = root.id,
                    namespaceId = namespaceId,
                    integrationConfigId = UUID.randomUUID(),
                    status = CaseResourceStatus.PREPARING,
                ),
            )

            val rootExchange = exchangeRootResolver.resolve(root)
            val childExchange = exchangeRootResolver.resolve(child)

            rootExchange.ownerCaseId shouldBe root.id
            childExchange.ownerCaseId shouldBe child.id
            childExchange.path shouldBe storage.caseRoot(namespaceId, child.id, child.metadata.created)
            childExchange.path shouldNotBe rootExchange.path
            // Not even a workspace that is still being prepared makes the exchange unavailable.
            rootExchange.unavailableReason shouldBe null
            childExchange.unavailableReason shouldBe null
            // File mutations take no family lock: they run while the family's workspace lock is held.
            val ran =
                WorkspaceLifecycleLocks.withEnvironment(root.id) {
                    exchangeRootResolver.withFileMutation(child) { it.ownerCaseId }
                }
            ran shouldBe child.id
        }

        "the config path resolver is the Git one on such an instance" {
            configPathResolver.shouldBeInstanceOf<CaseWorkspaceConfigPathResolver>().shouldNotBeNull()
        }
    }
}
