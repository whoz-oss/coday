package io.whozoss.factory.workflow.service

import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidation
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidator
import io.whozoss.factory.workflow.domain.hashWorkflowDefinition
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class RepositoryWorkflowDefinitionSourceTest {
    private val mapper = ObjectMapper()
    private val source = RepositoryWorkflowDefinitionSource(mapper)

    @TempDir
    lateinit var configDir: Path

    private fun definitionJson(type: String = "wf-repo", version: String = "1.0.0", title: String = "Repo workflow") = """
        {
          "schemaVersion": "1",
          "workflowType": "$type",
          "version": "$version",
          "title": "$title",
          "steps": [
            {
              "id": "gate",
              "name": "Gate",
              "responsibility": { "kind": "human", "name": "reviewer" },
              "dependsOn": []
            }
          ]
        }
    """.trimIndent()

    private fun write(relative: String, content: String): Path {
        val file = configDir.resolve(relative)
        Files.createDirectories(file.parent)
        return Files.writeString(file, content)
    }

    private fun expectedHash(json: String): String {
        val raw = mapper.readValue(json, Any::class.java)
        return hashWorkflowDefinition((WorkflowDefinitionValidator.validate(raw) as WorkflowDefinitionValidation.Valid).definition)
    }

    @Test
    fun `a valid file becomes a record with the canonical hash and a relative path`() {
        val json = definitionJson()
        write("factory/workflows/wf-repo/1.0.0.json", json)

        val result = source.load(configDir.toString())

        assertThat(result.diagnostics).isEmpty()
        val file = result.files.single()
        assertThat(file.record.workflowType).isEqualTo("wf-repo")
        assertThat(file.record.version).isEqualTo("1.0.0")
        assertThat(file.record.definitionHash).isEqualTo(expectedHash(json))
        assertThat(file.relativePath).isEqualTo("factory/workflows/wf-repo/1.0.0.json")
    }

    @Test
    fun `invalid json is excluded and diagnosed without the absolute path`() {
        write("factory/workflows/broken/1.0.0.json", "{ not json")

        val result = source.load(configDir.toString())

        assertThat(result.files).isEmpty()
        val diagnostic = result.diagnostics.single()
        assertThat(diagnostic.code).isEqualTo("WORKFLOW_FILE_INVALID_JSON")
        assertThat(diagnostic.path).isEqualTo("factory/workflows/broken/1.0.0.json")
        assertThat(diagnostic.message).doesNotContain(configDir.toString())
    }

    @Test
    fun `an invalid definition is excluded and the validator code is in the message`() {
        write("factory/workflows/wf-bad/1.0.0.json", definitionJson("wf-bad").replace("\"schemaVersion\": \"1\"", "\"schemaVersion\": \"9\""))

        val result = source.load(configDir.toString())

        assertThat(result.files).isEmpty()
        val diagnostic = result.diagnostics.single()
        assertThat(diagnostic.code).isEqualTo("WORKFLOW_FILE_INVALID_DEFINITION")
        assertThat(diagnostic.message).contains("INVALID_SCHEMA_VERSION").contains("schemaVersion")
    }

    @Test
    fun `the identity comes from the content, not from the file location`() {
        write("factory/workflows/wf-a/1.0.0.json", definitionJson("wf-b"))
        write("factory/workflows/wf-c/1.0.0.json", definitionJson("wf-c", "2.0.0"))

        val result = source.load(configDir.toString())

        assertThat(result.diagnostics).isEmpty()
        assertThat(result.files.map { it.record.workflowType to it.record.version })
            .containsExactlyInAnyOrder("wf-b" to "1.0.0", "wf-c" to "2.0.0")
    }

    @Test
    fun `the recommended layout loads the latest file and the older versions`() {
        write("factory/workflows/wf-repo.json", definitionJson(version = "2.0.0"))
        write("factory/workflows/wf-repo/1.0.0.json", definitionJson(version = "1.0.0"))
        write("factory/workflows/wf-repo/1.1.0.json", definitionJson(version = "1.1.0"))

        val result = source.load(configDir.toString())

        assertThat(result.diagnostics).isEmpty()
        assertThat(result.files.map { it.relativePath }).containsExactly(
            "factory/workflows/wf-repo.json",
            "factory/workflows/wf-repo/1.0.0.json",
            "factory/workflows/wf-repo/1.1.0.json",
        )
        assertThat(result.files.map { it.record.version }).containsExactly("2.0.0", "1.0.0", "1.1.0")
    }

    @Test
    fun `any file name is accepted`() {
        write("factory/workflows/anything.json", definitionJson("wf-one"))
        write("factory/workflows/x/latest.json", definitionJson("wf-two"))

        val result = source.load(configDir.toString())

        assertThat(result.diagnostics).isEmpty()
        assertThat(result.files.map { it.relativePath })
            .containsExactly("factory/workflows/anything.json", "factory/workflows/x/latest.json")
    }

    @Test
    fun `the same identity with equal content in two files uses the first path without diagnostic`() {
        write("factory/workflows/wf-repo.json", definitionJson())
        write("factory/workflows/wf-repo/1.0.0.json", definitionJson())

        val result = source.load(configDir.toString())

        assertThat(result.diagnostics).isEmpty()
        assertThat(result.files.single().relativePath).isEqualTo("factory/workflows/wf-repo.json")
    }

    @Test
    fun `the same identity with different content uses none of the files and is diagnosed once`() {
        write("factory/workflows/wf-repo.json", definitionJson(title = "First"))
        write("factory/workflows/wf-repo/1.0.0.json", definitionJson(title = "Second"))
        write("factory/workflows/wf-other/1.0.0.json", definitionJson("wf-other"))

        val result = source.load(configDir.toString())

        assertThat(result.files.map { it.record.workflowType }).containsExactly("wf-other")
        val diagnostic = result.diagnostics.single()
        assertThat(diagnostic.code).isEqualTo("WORKFLOW_FILE_DUPLICATE_IDENTITY")
        assertThat(diagnostic.path).isEqualTo("factory/workflows/wf-repo.json")
        assertThat(diagnostic.message)
            .contains("factory/workflows/wf-repo.json")
            .contains("factory/workflows/wf-repo/1.0.0.json")
            .doesNotContain(configDir.toString())
    }

    @Test
    fun `an absent workflows folder is normal and gives neither files nor diagnostics`() {
        val result = source.load(configDir.toString())

        assertThat(result.files).isEmpty()
        assertThat(result.diagnostics).isEmpty()
    }

    @Test
    fun `a missing config directory is reported as repository unavailable`() {
        val result = source.load(configDir.resolve("does-not-exist").toString())

        assertThat(result.files).isEmpty()
        assertThat(result.diagnostics.single().code).isEqualTo("WORKFLOW_REPOSITORY_UNAVAILABLE")
        assertThat(result.diagnostics.single().message).doesNotContain(configDir.toString())
    }

    @Test
    fun `a config path pointing to a file uses its parent directory`() {
        write("factory/workflows/wf-repo/1.0.0.json", definitionJson())
        val yaml = write("coday.yaml", "version: 1")

        val result = source.load(yaml.toString())

        assertThat(result.files.map { it.record.workflowType }).containsExactly("wf-repo")
    }

    @Test
    fun `a symlink resolving outside the workflow folder is refused`() {
        val outside = Files.createTempDirectory("outside-workflows")
        val target = Files.writeString(outside.resolve("1.0.0.json"), definitionJson("wf-link"))
        val link = configDir.resolve("factory/workflows/wf-link/1.0.0.json")
        Files.createDirectories(link.parent)
        try {
            Files.createSymbolicLink(link, target)
        } catch (_: UnsupportedOperationException) {
            return
        }

        val result = source.load(configDir.toString())

        assertThat(result.files).isEmpty()
        assertThat(result.diagnostics.single().code).isEqualTo("WORKFLOW_FILE_OUTSIDE_ROOT")
    }

    @Test
    fun `non json files are ignored and the depth bound is explicit`() {
        write("factory/workflows/README.md", "notes")
        write("factory/workflows/wf-repo/notes.txt", "notes")
        write("factory/workflows/a/b/x.json", definitionJson("wf-deep"))
        write("factory/workflows/a/b/c/x.json", definitionJson("wf-too-deep"))

        val result = source.load(configDir.toString())

        assertThat(result.files.map { it.relativePath }).containsExactly("factory/workflows/a/b/x.json")
        val diagnostic = result.diagnostics.single()
        assertThat(diagnostic.code).isEqualTo("WORKFLOW_FILE_TOO_DEEP")
        assertThat(diagnostic.path).isEqualTo("factory/workflows/a/b/c")
    }

    @Test
    fun `a json file with an unexpected name is never skipped silently`() {
        write("factory/workflows/loose.json", "{ broken")

        val result = source.load(configDir.toString())

        assertThat(result.files).isEmpty()
        val diagnostic = result.diagnostics.single()
        assertThat(diagnostic.code).isEqualTo("WORKFLOW_FILE_INVALID_JSON")
        assertThat(diagnostic.path).isEqualTo("factory/workflows/loose.json")
    }

    @Test
    fun `a modified file is read again on the next call`() {
        write("factory/workflows/wf-repo/1.0.0.json", definitionJson(title = "First"))
        val first = source.load(configDir.toString()).files.single().record.definitionHash

        write("factory/workflows/wf-repo/1.0.0.json", definitionJson(title = "Second"))
        val second = source.load(configDir.toString()).files.single().record.definitionHash

        assertThat(second).isNotEqualTo(first)
    }

    @Test
    fun `an oversized file is refused`() {
        write("factory/workflows/wf-big/1.0.0.json", " ".repeat(512 * 1024 + 1))

        val result = source.load(configDir.toString())

        assertThat(result.files).isEmpty()
        assertThat(result.diagnostics.single().code).isEqualTo("WORKFLOW_FILE_TOO_LARGE")
    }
}
