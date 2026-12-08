package io.whozoss.agentos.configFile

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigRepository
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.plugin.filesystem.FilesystemEntityKind
import io.whozoss.agentos.plugin.filesystem.filesystemEntityId
import io.whozoss.agentos.prompt.Prompt
import io.whozoss.agentos.prompt.PromptRepository
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.security.SuperAdminCallerSpec
import io.whozoss.agentos.skill.Skill
import io.whozoss.agentos.skill.SkillRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.test.context.ActiveProfiles
import java.util.UUID

/**
 * A config read from a file has no version, and the id its namespace and name give it. Saving it from
 * a form makes its database copy under that id; deleting the copy (a discard, or the write of the copy
 * to its file) only marks the node as removed. Saving the file config again then goes over that
 * removed node: it used to fail with "An entity with the required version does not exist".
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class RemovedCopySaveIntegrationSpec : SuperAdminCallerSpec() {
    @Autowired lateinit var agentConfigRepository: AgentConfigRepository

    @Autowired lateinit var skillRepository: SkillRepository

    @Autowired lateinit var promptRepository: PromptRepository

    private val namespaceId = UUID.randomUUID()

    init {
        "an agent file saved again after its copy was deleted makes its copy again" {
            val id = filesystemEntityId(FilesystemEntityKind.AGENT, namespaceId, "designer")
            val file = AgentConfig(metadata = EntityMetadata(id = id), namespaceId = namespaceId, name = "designer", description = "first")
            agentConfigRepository.save(file)
            agentConfigRepository.delete(id).shouldBeTrue()

            agentConfigRepository.save(file.copy(description = "second"))

            agentConfigRepository.findByIds(listOf(id)).single().description shouldBe "second"
        }

        "a skill file saved again after its copy was deleted makes its copy again" {
            val id = filesystemEntityId(FilesystemEntityKind.SKILL, namespaceId, "ux-review")
            val file = Skill(metadata = EntityMetadata(id = id), namespaceId = namespaceId, name = "ux-review", description = "first", body = "Review.")
            skillRepository.save(file)
            skillRepository.delete(id).shouldBeTrue()

            skillRepository.save(file.copy(description = "second"))

            skillRepository.findByIds(listOf(id)).single().description shouldBe "second"
        }

        "a prompt file saved again after its copy was deleted makes its copy again" {
            val id = filesystemEntityId(FilesystemEntityKind.PROMPT, namespaceId, "plan")
            val file = Prompt(metadata = EntityMetadata(id = id), namespaceId = namespaceId, name = "plan", content = listOf("first"))
            promptRepository.save(file)
            promptRepository.delete(id).shouldBeTrue()

            promptRepository.save(file.copy(content = listOf("second")))

            promptRepository.findByIds(listOf(id)).single().content shouldBe listOf("second")
        }

        "a create with the id of an agent deleted in another namespace does not take it over" {
            val id = UUID.randomUUID()
            val deleted = AgentConfig(metadata = EntityMetadata(id = id), namespaceId = namespaceId, name = "agent-$id")
            agentConfigRepository.save(deleted)
            agentConfigRepository.delete(id).shouldBeTrue()

            shouldThrow<OptimisticLockingFailureException> {
                agentConfigRepository.save(deleted.copy(namespaceId = UUID.randomUUID(), description = "taken"))
            }

            agentConfigRepository.findByIds(listOf(id), withRemoved = true).single().let {
                it.namespaceId shouldBe namespaceId
                it.metadata.removed.shouldBeTrue()
            }
        }

        "a create with the id of a skill deleted in another namespace does not take it over" {
            val id = UUID.randomUUID()
            val deleted =
                Skill(
                    metadata = EntityMetadata(id = id),
                    namespaceId = namespaceId,
                    name = "s-$id",
                    description = "d",
                    body = "b",
                )
            skillRepository.save(deleted)
            skillRepository.delete(id).shouldBeTrue()

            shouldThrow<OptimisticLockingFailureException> {
                skillRepository.save(deleted.copy(namespaceId = UUID.randomUUID(), description = "taken"))
            }

            skillRepository.findByIds(listOf(id), withRemoved = true).single().namespaceId shouldBe namespaceId
        }

        "a prompt of another scope does not take over a deleted prompt of the same id" {
            val id = UUID.randomUUID()
            val deleted =
                Prompt(
                    metadata = EntityMetadata(id = id),
                    namespaceId = namespaceId,
                    name = "p-$id",
                    content = listOf("x"),
                )
            promptRepository.save(deleted)
            promptRepository.delete(id).shouldBeTrue()

            shouldThrow<OptimisticLockingFailureException> {
                promptRepository.save(deleted.copy(namespaceId = UUID.randomUUID(), content = listOf("taken")))
            }

            promptRepository.findByIds(listOf(id), withRemoved = true).single().namespaceId shouldBe namespaceId
        }

        "a config without version still never overwrites a node that is not removed" {
            val id = UUID.randomUUID()
            val agent = AgentConfig(metadata = EntityMetadata(id = id), namespaceId = namespaceId, name = "agent-$id")
            agentConfigRepository.save(agent)

            shouldThrow<OptimisticLockingFailureException> { agentConfigRepository.save(agent.copy(description = "stale")) }
        }
    }
}
