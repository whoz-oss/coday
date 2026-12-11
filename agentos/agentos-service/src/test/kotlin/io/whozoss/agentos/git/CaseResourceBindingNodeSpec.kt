package io.whozoss.agentos.git

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.UUID

/** The frozen settings of a binding outlive the code that wrote them: their stored form is a contract. */
class CaseResourceBindingNodeSpec : StringSpec({
    val configId = UUID.fromString("6f1c2b0e-6a8f-4f5e-9a51-2f4f3f0d9c11")
    val namespaceId = UUID.fromString("0b7d1c4e-3e5a-4c1f-8d2b-7a9e6f5c4d32")
    val serviceAuthSettingId = UUID.fromString("c2d4e6f8-1a3b-4c5d-8e7f-9a0b1c2d3e43")
    val expected = GitRepositorySettings(
        configId = configId, namespaceId = namespaceId, repositoryUrl = "https://forge.example/org/project.git",
        mainBranch = "develop", serviceAuthSettingId = serviceAuthSettingId, autoWorktreeForRootCases = true,
        setupCommand = "pnpm install --ignore-scripts",
    )

    fun node(settingsJson: String?, summaryJson: String? = null) = CaseResourceBindingNode(
        id = UUID.randomUUID().toString(), rootCaseId = UUID.randomUUID().toString(), namespaceId = namespaceId.toString(),
        integrationConfigId = configId.toString(), status = CaseResourceStatus.REQUESTED.name, settingsJson = settingsJson,
        summaryJson = summaryJson,
    )
    val head = "c".repeat(40)
    val observed = GitWorkspaceSummary(
        branchState = BranchState.PUSHED, prState = PrState.OPEN, headSha = head, remoteSha = head, unpushedCommits = 0,
        dirty = false, prNumber = 42, prUrl = "https://github.com/org/project/pull/42", prHeadSha = head,
        observedAt = Instant.parse("2026-10-06T08:00:00Z"),
    )

    "settings stored in the current format still read, field for field" {
        // Never edit this literal to make a change pass: rows already stored keep this shape.
        // A new field needs a default value, and a renamed one breaks every equipped family.
        val stored = """{"autoWorktreeForRootCases":true,"configId":"$configId","mainBranch":"develop",""" +
            """"namespaceId":"$namespaceId","repositoryUrl":"https://forge.example/org/project.git",""" +
            """"serviceAuthSettingId":"$serviceAuthSettingId","setupCommand":"pnpm install --ignore-scripts"}"""

        node(stored).toDomain().settings shouldBe expected
    }

    "settings stored by name round-trip, and a snapshot written before names existed reads with no name" {
        val byName = expected.copy(serviceAuthSettingId = null, serviceAuthSettingName = "GITHUB_TOKEN")
        val binding = CaseResourceBinding(rootCaseId = UUID.randomUUID(), namespaceId = namespaceId, integrationConfigId = configId,
            settings = byName)
        val roundTripped = CaseResourceBindingNode.fromDomain(binding).toDomain().settings!!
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

    "the family user is the creator of the binding, and null when absent or not a UUID" {
        val creator = UUID.randomUUID()
        fun binding(createdBy: String?) = CaseResourceBinding(
            metadata = io.whozoss.agentos.sdk.entity.EntityMetadata(createdBy = createdBy),
            rootCaseId = UUID.randomUUID(), namespaceId = namespaceId, integrationConfigId = configId,
        )
        binding(creator.toString()).familyUserId shouldBe creator
        binding(null).familyUserId shouldBe null
        binding("").familyUserId shouldBe null
        binding("not-a-uuid").familyUserId shouldBe null
    }

    "a field this version does not know is ignored" {
        val stored = """{"configId":"$configId","namespaceId":"$namespaceId","repositoryUrl":"https://forge.example/org/project.git",""" +
            """"mainBranch":"develop","serviceAuthSettingId":"$serviceAuthSettingId","autoWorktreeForRootCases":true,""" +
            """"setupCommand":"pnpm install --ignore-scripts","submodules":true}"""

        node(stored).toDomain().settings shouldBe expected
    }

    "the Git root and worktrees paths round-trip, and a snapshot written before them reads null" {
        val withPaths = expected.copy(gitRootPath = "{{NAMESPACE_CONFIG_PATH}}/..", worktreesPath = "/srv/trees")
        val binding = CaseResourceBinding(rootCaseId = UUID.randomUUID(), namespaceId = namespaceId, integrationConfigId = configId,
            settings = withPaths)

        CaseResourceBindingNode.fromDomain(binding).toDomain().settings shouldBe withPaths
        expected.gitRootPath shouldBe null
        expected.worktreesPath shouldBe null
    }

    "the worktree path and the config path in the repository round-trip, with and without them" {
        fun roundTrip(binding: CaseResourceBinding) = CaseResourceBindingNode.fromDomain(binding).toDomain()
        val base = CaseResourceBinding(rootCaseId = UUID.randomUUID(), namespaceId = namespaceId, integrationConfigId = configId, settings = expected)

        val located = roundTrip(base.copy(worktreePath = "/srv/clone-worktrees/${base.rootCaseId}", configPathInRepository = ".agentos"))
        located.worktreePath shouldBe "/srv/clone-worktrees/${base.rootCaseId}"
        located.configPathInRepository shouldBe ".agentos"

        // The empty string (config path equal to the Git root) is a value, not an absence.
        roundTrip(base.copy(worktreePath = "/srv/x", configPathInRepository = "")).configPathInRepository shouldBe ""

        val legacy = roundTrip(base)
        legacy.worktreePath shouldBe null
        legacy.configPathInRepository shouldBe null
    }

    "a row stored before the worktree path existed reads as a legacy binding" {
        node("""{"configId":"$configId","namespaceId":"$namespaceId"}""").toDomain().let {
            it.worktreePath shouldBe null
            it.configPathInRepository shouldBe null
        }
    }

    "the restore instant round-trips, and a row stored before it existed reads null" {
        val restored = Instant.parse("2026-12-01T10:00:00Z")
        val binding = CaseResourceBinding(rootCaseId = UUID.randomUUID(), namespaceId = namespaceId, integrationConfigId = configId,
            settings = expected)

        CaseResourceBindingNode.fromDomain(binding.copy(restoredAt = restored)).toDomain().restoredAt shouldBe restored
        CaseResourceBindingNode.fromDomain(binding).toDomain().restoredAt shouldBe null
        node("""{"configId":"$configId","namespaceId":"$namespaceId"}""").toDomain().restoredAt shouldBe null
    }

    "the worktree directory is the frozen path, else repo/ in the root case Exchange" {
        val exchange = java.nio.file.Path.of("/mnt/exchange/ns/cases/2026/01/01/root")
        val legacy = CaseResourceBinding(rootCaseId = UUID.randomUUID(), namespaceId = namespaceId, integrationConfigId = configId)

        legacy.worktreeDirectory(exchange) shouldBe exchange.resolve("repo")
        legacy.copy(worktreePath = "/srv/clone-worktrees/abc").worktreeDirectory(exchange) shouldBe
            java.nio.file.Path.of("/srv/clone-worktrees/abc")
    }

    "settings written by the node read back identically" {
        val binding = CaseResourceBinding(rootCaseId = UUID.randomUUID(), namespaceId = namespaceId, integrationConfigId = configId,
            settings = expected)

        CaseResourceBindingNode.fromDomain(binding).toDomain().settings shouldBe expected
    }

    "unreadable settings read as none, and the warning never repeats them" {
        val logger = LoggerFactory.getLogger(CaseResourceBindingNode::class.java) as Logger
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
        val binding = CaseResourceBinding(rootCaseId = UUID.randomUUID(), namespaceId = namespaceId, integrationConfigId = configId,
            summary = observed)

        CaseResourceBindingNode.fromDomain(binding).toDomain().summary shouldBe observed
        node(settingsJson = null, summaryJson = """{"prState":"QUEUED"}""").toDomain().summary shouldBe null
    }
})
