package io.whozoss.agentos.configFile

import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.skill.Skill
import io.whozoss.agentos.testutil.yamlExportMapper

/** [planYamlFile] and [planSkillFile]: what Write to file leaves in a file, field by field. */
class ConfigFileWriteUnitSpec :
    StringSpec({
        val mapper = yamlExportMapper()
        val agentFields = AGENT_FILE_KEYS - AGENT_FILE_ONLY_KEYS

        fun model(vararg fields: Pair<String, Any?>): String = mapper.writeValueAsString(linkedMapOf(*fields))

        fun skill(
            description: String,
            body: String,
        ) = Skill(metadata = EntityMetadata(), namespaceId = null, name = "review", description = description, body = body)

        val reviewer =
            """
            # Reviewer agent
            name: reviewer
            description: >-
              Reviews
              code
            modelName: BIG   # the big one
            instructions: |
              Be kind.

            # Coday keys
            mandatoryDocs:
              - ../docs/rules.md
            docs:
              - ../docs/guide.md

            """.trimIndent()
        val reviewerModel =
            arrayOf("name" to "reviewer", "description" to "Reviews code", "modelName" to "BIG", "instructions" to "Be kind.")

        "a copy that changes nothing leaves the file as it is, byte for byte" {
            val plan = planYamlFile(reviewer, model(*reviewerModel), model(*reviewerModel), agentFields, mapper)

            plan.content shouldBe reviewer
            plan.replaced shouldBe emptySet()
        }

        "only the changed field is written: the others keep their lines, comments and style" {
            val copy = model(*reviewerModel.map { if (it.first == "modelName") "modelName" to "SMALL" else it }.toTypedArray())

            val plan = planYamlFile(reviewer, model(*reviewerModel), copy, agentFields, mapper)

            plan.content shouldBe reviewer.replace("modelName: BIG   # the big one", "modelName: SMALL")
            plan.replaced shouldBe setOf("modelName")
            plan.refusal.shouldBeNull()
        }

        "a field the copy removes goes with its value, a field the file lacks comes last" {
            val copy =
                model("name" to "reviewer", "modelName" to "BIG", "instructions" to "Be kind.", "subAgents" to listOf("coder"))

            val plan = planYamlFile(reviewer, model(*reviewerModel), copy, agentFields, mapper)

            plan.content shouldBe
                reviewer.replace("description: >-\n  Reviews\n  code\n", "") + "subAgents:\n  - coder\n"
            plan.replaced shouldBe setOf("description")
        }

        "a changed block of text is written whole, and the comment after it stays" {
            val instructions = "instructions" to "Be kind.\nBe short."
            val copy = model(*reviewerModel.map { if (it.first == "instructions") instructions else it }.toTypedArray())

            val plan = planYamlFile(reviewer, model(*reviewerModel), copy, agentFields, mapper)

            plan.content shouldBe
                reviewer.replace("instructions: |\n  Be kind.\n", "instructions: |-\n  Be kind.\n  Be short.\n")
        }

        "the legacy advancedExecution flag goes when the copy changes the mode" {
            val raw = "name: coder\nadvancedExecution: true\nmodelName: BIG\n"

            val plan =
                planYamlFile(
                    raw = raw,
                    fileModel = model("name" to "coder", "modelName" to "BIG", "executionMode" to "ADVANCED"),
                    copyModel = model("name" to "coder", "modelName" to "BIG"),
                    written = agentFields,
                    yamlMapper = mapper,
                    aliases = AGENT_FILE_ALIASES,
                )

            plan.content shouldBe "name: coder\nmodelName: BIG\n"
        }

        "the legacy advancedExecution flag stays alone when the copy keeps the mode" {
            val raw = "name: coder\nadvancedExecution: true\ndescription: Writes code\n"
            val mode = "executionMode" to "ADVANCED"

            val plan =
                planYamlFile(
                    raw = raw,
                    fileModel = model("name" to "coder", "description" to "Writes code", mode),
                    copyModel = model("name" to "coder", "description" to "Writes tests", mode),
                    written = agentFields,
                    yamlMapper = mapper,
                    aliases = AGENT_FILE_ALIASES,
                )

            plan.content shouldBe "name: coder\nadvancedExecution: true\ndescription: Writes tests\n"
            plan.replaced shouldBe setOf("description")
        }

        "the mode a copy sets replaces the legacy advancedExecution flag" {
            val raw = "name: coder\nadvancedExecution: false\nmodelName: BIG\n"

            val plan =
                planYamlFile(
                    raw = raw,
                    fileModel = model("name" to "coder", "modelName" to "BIG"),
                    copyModel = model("name" to "coder", "modelName" to "BIG", "executionMode" to "ADVANCED"),
                    written = agentFields,
                    yamlMapper = mapper,
                    aliases = AGENT_FILE_ALIASES,
                )

            plan.content shouldBe "name: coder\nmodelName: BIG\nexecutionMode: ADVANCED\n"
        }

        "a file with anchors is not edited: parsing it again would change what other tools read in it" {
            val raw = "name: coder\nbase: &base shared\nother: *base\nmodelName: BIG\n"

            val plan =
                planYamlFile(
                    raw = raw,
                    fileModel = model("name" to "coder", "modelName" to "BIG"),
                    copyModel = model("name" to "coder", "modelName" to "SMALL"),
                    written = agentFields,
                    yamlMapper = mapper,
                )

            plan.refusal.shouldNotBeNull()
        }

        "a file with Windows line breaks keeps them" {
            val raw = "name: coder\r\nmodelName: BIG\r\n"
            val file = model("name" to "coder", "modelName" to "BIG")

            val plan = planYamlFile(raw, file, model("name" to "coder", "modelName" to "SMALL"), agentFields, mapper)

            plan.content shouldBe "name: coder\r\nmodelName: SMALL\r\n"
        }

        "a SKILL.md keeps its frontmatter fields and its description when only the body changes" {
            val raw = "---\nname: review\ndescription: |\n  Review\n  code\nallowed-tools: Read\n---\n\nRead the diff.\n"
            val file = skill(description = "Review code", body = "Read the diff.\n")
            val copy = file.copy(body = "Read the whole diff.\n")

            val plan = planSkillFile(raw, skillFileContent(file, mapper), skillFileContent(copy, mapper), true, mapper)

            plan.content shouldBe raw.replace("Read the diff.", "Read the whole diff.")
            plan.replaced shouldBe emptySet()
        }

        "a SKILL.md takes the description of the copy and keeps the fields AgentOS does not read" {
            val raw = "---\nname: review\ndescription: Review code\nallowed-tools: Read\n---\n\nRead the diff.\n"
            val file = skill(description = "Review code", body = "Read the diff.\n")
            val copy = file.copy(description = "Review a pull request")

            val plan = planSkillFile(raw, skillFileContent(file, mapper), skillFileContent(copy, mapper), false, mapper)

            plan.content shouldBe raw.replace("Review code", "Review a pull request")
            plan.replaced shouldBe setOf("description")
        }

        "a SKILL.md with Windows line breaks keeps them" {
            val raw = "---\r\nname: review\r\ndescription: Review code\r\n---\r\n\r\nRead the diff.\r\n"
            val file = skill(description = "Review code", body = "Read the diff.\n")
            val copy = file.copy(description = "Review a pull request")

            val plan = planSkillFile(raw, skillFileContent(file, mapper), skillFileContent(copy, mapper), false, mapper)

            plan.refusal.shouldBeNull()
            plan.content shouldBe raw.replace("Review code", "Review a pull request")
        }

        "every field of the agent file model is a key the agent repository reads" {
            val agent =
                AgentConfig(
                    metadata = EntityMetadata(),
                    namespaceId = null,
                    name = "all",
                    description = "d",
                    instructions = "i",
                    modelName = "m",
                    executionMode = ExecutionMode.ADVANCED,
                    integrations = mapOf("FILES" to null),
                    subAgents = listOf("s"),
                    delegationModels = listOf("m"),
                    delegationTimeoutSeconds = 60,
                    docs = listOf("/d.md"),
                    skillSelectors = listOf("*"),
                    loopConfig = JsonNodeFactory.instance.objectNode().put("steps", 1),
                )

            agentFileModel(agent).keys.forEach { it shouldBeIn AGENT_FILE_KEYS }
        }
    })
