package io.whozoss.agentos.git

import tools.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.authSetting.AuthSettingService
import io.whozoss.agentos.authSetting.BearerTokenAuthSetting
import io.whozoss.agentos.authSetting.OAuthRegisteredAuthSetting
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConfigNotFoundException
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.git.core.GitCommandRunner
import io.whozoss.agentos.git.core.GitCredentials
import io.whozoss.agentos.git.core.GitExecutionProperties
import io.whozoss.agentos.git.core.GitRemoteUrlValidator
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigMergeStrategy
import io.whozoss.agentos.integrationConfig.IntegrationConfigRepository
import io.whozoss.agentos.integrationConfig.IntegrationConfigScopePolicy
import io.whozoss.agentos.integrationConfig.IntegrationConfigServiceImpl
import io.whozoss.agentos.integrationConfig.IntegrationsProperties
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.permissions.ScopedAccessPolicy
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.util.UUID

class GitServiceAccountResolverSpec : StringSpec({
    val namespaceId = UUID.randomUUID()
    val settings = GitRepositorySettings(UUID.randomUUID(), namespaceId, "https://example.com/repo.git", "main", UUID.randomUUID(), autoWorktreeForRootCases = false, setupCommand = null)
    val authSettings = mockk<AuthSettingService>()
    val resolver = GitServiceAccountResolver(authSettings)
    val shared = BearerTokenAuthSetting(namespaceId = namespaceId, name = "service", token = "fixture-token")
    val byName = settings.copy(serviceAuthSettingId = null, serviceAuthSettingName = "GITHUB_TOKEN")
    val actingUser = UUID.randomUUID()

    "a namespace shared token resolves by its configured UUID" {
        every { authSettings.findById(settings.serviceAuthSettingId!!, any()) } returns shared
        resolver.resolve(settings, null) shouldBe GitCredentials.UsernamePassword("x-access-token", "fixture-token")
    }
    "a legacy UUID is resolved the same way whoever acts, and personal and out of namespace credentials stay refused" {
        listOf(shared.copy(userId = UUID.randomUUID()), shared.copy(namespaceId = UUID.randomUUID()), shared.copy(namespaceId = null)).forEach { auth ->
            every { authSettings.findById(settings.serviceAuthSettingId!!, any()) } returns auth
            shouldThrow<BadRequestException> { resolver.resolve(settings, null) }
            shouldThrow<BadRequestException> { resolver.resolve(settings, actingUser) }
        }
    }
    "deleted or empty service credentials fail before a Git process starts" {
        every { authSettings.findById(settings.serviceAuthSettingId!!, any()) } returns null
        shouldThrow<BadRequestException> { resolver.resolve(settings, null) }
        every { authSettings.findById(settings.serviceAuthSettingId!!, any()) } returns shared.copy(token = "")
        shouldThrow<BadRequestException> { resolver.resolve(settings, null) }
    }
    "control characters in Git credentials are rejected without exposing their values" {
        listOf("\n", "\r", "\u0000", "\t", "\u007f", "\u0085").forEach { control ->
            val secret = "synthetic-git-token$control"
            every { authSettings.findById(settings.serviceAuthSettingId!!, any()) } returns shared.copy(token = secret)
            val failure = shouldThrow<BadRequestException> { resolver.resolve(settings, null) }
            failure.message!! shouldNotContain "synthetic-git-token"
            failure.cause shouldBe null
        }
    }
    "valid credentials are not silently trimmed" {
        val secret = " valid-password "
        every { authSettings.findById(settings.serviceAuthSettingId!!, any()) } returns shared.copy(token = secret)
        resolver.resolve(settings, null).secret shouldBe secret
    }
    "existing workspace snapshots use a replacement namespace service account" {
        val replacementId = UUID.randomUUID()
        val associations = mockk<GitRepositoryAssociationService> {
            every { findSettings(namespaceId) } returns settings.copy(serviceAuthSettingId = replacementId)
        }
        val store = mockk<AuthSettingService> {
            every { findById(replacementId, any()) } returns shared.copy(token = "replacement-token")
        }
        GitServiceAccountResolver(store, associations).resolve(settings, null) shouldBe
            GitCredentials.UsernamePassword("x-access-token", "replacement-token")
        verify(exactly = 0) { store.findById(settings.serviceAuthSettingId!!, any()) }
    }

    "by name, a user resolves through the four layers, so a platform or personal setting is accepted" {
        listOf(shared, shared.copy(namespaceId = null), shared.copy(userId = actingUser)).forEach { layer ->
            val store = mockk<AuthSettingService> {
                every { resolveAuthSetting(namespaceId, actingUser, "GITHUB_TOKEN") } returns layer.copy(name = "GITHUB_TOKEN")
            }
            GitServiceAccountResolver(store).resolve(byName, actingUser) shouldBe
                GitCredentials.UsernamePassword("x-access-token", "fixture-token")
            verify(exactly = 0) { store.resolveSharedAuthSetting(any(), any()) }
            verify(exactly = 0) { store.findById(any(), any()) }
        }
    }

    "by name, an operation without a user only sees the shared layers" {
        val store = mockk<AuthSettingService> {
            every { resolveSharedAuthSetting(namespaceId, "GITHUB_TOKEN") } returns shared.copy(name = "GITHUB_TOKEN", namespaceId = null)
        }
        GitServiceAccountResolver(store).resolve(byName, null) shouldBe
            GitCredentials.UsernamePassword("x-access-token", "fixture-token")
        verify(exactly = 0) { store.resolveAuthSetting(any(), any(), any()) }
    }

    "by name, an unknown setting names the layers searched and never a secret" {
        val store = mockk<AuthSettingService> {
            every { resolveAuthSetting(namespaceId, actingUser, "GITHUB_TOKEN") } throws ConfigNotFoundException(namespaceId, actingUser, "GITHUB_TOKEN")
            every { resolveSharedAuthSetting(namespaceId, "GITHUB_TOKEN") } returns null
        }
        val withUser = shouldThrow<BadRequestException> { GitServiceAccountResolver(store).resolve(byName, actingUser) }
        withUser.message!! shouldContain "GITHUB_TOKEN"
        withUser.message!! shouldContain "user on this namespace, namespace, user, platform"
        val withoutUser = shouldThrow<BadRequestException> { GitServiceAccountResolver(store).resolve(byName, null) }
        withoutUser.message!! shouldContain "GITHUB_TOKEN"
        withoutUser.message!! shouldContain "namespace, platform"
    }

    "by name, an OAuth kind is refused as it is by id" {
        val oauth = OAuthRegisteredAuthSetting(
            namespaceId = namespaceId, name = "GITHUB_TOKEN", clientId = "client", clientSecret = "synthetic-secret",
            authorizationUrl = "https://idp.example.com/authorize", tokenUrl = "https://idp.example.com/token",
        )
        val store = mockk<AuthSettingService> {
            every { resolveAuthSetting(namespaceId, actingUser, "GITHUB_TOKEN") } returns oauth
        }
        val failure = shouldThrow<BadRequestException> { GitServiceAccountResolver(store).resolve(byName, actingUser) }
        failure.message!! shouldContain "cannot authenticate"
        failure.message!! shouldNotContain "synthetic-secret"
    }

    "a current association by name wins over a snapshot by id" {
        val associations = mockk<GitRepositoryAssociationService> { every { findSettings(namespaceId) } returns byName }
        val store = mockk<AuthSettingService> {
            every { resolveAuthSetting(namespaceId, actingUser, "GITHUB_TOKEN") } returns shared.copy(token = "named-token", name = "GITHUB_TOKEN")
        }
        GitServiceAccountResolver(store, associations).resolve(settings, actingUser) shouldBe
            GitCredentials.UsernamePassword("x-access-token", "named-token")
        verify(exactly = 0) { store.findById(any(), any()) }
    }

    "a legacy snapshot by id with no current association is still resolved by id, and stays shared-only" {
        val associations = mockk<GitRepositoryAssociationService> { every { findSettings(namespaceId) } returns null }
        val store = mockk<AuthSettingService> {
            every { findById(settings.serviceAuthSettingId!!, any()) } returns shared
        }
        val legacy = GitServiceAccountResolver(store, associations)
        legacy.resolve(settings, actingUser) shouldBe GitCredentials.UsernamePassword("x-access-token", "fixture-token")
        every { store.findById(settings.serviceAuthSettingId!!, any()) } returns shared.copy(namespaceId = null)
        shouldThrow<BadRequestException> { legacy.resolve(settings, actingUser) }
        verify(exactly = 0) { store.resolveAuthSetting(any(), any(), any()) }
        verify(exactly = 0) { store.resolveSharedAuthSetting(any(), any()) }
    }

    "a snapshot by name keeps resolving by name once the association is removed" {
        val associations = mockk<GitRepositoryAssociationService> { every { findSettings(namespaceId) } returns null }
        val store = mockk<AuthSettingService> {
            every { resolveSharedAuthSetting(namespaceId, "GITHUB_TOKEN") } returns shared.copy(name = "GITHUB_TOKEN")
        }
        GitServiceAccountResolver(store, associations).resolve(byName, null) shouldBe
            GitCredentials.UsernamePassword("x-access-token", "fixture-token")
    }

    /** The real graph, with the association stored under [parameterName] = [parameterValue]. */
    fun withRealGraph(
        parameterName: String,
        parameterValue: String,
        store: AuthSettingService,
        block: (GitServiceAccountResolver, IntegrationConfigRepository) -> Unit,
    ) {
        val config = IntegrationConfig(
            namespaceId = namespaceId,
            name = "git",
            integrationType = GitRepositoryIntegration.TYPE,
            parameters = jacksonObjectMapper().createObjectNode()
                .put(GitRepositoryIntegration.PARAM_REPOSITORY_URL, settings.repositoryUrl)
                .put(GitRepositoryIntegration.PARAM_MAIN_BRANCH, settings.mainBranch)
                .put(parameterName, parameterValue),
        )
        val repository = mockk<IntegrationConfigRepository> {
            every { findActiveNamespaceSingleton(namespaceId, GitRepositoryIntegration.TYPE) } returns config
        }
        AnnotationConfigApplicationContext().use { context ->
            // Keep the actual resolver -> association -> config service -> policy -> checkout
            // provisioner -> resolver graph. Only persistence and filesystem/Git leaves are fake.
            context.beanFactory.registerSingleton("authSettingService", store)
            context.beanFactory.registerSingleton("integrationConfigRepository", repository)
            context.beanFactory.registerSingleton("checkoutService", mockk<RepositoryCheckoutService>())
            context.beanFactory.registerSingleton("bindingService", mockk<CaseResourceBindingService>())
            context.beanFactory.registerSingleton("storage", mockk<ExchangeStorageService>())
            context.beanFactory.registerSingleton("runner", mockk<GitCommandRunner>())
            context.beanFactory.registerSingleton("gitProperties", GitExecutionProperties())
            context.beanFactory.registerSingleton("urlValidator", mockk<GitRemoteUrlValidator>())
            context.beanFactory.registerSingleton("gitAvailability", mockk<GitAvailability>(relaxed = true))
            // IntegrationConfigServiceImpl depends on NamespaceService, IntegrationConfigScopePolicy
            // and ScopedAccessPolicy. This test only exercises the Git association path
            // (findActiveNamespaceSingleton), which never reaches the authorized surface, so a
            // relaxed PermissionService is enough; ScopedAccessPolicy is registered as a real bean
            // so the wiring under test is the production one.
            context.beanFactory.registerSingleton("permissionService", mockk<PermissionService>(relaxed = true))
            context.beanFactory.registerSingleton("namespaceService", mockk<NamespaceService>(relaxed = true))
            context.beanFactory.registerSingleton("integrationConfigScopePolicy", IntegrationConfigScopePolicy(IntegrationsProperties()))
            // The connection guardrails are required by the config service: a registry without any policy here.
            context.beanFactory.registerSingleton("connectionPolicyRegistry", io.whozoss.agentos.auth.ConnectionPolicyFixtures.none())
            context.register(
                GitServiceAccountResolver::class.java,
                GitRepositoryAssociationService::class.java,
                IntegrationConfigServiceImpl::class.java,
                IntegrationConfigMergeStrategy::class.java,
                ScopedAccessPolicy::class.java,
                GitRepositoryConfigPolicy::class.java,
                RepositoryCheckoutProvisioner::class.java,
                GitRepositorySettingsFactory::class.java,
                GitWorkspaceLocationValidator::class.java,
            )
            context.refresh()
            block(context.getBean(GitServiceAccountResolver::class.java), repository)
        }
    }

    "the real Spring dependency graph starts and resolves the current association lazily" {
        val replacementId = UUID.randomUUID()
        val store = mockk<AuthSettingService> {
            every { findById(replacementId, any()) } returns shared.copy(token = "replacement-token")
        }
        withRealGraph(GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_ID, replacementId.toString(), store) { graphResolver, repository ->
            graphResolver.resolve(settings, null) shouldBe GitCredentials.UsernamePassword("x-access-token", "replacement-token")
            verify(exactly = 0) { store.findById(settings.serviceAuthSettingId!!, any()) }
            verify(exactly = 1) { repository.findActiveNamespaceSingleton(namespaceId, GitRepositoryIntegration.TYPE) }
        }
    }

    "the real Spring dependency graph resolves an association stored by name" {
        val store = mockk<AuthSettingService> {
            every { resolveAuthSetting(namespaceId, actingUser, "GITHUB_TOKEN") } returns shared.copy(token = "named-token", name = "GITHUB_TOKEN")
        }
        withRealGraph(GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_NAME, "GITHUB_TOKEN", store) { graphResolver, repository ->
            graphResolver.resolve(settings, actingUser) shouldBe GitCredentials.UsernamePassword("x-access-token", "named-token")
            verify(exactly = 0) { store.findById(any(), any()) }
            verify(exactly = 1) { repository.findActiveNamespaceSingleton(namespaceId, GitRepositoryIntegration.TYPE) }
        }
    }

    "removed associations keep the historical account without borrowing a different repository identity" {
        val associations = mockk<GitRepositoryAssociationService> { every { findSettings(namespaceId) } returns null }
        val store = mockk<AuthSettingService> { every { findById(settings.serviceAuthSettingId!!, any()) } returns shared }
        val currentResolver = GitServiceAccountResolver(store, associations)
        currentResolver.resolve(settings, null) shouldBe GitCredentials.UsernamePassword("x-access-token", "fixture-token")
        every { associations.findSettings(namespaceId) } returns settings.copy(repositoryUrl = "https://different.example/repo.git")
        shouldThrow<BadRequestException> { currentResolver.resolve(settings, null) }
    }

})
