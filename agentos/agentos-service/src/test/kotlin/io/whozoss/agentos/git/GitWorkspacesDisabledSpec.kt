package io.whozoss.agentos.git

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.whozoss.agentos.agent.RunIntegrationCustomizer
import io.whozoss.agentos.caseFlow.CaseLaunchGate
import io.whozoss.agentos.caseFlow.CaseWorkspaceProvisioning
import io.whozoss.agentos.exchange.DefaultExchangeRootResolver
import io.whozoss.agentos.exchange.ExchangePathRunIntegration
import io.whozoss.agentos.exchange.ExchangeRootResolver
import io.whozoss.agentos.integrationConfig.EnvironmentTokenRunIntegration
import io.whozoss.agentos.integrationConfig.DefaultNamespaceConfigPathResolver
import io.whozoss.agentos.integrationConfig.NamespaceConfigPathResolver
import io.whozoss.agentos.integrationConfig.NamespaceConfigPathRunIntegration
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.security.SuperAdminCallerSpec
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID

/** `agentos.git.workspaces.enabled` explicitly off: the shipped application.yml turns it on by default. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
@TestPropertySource(properties = ["agentos.git.workspaces.enabled=false"])
class GitWorkspacesDisabledSpec : SuperAdminCallerSpec() {

    @Autowired
    lateinit var context: ApplicationContext

    @Autowired
    lateinit var exchangeRootResolver: ExchangeRootResolver

    @Autowired
    lateinit var mockMvc: MockMvc

    init {
        "without agentos.git.workspaces.enabled no work environment service or repository is registered" {
            context.getBeanNamesForType(WorkEnvironmentService::class.java).toList().shouldBeEmpty()
            context.getBeanNamesForType(WorkEnvironmentRepository::class.java).toList().shouldBeEmpty()
        }

        "without agentos.git.workspaces.enabled no launch gate is installed and cases keep their own Exchange directory" {
            context.getBeanNamesForType(CaseLaunchGate::class.java).toList().shouldBeEmpty()
            exchangeRootResolver.shouldBeInstanceOf<DefaultExchangeRootResolver>()
        }

        // The absent bean is the whole contract: WorkEnvironmentSchemaInitializer is the only
        // declaration of the `work_environment*` constraints and indexes (and runs the migration), so a context
        // without it creates none. Asserting that the database holds none is a claim about every other spec of the
        // run, now that they share one database (EmbeddedNeo4jHarness), and not this spec's to make.
        "without agentos.git.workspaces.enabled the work environment schema initializer and migration are not registered" {
            context.getBeanNamesForType(WorkEnvironmentSchemaInitializer::class.java).toList().shouldBeEmpty()
            context.getBeanNamesForType(WorkEnvironmentMigration::class.java).toList().shouldBeEmpty()
        }

        "without agentos.git.workspaces.enabled no workspace provisioning, cleanup or status bean is loaded" {
            listOf(
                CaseWorkspaceProvisioning::class,
                CaseWorkspaceResolver::class,
                CaseWorkspaceAccess::class,
                CaseWorkspaceConfigPathResolver::class,
                CaseWorkspaceController::class,
                CaseWorktreeProvisioner::class,
                CaseWorkspaceSweep::class,
                GitWorkspaceLifecycleService::class,
                WorktreeSetupRunner::class,
                WorkspaceProcessGuard::class,
                GitWorkspaceStatusService::class,
            ).forEach { type -> context.getBeanNamesForType(type.java).toList().shouldBeEmpty() }
        }

        "without agentos.git.workspaces.enabled a GIT integration reaches runs as configured" {
            // Asserted on the Git customizer itself, not on every RunIntegrationCustomizer: the
            // exchange one below is deliberately unconditional, and the claim here is about GIT.
            context.getBeanNamesForType(GitToolsRunIntegration::class.java).toList().shouldBeEmpty()
        }

        "without agentos.git.workspaces.enabled the config path token means the namespace configPath" {
            // The Git resolver, which makes the token follow a case worktree, is not installed: the default one answers.
            context.getBeansOfType(NamespaceConfigPathResolver::class.java).values.map { it::class } shouldBe
                listOf(DefaultNamespaceConfigPathResolver::class)
        }

        "without agentos.git.workspaces.enabled the config path, exchange path and environment tokens still resolve, and nothing else" {
            // {{CASE_EXCHANGE}} answers through ExchangeRootResolver, which DefaultExchangeRootResolver
            // serves with or without Git workspaces: pointing a BASH integration at the case's own
            // directory must not require equipping anything.
            context.getBeanNamesForType(ExchangePathRunIntegration::class.java).toList().shouldHaveSize(1)
            // The {{NAMESPACE_CONFIG_PATH}} token means the namespace's configPath with or without Git
            // (NamespaceConfigPathRunIntegration), so it resolves on such an instance too.
            // The environment tokens ({{FACTORY_URL}}...)) are operator-declared values with no relation
            // to Git, so they resolve on such an instance too.
            // The assertion this replaced was shouldBeEmpty() on every RunIntegrationCustomizer.
            // Pinning the whole set, by class, is what notices another unconditional customizer
            // rewriting integration parameters on an instance that deliberately runs without Git
            // workspaces.
            context
                .getBeansOfType(RunIntegrationCustomizer::class.java)
                .values
                .map { it::class } shouldContainExactlyInAnyOrder
                listOf(
                    NamespaceConfigPathRunIntegration::class,
                    ExchangePathRunIntegration::class,
                    EnvironmentTokenRunIntegration::class,
                )
        }

        "without agentos.git.workspaces.enabled the workspace routes answer 404" {
            val id = UUID.randomUUID()
            mockMvc.perform(get("/api/cases/$id/workspace")).andExpect(status().isNotFound)
            mockMvc.perform(get("/api/namespaces/$id/workspaces")).andExpect(status().isNotFound)
            mockMvc
                .perform(post("/api/cases/$id/workspace/retry").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound)
        }

        "without agentos.git.workspaces.enabled the configuration route still answers, and reports them off" {
            mockMvc
                .perform(get("/api/git-workspaces-configuration"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.enabled").value(false))
        }
    }
}
