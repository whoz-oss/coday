package io.whozoss.agentos.skill

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.security.SuperAdminCallerSpec
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.MvcResult
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.util.UUID

/**
 * Integration spec for `GET /api/skills/{id}/export`: the YAML descriptor of a persisted skill.
 *
 * Runs as the super-admin caller (see [SuperAdminCallerSpec]), so the permission gate is open and the
 * assertions focus on the HTTP contract and on the lossless YAML descriptor.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class SkillControllerExportIntegrationSpec : SuperAdminCallerSpec() {

    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var skillService: SkillService

    private val namespaceId = UUID.randomUUID()

    private val plainReader = ObjectMapper(YAMLFactory())

    init {
        "GET /api/skills/{id}/export returns an attachment named after the skill, as YAML" {
            val name = "Export Me ${UUID.randomUUID()}"
            val created =
                skillService.create(
                    Skill(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = name,
                        description = "A skill to export",
                        body = "# Heading\nBody text.",
                        resources = mapOf("references/guide.md" to "# Guide"),
                    ),
                )

            val result: MvcResult =
                mockMvc
                    .perform(get("/api/skills/${created.id}/export").accept(MediaType.APPLICATION_YAML))
                    .andExpect(status().isOk)
                    .andExpect(header().string("Content-Type", MediaType.APPLICATION_YAML_VALUE))
                    .andExpect(header().string("Content-Disposition", "attachment; filename=\"${slug(name)}.yaml\""))
                    .andReturn()

            result.response.contentAsString shouldContain "name:"
        }

        "export of a skill with resources lists them under a resources key" {
            val created =
                skillService.create(
                    Skill(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "With Resources ${UUID.randomUUID()}",
                        description = "Has resources",
                        body = "Body",
                        resources = mapOf("references/guide.md" to "# Guide"),
                    ),
                )

            val body = exportBody(created.id)

            plainReader.readTree(body).get("resources").get("references/guide.md").asText() shouldBe "# Guide"
        }

        "export of a skill without resources has no resources key" {
            val created =
                skillService.create(
                    Skill(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "No Resources ${UUID.randomUUID()}",
                        description = "No resources",
                        body = "Body",
                    ),
                )

            exportBody(created.id) shouldNotContain "resources"
        }

        "export of an unknown skill returns 404" {
            mockMvc
                .perform(get("/api/skills/${UUID.randomUUID()}/export").accept(MediaType.APPLICATION_YAML))
                .andExpect(status().isNotFound)
        }

        "export falls back to a generic filename when the name has no alphanumeric character" {
            val created =
                skillService.create(
                    Skill(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "!!! ${UUID.randomUUID()}",
                        description = "d",
                        body = "b",
                    ),
                )

            mockMvc
                .perform(get("/api/skills/${created.id}/export").accept(MediaType.APPLICATION_YAML))
                .andExpect(status().isOk)
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"skill.yaml\""))
        }

        "export of an unknown skill returns 404" {
            mockMvc
                .perform(get("/api/skills/${UUID.randomUUID()}/export").accept(MediaType.APPLICATION_YAML))
                .andExpect(status().isNotFound)
        }

        "export re-reads to the exact name, description, body and resources of the skill" {
            val body = "# Deploy\n\nSteps with: colons, \"quotes\" and a trailing newline.\n"
            val resourceContent = "line one\n  indented\n\n# not a heading but a body start\n"
            val created =
                skillService.create(
                    Skill(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespaceId,
                        name = "Round Trip ${UUID.randomUUID()}",
                        description = "Checklist: 1. first # tricky",
                        body = body,
                        resources = mapOf("references/checklist.md" to resourceContent),
                    ),
                )

            val reread = plainReader.readTree(exportBody(created.id))

            reread.get("name").asText() shouldBe created.name
            reread.get("description").asText() shouldBe created.description
            reread.get("body").asText() shouldBe created.body
            reread.get("resources").get("references/checklist.md").asText() shouldBe resourceContent
        }
    }

    private fun exportBody(id: UUID): String =
        mockMvc
            .perform(get("/api/skills/$id/export").accept(MediaType.APPLICATION_YAML))
            .andExpect(status().isOk)
            .andReturn()
            .response
            .contentAsString

    private fun slug(name: String): String = name.lowercase().replace(Regex("[^a-z0-9]+"), "-")
}
