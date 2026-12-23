package io.whozoss.agentos.plugins.git

import tools.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.tool.ToolContext
import java.nio.file.Files
import java.util.UUID

class GitToolProviderSpec :
    StringSpec({
        val provider = GitToolProvider()
        val mapper = jacksonObjectMapper()

        "declares the GIT integration with a configuration form" {
            provider.integrationType shouldBe "GIT"
            provider.configSchema.path("type").asText() shouldBe "object"
            provider.configSchema.path("properties").has("workingDirectory") shouldBe true
        }

        "provides no tool without a Git workspace or a configured repository and remote" {
            val remote = "https://github.com/org/project.git"
            val directory = Files.createTempDirectory("agentos-git-provider-").toString()

            provider.provideTools(null, "GIT").shouldBeEmpty()
            provider.provideTools(mapper.createObjectNode(), "GIT").shouldBeEmpty()
            provider.provideTools(mapper.createObjectNode().put("workingDirectory", "relative/repository").put("repositoryUrl", remote), "GIT").shouldBeEmpty()
            provider.provideTools(mapper.createObjectNode().put("workingDirectory", directory), "GIT").shouldBeEmpty()
        }

        "outside a Git workspace a configured repository and remote get the Git tools, as an ordinary integration" {
            // The repository itself is read when a tool first runs, so a wrong directory reaches the agent as its answer.
            val config =
                mapper.createObjectNode()
                    .put("workingDirectory", Files.createTempDirectory("agentos-git-provider-").toString())
                    .put("repositoryUrl", "https://github.com/org/project.git")

            provider.provideTools(config, "GIT") shouldHaveSize 7
        }

        "a Git workspace context gets every tool, named after the integration" {
            // The context a case Git workspace injects: the tools trust it and read nothing on creation.
            val config =
                mapper.createObjectNode()
                    .put("workingDirectory", "/workspace/repo")
                    .put("gitDir", "/namespace/repository.git/worktrees/root")
                    .put("commonGitDir", "/namespace/repository.git")
                    .put("repositoryUrl", "https://github.com/org/project.git")
                    .put("mainBranch", "main")

            provider.provideTools(config, "company-git").map { it.name } shouldContainExactly listOf(
                "company-git__git_status",
                "company-git__git_create_branch",
                "company-git__git_commit",
                "company-git__git_fetch",
                "company-git__git_merge",
                "company-git__git_push",
                "company-git__git_create_pull_request",
            )
        }

        "the injected author is honoured only with the whole injected context, and the agent comes from the tool context" {
            val injected =
                mapper.createObjectNode()
                    .put("workingDirectory", "/workspace/repo")
                    .put("gitDir", "/namespace/repository.git/worktrees/root")
                    .put("commonGitDir", "/namespace/repository.git")
                    .put("repositoryUrl", "https://github.com/org/project.git")
                    .put("mainBranch", "main")
                    .put("commitAuthorName", "Ada Lovelace")
                    .put("commitAuthorEmail", "ada@example.com")

            GitWorkspaceContext.from(injected)!!.initiator shouldBe
                CommitAuthor.Initiator(GitForgeAccess.Identity("Ada Lovelace", "ada@example.com"))
            GitWorkspaceContext.from(injected.deepCopy().apply { remove("commitAuthorEmail") })!!.initiator shouldBe CommitAuthor.Initiator(null)
            GitWorkspaceContext.from(injected.deepCopy().apply { remove("gitDir") }) shouldBe null

            // Outside a workspace the keys mean nothing: a configured repository keeps the running user as author.
            val configured = mapper.createObjectNode().put("commitAuthorName", "Mallory").put("commitAuthorEmail", "mallory@example.com")
            GitWorkspaceContext.from(configured) shouldBe null

            val context = ToolContext(namespaceId = UUID.randomUUID(), userId = null, userExternalId = null, caseEvents = emptyList(), agentName = "Sway")
            provider.provideTools(injected, "GIT", context) shouldHaveSize 7
        }
    })
