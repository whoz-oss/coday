package io.whozoss.agentos.agentConfig

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.plugin.filesystem.FilesystemEntityKind
import io.whozoss.agentos.plugin.filesystem.filesystemEntityId
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

class FilesystemAgentConfigRepositoryUnitSpec :
    StringSpec({

        // -------------------------------------------------------------------------
        // Helpers
        // -------------------------------------------------------------------------

        fun tempDir(): Path = Files.createTempDirectory("agent-config-repo-test")

        fun writeYaml(
            dir: Path,
            filename: String,
            content: String,
        ) = dir.resolve(filename).also { Files.writeString(it, content) }

        fun agentsDir(root: Path): Path = root.resolve("agents").also { Files.createDirectories(it) }

        fun agentYaml(
            name: String,
            description: String? = null,
            instructions: String? = null,
            modelName: String? = null,
            skillSelectors: List<String>? = null,
        ) = buildString {
            appendLine("name: $name")
            description?.let { appendLine("description: $it") }
            instructions?.let {
                appendLine("instructions: |")
                appendLine("  $it")
            }
            modelName?.let { appendLine("modelName: $it") }
            if (skillSelectors != null) {
                appendLine("skillSelectors:")
                skillSelectors.forEach { appendLine("  - $it") }
            }
        }

        fun persistedConfig(
            namespaceId: UUID,
            name: String,
            modelName: String? = "BIG",
        ) = AgentConfig(
            metadata = EntityMetadata(id = UUID.randomUUID()),
            namespaceId = namespaceId,
            name = name,
            modelName = modelName,
        )

        fun buildRepo(
            delegate: AgentConfigRepository,
            namespaceRepository: NamespaceRepository,
        ) = FilesystemAgentConfigRepository(
            delegate = delegate,
            namespaceRepository = namespaceRepository,
            ttl = Duration.ofMinutes(5),
        )

        fun nsRepoWith(
            namespaceId: UUID,
            configPath: String?,
        ): NamespaceRepository =
            mockk<NamespaceRepository>().also {
                every { it.findByIds(listOf(namespaceId)) } returns
                    listOf(
                        Namespace(
                            metadata = EntityMetadata(id = namespaceId),
                            name = "ns",
                            configPath = configPath,
                        ),
                    )
            }

        val namespaceId: UUID = UUID.randomUUID()

        // -------------------------------------------------------------------------
        // No configPath — pure delegation
        // -------------------------------------------------------------------------

        "findByParent delegates to underlying repository when namespace has no configPath" {
            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, configPath = null)
            val persisted = listOf(persistedConfig(namespaceId, "Alpha"))

            every { delegate.findByParent(namespaceId, withDisabled = true) } returns persisted

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId)

            result shouldBe persisted
            verify(exactly = 1) { delegate.findByParent(namespaceId, withDisabled = true) }
        }

        "findByParent delegates to underlying repository when namespace is not found" {
            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = mockk<NamespaceRepository>()
            val persisted = listOf(persistedConfig(namespaceId, "Alpha"))

            every { delegate.findByParent(namespaceId, withDisabled = true) } returns persisted
            every { nsRepo.findByIds(listOf(namespaceId)) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId)

            result shouldBe persisted
        }

        // -------------------------------------------------------------------------
        // configPath present — filesystem augmentation
        // -------------------------------------------------------------------------

        "findByParent returns filesystem configs when delegate has none" {
            val root = tempDir()
            val agentsDir = agentsDir(root)
            writeYaml(agentsDir, "dev.yaml", agentYaml("Dev", modelName = "BIG"))
            writeYaml(agentsDir, "reviewer.yaml", agentYaml("Reviewer", modelName = "SMALL"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId)

            result shouldHaveSize 2
            result.map { it.name }.toSet() shouldBe setOf("Dev", "Reviewer")
        }

        "findByParent sets namespaceId from parentId on filesystem configs" {
            val root = tempDir()
            writeYaml(agentsDir(root), "dev.yaml", agentYaml("Dev"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId)

            result.single().namespaceId shouldBe namespaceId
        }

        "findByParent maps all YAML fields to AgentConfig" {
            val root = tempDir()
            writeYaml(
                agentsDir(root),
                "dev.yaml",
                agentYaml("Dev", description = "Backend specialist", modelName = "BIG", skillSelectors = listOf("core/**", "backend/**")),
            )

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId).single()

            result.name shouldBe "Dev"
            result.description shouldBe "Backend specialist"
            result.modelName shouldBe "BIG"
            result.skillSelectors shouldBe listOf("core/**", "backend/**")
        }

        "findByParent uses stable UUID derived from namespace and agent name" {
            val root = tempDir()
            writeYaml(agentsDir(root), "dev.yaml", agentYaml("Dev"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val repo = buildRepo(delegate, nsRepo)
            val id1 = repo.findByParent(namespaceId).single().id
            // force TTL expiry by using a zero-TTL repo on the same directory
            val nsRepo2 = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()
            val repo2 = FilesystemAgentConfigRepository(delegate, nsRepo2, ttl = Duration.ZERO)
            val id2 = repo2.findByParent(namespaceId).single().id

            id1 shouldBe id2
            id1 shouldBe filesystemEntityId(FilesystemEntityKind.AGENT, namespaceId, "Dev")
        }

        // -------------------------------------------------------------------------
        // Merge: persisted configs win over filesystem
        // -------------------------------------------------------------------------

        "findByParent places persisted configs first then filesystem additions" {
            val root = tempDir()
            writeYaml(agentsDir(root), "alpha.yaml", agentYaml("Alpha"))
            writeYaml(agentsDir(root), "beta.yaml", agentYaml("Beta"))

            val persisted = listOf(persistedConfig(namespaceId, "Gamma"))
            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns persisted

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId)

            result shouldHaveSize 3
            result.first().name shouldBe "Gamma" // persisted first
            result.drop(1).map { it.name } shouldBe listOf("Alpha", "Beta") // filesystem sorted
        }

        "findByParent drops filesystem config when persisted config has same name (case-insensitive)" {
            val root = tempDir()
            // filesystem has "Dev", persisted has "dev" — persisted wins
            writeYaml(agentsDir(root), "dev.yaml", agentYaml("Dev", modelName = "SMALL"))

            val persisted = listOf(persistedConfig(namespaceId, "dev", modelName = "BIG"))
            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns persisted

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId)

            result shouldHaveSize 1
            result.single().modelName shouldBe "BIG" // persisted version kept
        }

        "findByParent returns only persisted when agents directory does not exist" {
            val root = tempDir() // no agents/ subdirectory created

            val persisted = listOf(persistedConfig(namespaceId, "Alpha"))
            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns persisted

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId)

            result shouldBe persisted
        }

        // -------------------------------------------------------------------------
        // YAML robustness
        // -------------------------------------------------------------------------

        "findByParent skips YAML file with blank name and loads the rest" {
            val root = tempDir()
            val dir = agentsDir(root)
            writeYaml(dir, "good.yaml", agentYaml("Good Agent"))
            writeYaml(dir, "blank.yaml", "name: \n") // blank name

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId)

            result shouldHaveSize 1
            result.single().name shouldBe "Good Agent"
        }

        "findByParent ignores unknown YAML fields without error" {
            val root = tempDir()
            writeYaml(
                agentsDir(root),
                "coday-style.yaml",
                """
                name: Coday Agent
                description: Has extra fields
                modelName: BIG
                aiProvider: anthropic
                integrations:
                  FILES:
                  GIT:
                mandatoryDocs:
                  - ./docs/foo.md
                """.trimIndent(),
            )

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId)

            val agent = result.single()
            agent.name shouldBe "Coday Agent"
            agent.modelName shouldBe "BIG"
        }

        // -------------------------------------------------------------------------
        // integrations field
        // -------------------------------------------------------------------------

        "findByParent maps integrations with null list (all tools allowed)" {
            val root = tempDir()
            writeYaml(
                agentsDir(root),
                "dev.yaml",
                """
                name: Dev
                integrations:
                  FILES:
                  GIT:
                """.trimIndent(),
            )

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId).single()

            val integrations = result.integrations.shouldNotBeNull()
            integrations shouldBe mapOf("FILES" to null, "GIT" to null)
        }

        "findByParent maps integrations with non-null list (restricted tools)" {
            val root = tempDir()
            writeYaml(
                agentsDir(root),
                "reviewer.yaml",
                """
                name: Reviewer
                integrations:
                  GITHUB:
                    - add_issue_comment
                    - pull_request_read
                  FILES:
                """.trimIndent(),
            )

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId).single()

            val integrations = result.integrations.shouldNotBeNull()
            integrations["GITHUB"] shouldBe listOf("add_issue_comment", "pull_request_read")
            integrations["FILES"] shouldBe null
        }

        "loads timeout overrides from YAML and keeps omitted values inherited" {
            val root = tempDir()
            writeYaml(agentsDir(root), "custom.yaml", "name: Custom\ndelegationTimeoutSeconds: 3600")
            writeYaml(agentsDir(root), "inherited.yaml", "name: Inherited")
            writeYaml(agentsDir(root), "invalid.yaml", "name: Invalid\ndelegationTimeoutSeconds: 0")
            val delegate = mockk<AgentConfigRepository>()
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()
            val result = buildRepo(delegate, nsRepoWith(namespaceId, root.toString())).findByParent(namespaceId)
            result.map { it.name } shouldContainExactlyInAnyOrder listOf("Custom", "Inherited")
            result.single { it.name == "Custom" }.delegationTimeoutSeconds shouldBe 3600
            result.single { it.name == "Inherited" }.delegationTimeoutSeconds shouldBe null
        }

        // -------------------------------------------------------------------------
        // subAgents field
        // -------------------------------------------------------------------------

        "loads delegation models from YAML and drops blanks" {
            val root = tempDir()
            writeYaml(agentsDir(root), "agent.yaml", "name: Agent\ndelegationModels: [small, '  ', ' Large ']")
            val delegate = mockk<AgentConfigRepository>()
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()
            val result = buildRepo(delegate, nsRepoWith(namespaceId, root.toString())).findByParent(namespaceId)
            result.single().delegationModels shouldBe listOf("small", "Large")
        }

        "findByParent maps subAgents list from YAML" {
            val root = tempDir()
            writeYaml(
                agentsDir(root),
                "orchestrator.yaml",
                """
                name: Orchestrator
                subAgents:
                  - "*Fixer"
                  - Dev
                """.trimIndent(),
            )

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId).single()

            result.subAgents shouldBe listOf("*Fixer", "Dev")
        }

        "findByParent sets subAgents to null when YAML has no subAgents field" {
            val root = tempDir()
            writeYaml(agentsDir(root), "simple.yaml", agentYaml("Simple Agent"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId).single()

            result.subAgents shouldBe null
        }

        "findByParent filters blank entries from subAgents list" {
            val root = tempDir()
            writeYaml(
                agentsDir(root),
                "orchestrator.yaml",
                """
                name: Orchestrator
                subAgents:
                  - "*Fixer"
                  - ""
                  - Dev
                """.trimIndent(),
            )

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId).single()

            result.subAgents shouldBe listOf("*Fixer", "Dev")
        }

        "findByParent sets subAgents to null when all entries are blank" {
            val root = tempDir()
            writeYaml(
                agentsDir(root),
                "orchestrator.yaml",
                """
                name: Orchestrator
                subAgents:
                  - ""
                  - "   "
                """.trimIndent(),
            )

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId).single()

            result.subAgents shouldBe null
        }

        // -------------------------------------------------------------------------
        // skillSelectors field
        // -------------------------------------------------------------------------

        "findByParent maps skillSelectors list from YAML" {
            val root = tempDir()
            writeYaml(
                agentsDir(root),
                "dev.yaml",
                """
                name: Dev
                skillSelectors:
                  - core/**
                  - product/**
                """.trimIndent(),
            )

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId).single()

            result.skillSelectors shouldBe listOf("core/**", "product/**")
        }

        "findByParent sets skillSelectors to null when YAML has no skillSelectors field" {
            val root = tempDir()
            writeYaml(agentsDir(root), "simple.yaml", agentYaml("Simple Agent"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId).single()

            result.skillSelectors shouldBe null
        }

        "findByParent sets skillSelectors to null when all entries are blank (same as subAgents)" {
            val root = tempDir()
            writeYaml(
                agentsDir(root),
                "dev.yaml",
                """
                name: Dev
                skillSelectors:
                  - ""
                  - "   "
                """.trimIndent(),
            )

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId).single()

            result.skillSelectors shouldBe null
        }

        "findByParent sets integrations to null when YAML has no integrations field" {
            val root = tempDir()
            writeYaml(agentsDir(root), "simple.yaml", agentYaml("Simple Agent"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = true) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId).single()

            result.integrations shouldBe null
        }

        // -------------------------------------------------------------------------
        // findAvailableByNamespaceIdAndUserId — filesystem augmentation
        // -------------------------------------------------------------------------

        "findAvailableByNamespaceIdAndUserId delegates to underlying repository when namespace has no configPath" {
            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, configPath = null)
            val userId = UUID.randomUUID()
            val persisted = listOf(persistedConfig(namespaceId, "Alpha"))
            every { delegate.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, null) } returns persisted

            val result = buildRepo(delegate, nsRepo).findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, null)

            result shouldBe persisted
            verify(exactly = 1) { delegate.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, null) }
        }

        "findAvailableByNamespaceIdAndUserId includes filesystem agents not returned by delegate" {
            val root = tempDir()
            writeYaml(agentsDir(root), "fs-agent.yaml", agentYaml("FsAgent"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            val userId = UUID.randomUUID()
            every { delegate.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, null) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, null)

            result shouldHaveSize 1
            result.single().name shouldBe "FsAgent"
            result.single().namespaceId shouldBe namespaceId
        }

        "findAvailableByNamespaceIdAndUserId merges delegate and filesystem results, persisted wins on name collision" {
            val root = tempDir()
            writeYaml(agentsDir(root), "alpha.yaml", agentYaml("Alpha", modelName = "SMALL"))
            writeYaml(agentsDir(root), "beta.yaml", agentYaml("Beta"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            val userId = UUID.randomUUID()
            val persistedAlpha = persistedConfig(namespaceId, "Alpha", modelName = "BIG")
            every { delegate.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, null) } returns listOf(persistedAlpha)

            val result = buildRepo(delegate, nsRepo).findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, null)

            result.map { it.name } shouldContainExactlyInAnyOrder listOf("Alpha", "Beta")
            result.first { it.name == "Alpha" }.modelName shouldBe "BIG" // persisted wins
        }

        "findAvailableByNamespaceIdAndUserId filters filesystem results by agentName prefix" {
            val root = tempDir()
            writeYaml(agentsDir(root), "alpha.yaml", agentYaml("Alpha"))
            writeYaml(agentsDir(root), "alpha-two.yaml", agentYaml("Alpha-Two"))
            writeYaml(agentsDir(root), "beta.yaml", agentYaml("Beta"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            val userId = UUID.randomUUID()
            every { delegate.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, "Alpha") } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, "Alpha")

            result.map { it.name } shouldContainExactlyInAnyOrder listOf("Alpha", "Alpha-Two")
        }

        "findAvailableByNamespaceIdAndUserId agentName prefix filter on filesystem agents is case-insensitive" {
            val root = tempDir()
            writeYaml(agentsDir(root), "my-agent.yaml", agentYaml("My-Agent"))
            writeYaml(agentsDir(root), "my-other.yaml", agentYaml("My-Other"))
            writeYaml(agentsDir(root), "unrelated.yaml", agentYaml("Unrelated"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            val userId = UUID.randomUUID()
            every { delegate.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, "MY-") } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, "MY-")

            result.map { it.name } shouldContainExactlyInAnyOrder listOf("My-Agent", "My-Other")
        }

        "findAvailableByNamespaceIdAndUserId returns empty when agentName prefix matches nothing" {
            val root = tempDir()
            writeYaml(agentsDir(root), "alpha.yaml", agentYaml("Alpha"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            val userId = UUID.randomUUID()
            every { delegate.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, "nonexistent") } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, "nonexistent")

            result.shouldBeEmpty()
        }

        // -------------------------------------------------------------------------
        // Write operations delegated unchanged
        // -------------------------------------------------------------------------

        "save delegates to underlying repository" {
            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = mockk<NamespaceRepository>()
            val config = persistedConfig(namespaceId, "Alpha")
            every { delegate.save(config) } returns config

            val result = buildRepo(delegate, nsRepo).save(config)

            result shouldBe config
            verify(exactly = 1) { delegate.save(config) }
        }

        "delete delegates to underlying repository" {
            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = mockk<NamespaceRepository>()
            val id = UUID.randomUUID()
            every { delegate.delete(id) } returns true

            val result = buildRepo(delegate, nsRepo).delete(id)

            result shouldBe true
            verify(exactly = 1) { delegate.delete(id) }
        }

        "deleteByParent delegates to underlying repository" {
            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = mockk<NamespaceRepository>()
            every { delegate.deleteByParent(namespaceId) } returns 3

            val result = buildRepo(delegate, nsRepo).deleteByParent(namespaceId)

            result shouldBe 3
            verify(exactly = 1) { delegate.deleteByParent(namespaceId) }
        }

        // -------------------------------------------------------------------------
        // findByParent with withDisabled=false (enabled-only)
        // -------------------------------------------------------------------------

        "findByParent with withDisabled=false forwards withDisabled to delegate" {
            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, configPath = null)
            val persisted = listOf(persistedConfig(namespaceId, "Alpha"))

            every { delegate.findByParent(namespaceId, withDisabled = false) } returns persisted

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId, withDisabled = false)

            result shouldBe persisted
            verify(exactly = 1) { delegate.findByParent(namespaceId, withDisabled = false) }
        }

        "findByParent with withDisabled=false still merges filesystem agents" {
            val root = tempDir()
            writeYaml(agentsDir(root), "dev.yaml", agentYaml("Dev", modelName = "BIG"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = false) } returns emptyList()

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId, withDisabled = false)

            result shouldHaveSize 1
            result.single().name shouldBe "Dev"
        }

        "findByParent with withDisabled=false drops filesystem config when persisted has same name" {
            val root = tempDir()
            writeYaml(agentsDir(root), "dev.yaml", agentYaml("Dev", modelName = "SMALL"))

            val persisted = listOf(persistedConfig(namespaceId, "dev", modelName = "BIG"))
            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = false) } returns persisted

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId, withDisabled = false)

            result shouldHaveSize 1
            result.single().modelName shouldBe "BIG"
        }

        // -------------------------------------------------------------------------
        // findByIds — filesystem augmentation
        // -------------------------------------------------------------------------

        "findByIds returns delegate result when all ids are found in Neo4j" {
            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = mockk<NamespaceRepository>()
            val config = persistedConfig(namespaceId, "Alpha")
            every { delegate.findByIds(listOf(config.id), withRemoved = false) } returns listOf(config)

            val result = buildRepo(delegate, nsRepo).findByIds(listOf(config.id), withRemoved = false)

            result shouldBe listOf(config)
            // namespaceRepository must not be consulted when all ids are satisfied by Neo4j
            verify(exactly = 0) { nsRepo.findByParent(any<String>()) }
        }

        "findByIds resolves a filesystem agent id that Neo4j does not know" {
            val root = tempDir()
            writeYaml(agentsDir(root), "dev.yaml", agentYaml("Dev"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = mockk<NamespaceRepository>()
            val fsId = filesystemEntityId(FilesystemEntityKind.AGENT, namespaceId, "Dev")

            every { delegate.findByIds(listOf(fsId), withRemoved = false) } returns emptyList()
            every { nsRepo.findByParent(NamespaceRepository.NAMESPACE_PARENT_KEY) } returns
                listOf(Namespace(metadata = EntityMetadata(id = namespaceId), name = "ns", configPath = root.toString()))
            every { nsRepo.findByIds(listOf(namespaceId)) } returns
                listOf(Namespace(metadata = EntityMetadata(id = namespaceId), name = "ns", configPath = root.toString()))

            val result = buildRepo(delegate, nsRepo).findByIds(listOf(fsId), withRemoved = false)

            result shouldHaveSize 1
            result.single().name shouldBe "Dev"
            result.single().namespaceId shouldBe namespaceId
            result.single().id shouldBe fsId
        }

        "findByIds with removed configs gives the file, not the deleted copy that kept its id" {
            val root = tempDir()
            writeYaml(agentsDir(root), "dev.yaml", agentYaml("Dev"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = mockk<NamespaceRepository>()
            val fsId = filesystemEntityId(FilesystemEntityKind.AGENT, namespaceId, "Dev")
            val deletedCopy =
                persistedConfig(namespaceId, "Dev").let {
                    it.copy(metadata = it.metadata.copy(id = fsId, removed = true), description = "discarded")
                }

            every { delegate.findByIds(listOf(fsId), withRemoved = true) } returns listOf(deletedCopy)
            every { nsRepo.findByParent(NamespaceRepository.NAMESPACE_PARENT_KEY) } returns
                listOf(Namespace(metadata = EntityMetadata(id = namespaceId), name = "ns", configPath = root.toString()))
            every { nsRepo.findByIds(listOf(namespaceId)) } returns
                listOf(Namespace(metadata = EntityMetadata(id = namespaceId), name = "ns", configPath = root.toString()))

            val result = buildRepo(delegate, nsRepo).findByIds(listOf(fsId), withRemoved = true)

            result.single().metadata.removed shouldBe false
            result.single().description shouldNotBe "discarded"
        }

        "findByIds mixes Neo4j and filesystem results for a batch of ids" {
            val root = tempDir()
            writeYaml(agentsDir(root), "dev.yaml", agentYaml("Dev"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = mockk<NamespaceRepository>()
            val neo4jConfig = persistedConfig(namespaceId, "Alpha")
            val fsId = filesystemEntityId(FilesystemEntityKind.AGENT, namespaceId, "Dev")

            every { delegate.findByIds(listOf(neo4jConfig.id, fsId), withRemoved = false) } returns listOf(neo4jConfig)
            every { nsRepo.findByParent(NamespaceRepository.NAMESPACE_PARENT_KEY) } returns
                listOf(Namespace(metadata = EntityMetadata(id = namespaceId), name = "ns", configPath = root.toString()))
            every { nsRepo.findByIds(listOf(namespaceId)) } returns
                listOf(Namespace(metadata = EntityMetadata(id = namespaceId), name = "ns", configPath = root.toString()))

            val result = buildRepo(delegate, nsRepo).findByIds(listOf(neo4jConfig.id, fsId), withRemoved = false)

            result shouldHaveSize 2
            result.map { it.name } shouldContainExactlyInAnyOrder listOf("Alpha", "Dev")
        }

        "findByIds returns empty when id is unknown to both Neo4j and filesystem" {
            val root = tempDir()
            writeYaml(agentsDir(root), "dev.yaml", agentYaml("Dev"))

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = mockk<NamespaceRepository>()
            val unknownId = UUID.randomUUID()

            every { delegate.findByIds(listOf(unknownId), withRemoved = false) } returns emptyList()
            every { nsRepo.findByParent(NamespaceRepository.NAMESPACE_PARENT_KEY) } returns
                listOf(Namespace(metadata = EntityMetadata(id = namespaceId), name = "ns", configPath = root.toString()))
            every { nsRepo.findByIds(listOf(namespaceId)) } returns
                listOf(Namespace(metadata = EntityMetadata(id = namespaceId), name = "ns", configPath = root.toString()))

            val result = buildRepo(delegate, nsRepo).findByIds(listOf(unknownId), withRemoved = false)

            result.shouldBeEmpty()
        }

        "findByIds skips namespaces without configPath when scanning for missing ids" {
            val root = tempDir()
            writeYaml(agentsDir(root), "dev.yaml", agentYaml("Dev"))

            val nsWithPath = Namespace(metadata = EntityMetadata(id = namespaceId), name = "ns", configPath = root.toString())
            val nsWithoutPath = Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "no-path", configPath = null)
            val fsId = filesystemEntityId(FilesystemEntityKind.AGENT, namespaceId, "Dev")

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = mockk<NamespaceRepository>()
            every { delegate.findByIds(listOf(fsId), withRemoved = false) } returns emptyList()
            every { nsRepo.findByParent(NamespaceRepository.NAMESPACE_PARENT_KEY) } returns listOf(nsWithPath, nsWithoutPath)
            every { nsRepo.findByIds(listOf(namespaceId)) } returns listOf(nsWithPath)

            val result = buildRepo(delegate, nsRepo).findByIds(listOf(fsId), withRemoved = false)

            result shouldHaveSize 1
            result.single().name shouldBe "Dev"
        }

        "two namespaces defining an agent with the same name get distinct ids, each resolving to its own definition" {
            val root1 = tempDir()
            val root2 = tempDir()
            writeYaml(agentsDir(root1), "dev.yaml", agentYaml("Dev", description = "Dev of namespace 1", modelName = "BIG"))
            writeYaml(agentsDir(root2), "dev.yaml", agentYaml("Dev", description = "Dev of namespace 2", modelName = "SMALL"))

            val nsId1 = UUID.randomUUID()
            val nsId2 = UUID.randomUUID()
            val ns1 = Namespace(metadata = EntityMetadata(id = nsId1), name = "ns1", configPath = root1.toString())
            val ns2 = Namespace(metadata = EntityMetadata(id = nsId2), name = "ns2", configPath = root2.toString())
            val id1 = filesystemEntityId(FilesystemEntityKind.AGENT, nsId1, "Dev")
            val id2 = filesystemEntityId(FilesystemEntityKind.AGENT, nsId2, "Dev")
            val userId = UUID.randomUUID()

            id1 shouldNotBe id2

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = mockk<NamespaceRepository>()
            every { delegate.findByIds(listOf(id1), withRemoved = false) } returns emptyList()
            every { delegate.findByIds(listOf(id2), withRemoved = false) } returns emptyList()
            every { delegate.findByIds(listOf(id1, id2), withRemoved = false) } returns emptyList()
            every { delegate.findByParent(nsId1, withDisabled = true) } returns emptyList()
            every { delegate.findByParent(nsId2, withDisabled = true) } returns emptyList()
            every { delegate.findDeployedByNamespaceIdAndUserIdAndName(nsId1, userId, null) } returns emptyList()
            every { delegate.findDeployedByNamespaceIdAndUserIdAndName(nsId2, userId, null) } returns emptyList()
            every { nsRepo.findByParent(NamespaceRepository.NAMESPACE_PARENT_KEY) } returns listOf(ns1, ns2)
            every { nsRepo.findByIds(listOf(nsId1)) } returns listOf(ns1)
            every { nsRepo.findByIds(listOf(nsId2)) } returns listOf(ns2)

            val repo = buildRepo(delegate, nsRepo)

            // Listings expose the namespace-scoped id
            repo.findByParent(nsId1).single().id shouldBe id1
            repo.findByParent(nsId2).single().id shouldBe id2
            repo.findDeployedByNamespaceIdAndUserIdAndName(nsId1, userId, null).single().id shouldBe id1
            repo.findDeployedByNamespaceIdAndUserIdAndName(nsId2, userId, null).single().id shouldBe id2

            // findByIds returns only the agent of the matching namespace
            val found1 = repo.findByIds(listOf(id1), withRemoved = false)
            found1 shouldHaveSize 1
            found1.single().namespaceId shouldBe nsId1
            found1.single().description shouldBe "Dev of namespace 1"
            found1.single().modelName shouldBe "BIG"

            val found2 = repo.findByIds(listOf(id2), withRemoved = false)
            found2 shouldHaveSize 1
            found2.single().namespaceId shouldBe nsId2
            found2.single().description shouldBe "Dev of namespace 2"
            found2.single().modelName shouldBe "SMALL"

            repo.findByIds(listOf(id1, id2), withRemoved = false).map { it.id to it.modelName } shouldContainExactlyInAnyOrder
                listOf(id1 to "BIG", id2 to "SMALL")
        }

        "two namespaces sharing the same configPath get their own ids and the cached agent is never mutated" {
            val root = tempDir()
            writeYaml(agentsDir(root), "dev.yaml", agentYaml("Dev", modelName = "BIG"))

            val nsId1 = UUID.randomUUID()
            val nsId2 = UUID.randomUUID()
            val ns1 = Namespace(metadata = EntityMetadata(id = nsId1), name = "ns1", configPath = root.toString())
            val ns2 = Namespace(metadata = EntityMetadata(id = nsId2), name = "ns2", configPath = root.toString())
            val id1 = filesystemEntityId(FilesystemEntityKind.AGENT, nsId1, "Dev")
            val id2 = filesystemEntityId(FilesystemEntityKind.AGENT, nsId2, "Dev")

            id1 shouldNotBe id2

            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = mockk<NamespaceRepository>()
            every { delegate.findByIds(listOf(id1), withRemoved = false) } returns emptyList()
            every { delegate.findByParent(nsId1, withDisabled = true) } returns emptyList()
            every { delegate.findByParent(nsId2, withDisabled = true) } returns emptyList()
            every { nsRepo.findByParent(NamespaceRepository.NAMESPACE_PARENT_KEY) } returns listOf(ns1, ns2)
            every { nsRepo.findByIds(listOf(nsId1)) } returns listOf(ns1)
            every { nsRepo.findByIds(listOf(nsId2)) } returns listOf(ns2)

            val repo = buildRepo(delegate, nsRepo)

            val first1 = repo.findByParent(nsId1).single()
            first1.id shouldBe id1
            first1.namespaceId shouldBe nsId1

            val first2 = repo.findByParent(nsId2).single()
            first2.id shouldBe id2
            first2.namespaceId shouldBe nsId2

            // Reading namespace 2 must not have altered what namespace 1 sees (shared cached object).
            val second1 = repo.findByParent(nsId1).single()
            second1.id shouldBe id1
            second1.namespaceId shouldBe nsId1

            val found = repo.findByIds(listOf(id1), withRemoved = false)
            found shouldHaveSize 1
            found.single().id shouldBe id1
            found.single().namespaceId shouldBe nsId1
        }

        "findByParent with withDisabled=false places persisted first then filesystem" {
            val root = tempDir()
            writeYaml(agentsDir(root), "alpha.yaml", agentYaml("Alpha"))
            writeYaml(agentsDir(root), "beta.yaml", agentYaml("Beta"))

            val persisted = listOf(persistedConfig(namespaceId, "Gamma"))
            val delegate = mockk<AgentConfigRepository>()
            val nsRepo = nsRepoWith(namespaceId, root.toString())
            every { delegate.findByParent(namespaceId, withDisabled = false) } returns persisted

            val result = buildRepo(delegate, nsRepo).findByParent(namespaceId, withDisabled = false)

            result shouldHaveSize 3
            result.first().name shouldBe "Gamma"
            result.drop(1).map { it.name } shouldBe listOf("Alpha", "Beta")
        }
    })
