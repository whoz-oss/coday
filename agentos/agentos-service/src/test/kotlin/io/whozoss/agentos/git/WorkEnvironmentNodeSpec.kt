package io.whozoss.agentos.git

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.UUID

/** The frozen settings of a work environment outlive the code that wrote them: their stored form is a contract. */
class WorkEnvironmentNodeSpec : StringSpec({
    val configId = UUID.fromString("6f1c2b0e-6a8f-4f5e-9a51-2f4f3f0d9c11")
    val namespaceId = UUID.fromString("0b7d1c4e-3e5a-4c1f-8d2b-7a9e6f5c4d32")
    val serviceAuthSettingId = UUID.fromString("c2d4e6f8-1a3b-4c5d-8e7f-9a0b1c2d3e43")
    val expected = GitRepositorySettings(
        configId = configId, namespaceId = namespaceId, repositoryUrl = "https://forge.example/org/project.git",
        mainBranch = "develop", serviceAuthSettingId = serviceAuthSettingId, autoWorktreeForRootCases = true,
        setupCommand = "pnpm install --ignore-scripts",
    )

    fun environment(
        settings: GitRepositorySettings? = null,
        summary: GitWorkspaceSummary? = null,
        metadata: EntityMetadata = EntityMetadata(),
    ) = WorkEnvironment(
        metadata = metadata,
        createdForCaseId = UUID.randomUUID(),
        namespaceId = namespaceId,
        integrationConfigId = configId,
        settings = settings,
        summary = summary,
    )

    fun node(settingsJson: String?, summaryJson: String? = null) = WorkEnvironmentNode(
        id = UUID.randomUUID().toString(), name = "Environment", createdForCaseId = UUID.randomUUID().toString(),
        namespaceId = namespaceId.toString(), integrationConfigId = configId.toString(),
        status = CaseResourceStatus.REQUESTED.name, settingsJson = settingsJson, summaryJson = summaryJson,
    )
    val head = "c".repeat(40)
    val observed = GitWorkspaceSummary(
        branchState = BranchState.PUSHED, prState = PrState.OPEN, headSha = head, remoteSha = head, unpushedCommits = 0,
        dirty = false, prNumber = 42, prUrl = "https://github.com/org/project/pull/42", prHeadSha = head,
        observedAt = Instant.parse("2026-10-06T08:00:00Z"),
    )

    "settings stored in the current format still read, field for field" {
        // Never edit this literal to make a change pass: rows already stored keep this shape.
        // A new field needs a default value, and a renamed one breaks every equipped environment.
        val stored = """{"autoWorktreeForRootCases":true,"configId":"$configId","mainBranch":"develop",""" +
            """"namespaceId":"$namespaceId","repositoryUrl":"https://forge.example/org/project.git",""" +
            """"serviceAuthSettingId":"$serviceAuthSettingId","setupCommand":"pnpm install --ignore-scripts"}"""

        node(stored).toDomain().settings shouldBe expected
    }

    "settings stored by name round-trip, and a snapshot written before names existed reads with no name" {
        val byName = expected.copy(serviceAuthSettingId = null, serviceAuthSettingName = "GITHUB_TOKEN")
        val roundTripped = WorkEnvironmentNode.fromDomain(environment(settings = byName)).toDomain().settings!!
        roundTripped shouldBe byName
        roundTripped.serviceAuthSettingId shouldBe null

        val legacy = """{"autoWorktreeForRootCases":true,"configId":"$configId","mainBranch":"develop",""" +
            """"namespaceId":"$namespaceId","repositoryUrl":"https://forge.example/org/project.git",""" +
            """"serviceAuthSettingId":"$serviceAuthSettingId","setupCommand":"pnpm install --ignore-scripts"}"""
        node(legacy).toDomain().settings!!.let {
            it.serviceAuthSettingName shouldBe null
            it.serviceAuthSettingId shouldBe serviceAuthSettingId
        }
    }

    "the user the environment acts for is its creator, and null when absent or not a UUID" {
        val creator = UUID.randomUUID()
        fun created(createdBy: String?) = environment(metadata = EntityMetadata(createdBy = createdBy))
        created(creator.toString()).creatorUserId shouldBe creator
        created(null).creatorUserId shouldBe null
        created("").creatorUserId shouldBe null
        created("not-a-uuid").creatorUserId shouldBe null
    }

    "a field this version does not know is ignored" {
        val stored = """{"configId":"$configId","namespaceId":"$namespaceId","repositoryUrl":"https://forge.example/org/project.git",""" +
            """"mainBranch":"develop","serviceAuthSettingId":"$serviceAuthSettingId","autoWorktreeForRootCases":true,""" +
            """"setupCommand":"pnpm install --ignore-scripts","submodules":true}"""

        node(stored).toDomain().settings shouldBe expected
    }

    "the Git root and worktrees paths round-trip, and a snapshot written before them reads null" {
        val withPaths = expected.copy(gitRootPath = "{{NAMESPACE_CONFIG_PATH}}/..", worktreesPath = "/srv/trees")

        WorkEnvironmentNode.fromDomain(environment(settings = withPaths)).toDomain().settings shouldBe withPaths
        expected.gitRootPath shouldBe null
        expected.worktreesPath shouldBe null
    }

    "the worktree path and the config path in the repository round-trip, with and without them" {
        fun roundTrip(environment: WorkEnvironment) = WorkEnvironmentNode.fromDomain(environment).toDomain()
        val base = environment(settings = expected)

        val located = roundTrip(base.copy(worktreePath = "/srv/clone-worktrees/${base.id}", configPathInRepository = ".agentos"))
        located.worktreePath shouldBe "/srv/clone-worktrees/${base.id}"
        located.configPathInRepository shouldBe ".agentos"

        // The empty string (config path equal to the Git root) is a value, not an absence.
        roundTrip(base.copy(worktreePath = "/srv/x", configPathInRepository = "")).configPathInRepository shouldBe ""

        val legacy = roundTrip(base)
        legacy.worktreePath shouldBe null
        legacy.configPathInRepository shouldBe null
    }

    "the name, the build method and the case it was created for round-trip" {
        val created = environment().copy(name = "Corriger les exports", method = BuildMethod.WORKTREE)

        val read = WorkEnvironmentNode.fromDomain(created).toDomain()

        read.name shouldBe "Corriger les exports"
        read.method shouldBe BuildMethod.WORKTREE
        read.createdForCaseId shouldBe created.createdForCaseId
    }

    "a row stored before the worktree path existed reads as a legacy environment" {
        node("""{"configId":"$configId","namespaceId":"$namespaceId"}""").toDomain().let {
            it.worktreePath shouldBe null
            it.configPathInRepository shouldBe null
        }
    }

    "the worktree directory is the frozen path, else repo/ in the Exchange of the case it was created for" {
        val exchange = java.nio.file.Path.of("/mnt/exchange/ns/cases/2026/01/01/root")
        val legacy = environment()

        legacy.worktreeDirectory(exchange) shouldBe exchange.resolve("repo")
        legacy.copy(worktreePath = "/srv/clone-worktrees/abc").worktreeDirectory(exchange) shouldBe
            java.nio.file.Path.of("/srv/clone-worktrees/abc")
    }

    "a frozen worktree path never reads the legacy Exchange" {
        val environment = environment().copy(worktreePath = "/srv/clone-worktrees/abc")

        environment.worktreeDirectory { error("the case Exchange must not be read") } shouldBe
            java.nio.file.Path.of("/srv/clone-worktrees/abc")
    }

    "an environment allocated for a case takes its id and derives its worktree from that very id" {
        val case = io.whozoss.agentos.caseFlow.Case(namespaceId = namespaceId, title = "Corriger les exports")
        val locations = GitWorkspaceLocations.resolve("/srv/work/clone", "/srv/trees", null)

        val allocated = WorkEnvironment.allocatedFor(case, configId, expected, locations)

        allocated.id shouldBe case.id
        allocated.createdForCaseId shouldBe case.id
        allocated.namespaceId shouldBe namespaceId
        allocated.worktreePath shouldBe "/srv/trees/${case.id}"
        allocated.configPathInRepository shouldBe locations.configPathInRepository
        allocated.method shouldBe BuildMethod.WORKTREE
        allocated.status shouldBe CaseResourceStatus.REQUESTED
        allocated.name shouldBe "Corriger les exports"
        allocated.settings shouldBe expected
    }

    "the default name is the title of the case cut to 120 characters, else the start of the id" {
        val id = UUID.fromString("0b7d1c4e-3e5a-4c1f-8d2b-7a9e6f5c4d32")

        WorkEnvironment.defaultName(id, "A title") shouldBe "A title"
        WorkEnvironment.defaultName(id, "  padded  ") shouldBe "padded"
        WorkEnvironment.defaultName(id, "x".repeat(500)) shouldBe "x".repeat(120)
        WorkEnvironment.defaultName(id, null) shouldBe "Environment 0b7d1c4e"
        WorkEnvironment.defaultName(id, "   ") shouldBe "Environment 0b7d1c4e"
    }

    "settings written by the node read back identically" {
        WorkEnvironmentNode.fromDomain(environment(settings = expected)).toDomain().settings shouldBe expected
    }

    "unreadable settings read as none, and the warning never repeats them" {
        val logger = LoggerFactory.getLogger(WorkEnvironmentNode::class.java) as Logger
        val logs = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(logs)
        try {
            listOf(
                """{"setupCommand":"echo synthetic-secret", "configId": """,
                """{"setupCommand": synthetic-secret }""",
                """{"configId":"synthetic-secret"}""",
            ).forEach { node(it).toDomain().settings shouldBe null }
            node(null).toDomain().settings shouldBe null
        } finally {
            logger.detachAppender(logs)
            logs.stop()
        }

        logs.list.count { it.level == Level.WARN } shouldBe 3
        val rendered = logs.list.joinToString("\n") {
            it.formattedMessage + (it.throwableProxy?.let(ThrowableProxyUtil::asString) ?: "")
        }
        rendered shouldNotContain "synthetic-secret"
    }

    "a summary stored in the current format still reads, field for field" {
        // Never edit this literal to make a change pass: rows already stored keep this shape.
        val stored = """{"branchState":"PUSHED","dirty":false,"error":null,"headSha":"$head",""" +
            """"observedAt":"2026-10-06T08:00:00Z","prHeadSha":"$head","prNumber":42,"prState":"OPEN",""" +
            """"prUrl":"https://github.com/org/project/pull/42","remoteSha":"$head","unpushedCommits":0}"""

        node(settingsJson = null, summaryJson = stored).toDomain().summary shouldBe observed
    }

    "a summary written by the node reads back identically, and an unreadable one reads as none" {
        WorkEnvironmentNode.fromDomain(environment(summary = observed)).toDomain().summary shouldBe observed
        node(settingsJson = null, summaryJson = """{"prState":"QUEUED"}""").toDomain().summary shouldBe null
    }
})
