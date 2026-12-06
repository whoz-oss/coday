package io.whozoss.agentos.git

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.git.core.GitExecutionProperties
import io.whozoss.agentos.git.core.GitRemoteUrlValidator
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import java.util.UUID

class GitRepositorySettingsFactorySpec :
    StringSpec({

        val objectMapper = ObjectMapper()
        val factory = GitRepositorySettingsFactory(GitRemoteUrlValidator(GitExecutionProperties()))

        val namespaceId = UUID.randomUUID()
        val authSettingId = UUID.randomUUID()

        fun config(
            parameters: Map<String, Any?>,
            namespace: UUID? = namespaceId,
            user: UUID? = null,
        ): IntegrationConfig =
            IntegrationConfig(
                namespaceId = namespace,
                userId = user,
                name = "project-repository",
                integrationType = GitRepositoryIntegration.TYPE,
                parameters = objectMapper.valueToTree(parameters),
            )

        fun validParameters(): MutableMap<String, Any?> =
            mutableMapOf(
                GitRepositoryIntegration.PARAM_REPOSITORY_URL to "https://github.com/org/project.git",
                GitRepositoryIntegration.PARAM_MAIN_BRANCH to "main",
                GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_ID to authSettingId.toString(),
            )

        "a complete configuration parses" {
            val settings =
                factory.fromConfig(
                    config(validParameters().also { it[GitRepositoryIntegration.PARAM_AUTO_WORKTREE] = true }),
                )

            settings.namespaceId shouldBe namespaceId
            settings.repositoryUrl shouldBe "https://github.com/org/project.git"
            settings.mainBranch shouldBe "main"
            settings.serviceAuthSettingId shouldBe authSettingId
            settings.autoWorktreeForRootCases shouldBe true
            settings.setupCommand shouldBe null
        }

        "automation is off unless explicitly enabled" {
            factory.fromConfig(config(validParameters())).autoWorktreeForRootCases shouldBe false
        }

        "the main branch defaults when absent" {
            val parameters = validParameters().also { it.remove(GitRepositoryIntegration.PARAM_MAIN_BRANCH) }
            factory.fromConfig(config(parameters)).mainBranch shouldBe GitRepositoryIntegration.DEFAULT_MAIN_BRANCH
        }

        "a user-scoped row is refused: it would let a member redirect provisioning" {
            val error = shouldThrow<BadRequestException> { factory.fromConfig(config(validParameters(), user = UUID.randomUUID())) }
            error.message!! shouldContain "namespace-shared"
        }

        "a platform-scoped row is refused" {
            shouldThrow<BadRequestException> { factory.fromConfig(config(validParameters(), namespace = null)) }
        }

        "the auth setting id must be a UUID, and the error points to the name" {
            val parameters =
                validParameters().also {
                    it[GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_ID] = "git-service-account"
                }
            val error = shouldThrow<BadRequestException> { factory.fromConfig(config(parameters)) }
            error.message!! shouldContain "UUID"
            error.message!! shouldContain GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_NAME
        }

        "a name alone sets the name and no id" {
            val parameters =
                validParameters().also {
                    it.remove(GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_ID)
                    it[GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_NAME] = "  GITHUB_TOKEN "
                }
            val settings = factory.fromConfig(config(parameters))
            settings.serviceAuthSettingName shouldBe "GITHUB_TOKEN"
            settings.serviceAuthSettingId shouldBe null
        }

        "the name wins over a legacy id left in the same row" {
            val parameters = validParameters().also { it[GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_NAME] = "GITHUB_TOKEN" }
            val settings = factory.fromConfig(config(parameters))
            settings.serviceAuthSettingName shouldBe "GITHUB_TOKEN"
            settings.serviceAuthSettingId shouldBe null
        }

        "a legacy id alone is kept, without a name" {
            val settings = factory.fromConfig(config(validParameters()))
            settings.serviceAuthSettingId shouldBe authSettingId
            settings.serviceAuthSettingName shouldBe null
        }

        "a name with control characters or over 255 characters is refused" {
            listOf("GITHUB\nTOKEN", "x".repeat(GitRepositorySettingsFactory.MAX_AUTH_SETTING_NAME_LENGTH + 1)).forEach { name ->
                val parameters =
                    validParameters().also {
                        it.remove(GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_ID)
                        it[GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_NAME] = name
                    }
                shouldThrow<BadRequestException> { factory.fromConfig(config(parameters)) }
            }
        }

        "a missing auth setting is refused, naming the required parameter" {
            val parameters = validParameters().also { it.remove(GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_ID) }
            val error = shouldThrow<BadRequestException> { factory.fromConfig(config(parameters)) }
            error.message!! shouldContain "serviceAuthSettingName"
        }

        "an invalid repository URL is refused" {
            val parameters = validParameters().also { it[GitRepositoryIntegration.PARAM_REPOSITORY_URL] = "git@github.com:org/repo.git" }
            shouldThrow<BadRequestException> { factory.fromConfig(config(parameters)) }
        }

        "an invalid main branch is refused" {
            val parameters = validParameters().also { it[GitRepositoryIntegration.PARAM_MAIN_BRANCH] = "not a branch" }
            val error = shouldThrow<BadRequestException> { factory.fromConfig(config(parameters)) }
            error.message!! shouldContain "not a valid branch name"
        }

        "a configuration without parameters is refused" {
            val bare =
                IntegrationConfig(
                    namespaceId = namespaceId,
                    name = "project-repository",
                    integrationType = GitRepositoryIntegration.TYPE,
                )
            shouldThrow<BadRequestException> { factory.fromConfig(bare) }
        }

        "the Git root and worktrees paths are read trimmed, as entered, with the token left unresolved" {
            val parameters =
                validParameters().also {
                    it[GitRepositoryIntegration.PARAM_GIT_ROOT_PATH] = "  {{NAMESPACE_CONFIG_PATH}}/..  "
                    it[GitRepositoryIntegration.PARAM_WORKTREES_PATH] = " /srv/trees "
                }

            val settings = factory.fromConfig(config(parameters))

            settings.gitRootPath shouldBe "{{NAMESPACE_CONFIG_PATH}}/.."
            settings.worktreesPath shouldBe "/srv/trees"
        }

        "the Git root and worktrees paths are optional, and blank means absent" {
            factory.fromConfig(config(validParameters())).let {
                it.gitRootPath shouldBe null
                it.worktreesPath shouldBe null
            }
            val blank =
                validParameters().also {
                    it[GitRepositoryIntegration.PARAM_GIT_ROOT_PATH] = "   "
                    it[GitRepositoryIntegration.PARAM_WORKTREES_PATH] = null
                }
            factory.fromConfig(config(blank)).let {
                it.gitRootPath shouldBe null
                it.worktreesPath shouldBe null
            }
        }

        "a row saved before the paths existed reads without them, and is not refused for it" {
            val legacy = validParameters().also { it[GitRepositoryIntegration.PARAM_AUTO_WORKTREE] = true }

            val settings = factory.fromConfig(config(legacy), validateRemote = false)

            settings.autoWorktreeForRootCases shouldBe true
            settings.gitRootPath shouldBe null
        }

        "a path expression over the limit or with control characters is refused, for either field" {
            listOf(GitRepositoryIntegration.PARAM_GIT_ROOT_PATH, GitRepositoryIntegration.PARAM_WORKTREES_PATH).forEach { field ->
                listOf("/" + "x".repeat(GitRepositorySettingsFactory.MAX_PATH_EXPRESSION_LENGTH), "/srv/a\nb").forEach { value ->
                    val error = shouldThrow<BadRequestException> { factory.fromConfig(config(validParameters().also { it[field] = value })) }
                    error.message!! shouldContain field
                }
            }
        }

        "an oversized setup command is refused" {
            val parameters =
                validParameters().also {
                    it[GitRepositoryIntegration.PARAM_SETUP_COMMAND] = "x".repeat(GitRepositorySettingsFactory.MAX_SETUP_COMMAND_LENGTH + 1)
                }
            shouldThrow<BadRequestException> { factory.fromConfig(config(parameters)) }
        }
    })
