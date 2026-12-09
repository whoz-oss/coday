package io.whozoss.agentos.git

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.whozoss.agentos.exception.BadRequestException
import java.nio.file.Path
import java.util.UUID

/** Where the workspaces of a namespace live: pure path arithmetic, no filesystem involved. */
class GitWorkspaceLocationsSpec :
    StringSpec({

        val token = "{{NAMESPACE_CONFIG_PATH}}"

        "the worktrees folder defaults to '<Git root name>-worktrees' next to the Git root" {
            val locations = GitWorkspaceLocations.resolve("/Users/x/Workspace/coday/repo", null, null)

            locations.gitRoot shouldBe Path.of("/Users/x/Workspace/coday/repo")
            locations.worktreesRoot shouldBe Path.of("/Users/x/Workspace/coday/repo-worktrees")
        }

        "an explicit worktrees path replaces the default" {
            val locations = GitWorkspaceLocations.resolve("/Users/x/coday", "/var/worktrees/coday", null)

            locations.worktreesRoot shouldBe Path.of("/var/worktrees/coday")
        }

        "a worktree is placed under the worktrees root, by root case id" {
            val rootCaseId = UUID.randomUUID()

            GitWorkspaceLocations.resolve("/srv/clone", null, null).worktreeOf(rootCaseId) shouldBe
                Path.of("/srv/clone-worktrees/$rootCaseId")
        }

        "the token is replaced then normalized, so a '..' is resolved" {
            val locations = GitWorkspaceLocations.resolve("$token/..", null, "/Users/x/coday/.agentos")

            locations.gitRoot shouldBe Path.of("/Users/x/coday")
            locations.worktreesRoot shouldBe Path.of("/Users/x/coday-worktrees")
        }

        "the token also works in the worktrees path" {
            val locations = GitWorkspaceLocations.resolve("$token/..", "$token/../../trees", "/Users/x/coday/.agentos")

            locations.worktreesRoot shouldBe Path.of("/Users/x/trees")
        }

        "the config path relative to the Git root is empty when they are the same directory" {
            GitWorkspaceLocations.resolve(token, null, "/Users/x/coday").configPathInRepository shouldBe ""
        }

        "the config path relative to the Git root is the remaining path when it is deeper" {
            GitWorkspaceLocations.resolve("$token/..", null, "/Users/x/coday/.agentos").configPathInRepository shouldBe
                ".agentos"
            GitWorkspaceLocations.resolve("/Users/x/coday", null, "/Users/x/coday/a/b/").configPathInRepository shouldBe "a/b"
        }

        "a namespace without a config path has no config path in the repository, and a blank one counts as none" {
            GitWorkspaceLocations.resolve("/srv/clone", null, null).configPathInRepository.shouldBeNull()
            GitWorkspaceLocations.resolve("/srv/clone", null, "  ").configPathInRepository.shouldBeNull()
        }

        "two namespaces sharing a Git root share the worktrees root, and the case id tells the worktrees apart" {
            val first = GitWorkspaceLocations.resolve("$token/..", null, "/Users/x/coday/.agentos")
            val second = GitWorkspaceLocations.resolve("/Users/x/coday", null, "/Users/x/coday/agents/team")

            first.worktreesRoot shouldBe second.worktreesRoot
            first.configPathInRepository shouldBe ".agentos"
            second.configPathInRepository shouldBe "agents/team"
            val a = UUID.randomUUID()
            val b = UUID.randomUUID()
            (first.worktreeOf(a) == second.worktreeOf(b)) shouldBe false
        }

        "the token without a config path on the namespace is refused" {
            shouldThrow<BadRequestException> { GitWorkspaceLocations.resolve("$token/..", null, null) }
                .message!! shouldContain "no config path"
            shouldThrow<BadRequestException> { GitWorkspaceLocations.resolve("/srv/clone", "$token/trees", null) }
                .message!! shouldContain "no config path"
        }

        "the token is only accepted at the start of an expression" {
            shouldThrow<BadRequestException> { GitWorkspaceLocations.resolve("/srv/$token", null, "/srv/x") }
                .message!! shouldContain "at its start"
        }

        "a relative path is refused" {
            shouldThrow<BadRequestException> { GitWorkspaceLocations.resolve("repo", null, null) }
                .message!! shouldContain "absolute"
            shouldThrow<BadRequestException> { GitWorkspaceLocations.resolve("/srv/clone", "trees", null) }
                .message!! shouldContain "absolute"
        }

        "the filesystem root cannot be the Git root: it has no parent to hold the worktrees folder" {
            shouldThrow<BadRequestException> { GitWorkspaceLocations.resolve("/", null, null) }
                .message!! shouldContain "filesystem root"
            shouldThrow<BadRequestException> { GitWorkspaceLocations.resolve("$token/../..", null, "/x") }
                .message!! shouldContain "filesystem root"
        }

        "a namespace config path outside the Git root is refused" {
            shouldThrow<BadRequestException> { GitWorkspaceLocations.resolve("/Users/x/coday", null, "/Users/x/other/.agentos") }
                .message!! shouldContain "must be inside the Git root"
            // A sibling that merely shares a name prefix is not inside the root.
            shouldThrow<BadRequestException> { GitWorkspaceLocations.resolve("/Users/x/coday", null, "/Users/x/coday-other") }
        }

        "the worktrees folder cannot be the Git root nor inside it" {
            shouldThrow<BadRequestException> { GitWorkspaceLocations.resolve("/srv/clone", "/srv/clone", null) }
                .message!! shouldContain "must not be inside the Git root"
            shouldThrow<BadRequestException> { GitWorkspaceLocations.resolve("/srv/clone", "/srv/clone/.worktrees", null) }
        }

        "a worktrees folder next to the Git root, sharing its name prefix, is allowed" {
            GitWorkspaceLocations.resolve("/srv/clone", "/srv/clone-trees", null).worktreesRoot shouldBe Path.of("/srv/clone-trees")
        }

        "an absolute Git root without a namespace config path is accepted, with no inclusion check" {
            val locations = GitWorkspaceLocations.resolve("/srv/clone", null, null)

            locations.gitRoot shouldBe Path.of("/srv/clone")
            locations.configPathInRepository.shouldBeNull()
        }

        "resolveOrNull answers null instead of throwing, and when there is no Git root" {
            GitWorkspaceLocations.resolveOrNull(null, null, "/x").shouldBeNull()
            GitWorkspaceLocations.resolveOrNull("$token/..", null, null).shouldBeNull()
            GitWorkspaceLocations.resolveOrNull("/srv/clone", null, null)?.gitRoot shouldBe Path.of("/srv/clone")
        }
    })
