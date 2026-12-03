package io.whozoss.factory.workflow.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Unit tests of the strict, recursively key-sorted canonical hashing.
 *
 * The expected digests are the output of the Node implementation
 * (`JSON.stringify(canonicalize(value))` then
 * `createHash('sha256').update(json, 'utf8').digest('hex')`), so a Kotlin change
 * that reorders keys, drops `null`s or adds whitespace breaks the cross-language
 * contract these vectors lock in.
 */
class CanonicalHashTest {

    private val definitionHash = "a".repeat(64)

    @Test
    fun `canonicalize sorts object keys recursively and keeps array order`() {
        val value = linkedMapOf<String, Any?>(
            "zeta" to 1,
            "alpha" to linkedMapOf<String, Any?>("y" to 2, "b" to listOf(3, 1, 2)),
            "beta" to null,
        )
        assertThat(CanonicalHash.canonicalizeJson(value))
            .isEqualTo("""{"alpha":{"b":[3,1,2],"y":2},"beta":null,"zeta":1}""")
    }

    @Test
    fun `key order never affects the canonical digest`() {
        val ordered = linkedMapOf<String, Any?>("a" to 1, "b" to linkedMapOf<String, Any?>("c" to 2, "d" to 3))
        val shuffled = linkedMapOf<String, Any?>("b" to linkedMapOf<String, Any?>("d" to 3, "c" to 2), "a" to 1)
        assertThat(CanonicalHash.canonicalHash(ordered)).isEqualTo(CanonicalHash.canonicalHash(shuffled))
    }

    @Test
    fun `workflowStartCommandHash matches the Node vector`() {
        val command = WorkflowStartCommand(
            workflowId = "wf-canon-1",
            workflowType = "bmad-story",
            title = "Canonical demo",
        )
        val definition = WorkflowDefinitionInput(
            workflowType = "bmad-story",
            version = "1.0.0",
            definitionHash = definitionHash,
            steps = emptyList(),
        )
        assertThat(CanonicalHash.workflowStartCommandHash(command, definition))
            .isEqualTo("9070d92aa682a093ed923f7a573120f82cd5060e672da8f3bfa1491521f35c09")
    }

    @Test
    fun `relaunch origin is omitted from legacy hashes and participates when present`() {
        val command = WorkflowStartCommand("wf-canon-1", "bmad-story", "Canonical demo")
        val definition = WorkflowDefinitionInput("bmad-story", "1.0.0", definitionHash, emptyList())
        val legacy = CanonicalHash.workflowStartCommandHash(command, definition)
        assertThat(legacy).isEqualTo("9070d92aa682a093ed923f7a573120f82cd5060e672da8f3bfa1491521f35c09")
        assertThat(CanonicalHash.workflowStartCommandHash(command.copy(relaunchOrigin = null), definition)).isEqualTo(legacy)
        val withOrigin = command.copy(relaunchOrigin = mapOf("sourceWorkflowId" to "old", "requestHash" to "hash"))
        assertThat(CanonicalHash.workflowStartCommandHash(withOrigin, definition)).isNotEqualTo(legacy)
    }

    @Test
    fun `workflowStartCommandHash includes the declared execution policy when present`() {
        val command = WorkflowStartCommand(workflowId = "wf-exec", workflowType = "demo", title = "Exec")
        val plain = WorkflowDefinitionInput("demo", "1", definitionHash, emptyList())
        val withForge = plain.copy(executionPolicy = WorkflowExecutionPolicy("forge"))
        val replayed = withForge.copy()

        assertThat(CanonicalHash.workflowStartCommandHash(command, withForge))
            .isEqualTo(CanonicalHash.workflowStartCommandHash(command, replayed))
            .isNotEqualTo(CanonicalHash.workflowStartCommandHash(command, plain))
    }

    @Test
    fun `workflow start identity includes initial request text but ignores observation metadata`() {
        val definition = WorkflowDefinitionInput("demo", "1", definitionHash, emptyList())
        val first = WorkflowStartCommand(
            "wf", "demo", "Title",
            controllerRequest = ControllerRequestInput("Analyse only", "ns", "2026-01-01T00:00:00Z", "alice", "create-run"),
        )
        val retry = first.copy(
            controllerRequest = ControllerRequestInput("Analyse only", "ns", "2026-01-02T00:00:00Z", "alice", "create-run"),
        )
        val changed = first.copy(
            controllerRequest = ControllerRequestInput("Implement it", "ns", "2026-01-02T00:00:00Z", "alice", "create-run"),
        )

        assertThat(CanonicalHash.workflowStartCommandHash(first, definition))
            .isEqualTo(CanonicalHash.workflowStartCommandHash(retry, definition))
            .isNotEqualTo(CanonicalHash.workflowStartCommandHash(changed, definition))
    }

    @Test
    fun `workflowStartCommandHash is unchanged when launchInputs is null or empty and changes with real inputs`() {
        val definition = WorkflowDefinitionInput("demo", "1", definitionHash, emptyList())
        val base = WorkflowStartCommand(workflowId = "wf", workflowType = "demo", title = "Title")
        val legacy = CanonicalHash.workflowStartCommandHash(base, definition)

        assertThat(CanonicalHash.workflowStartCommandHash(base.copy(launchInputs = emptyMap()), definition)).isEqualTo(legacy)
        val area = CanonicalHash.workflowStartCommandHash(base.copy(launchInputs = mapOf("area" to "billing")), definition)
        assertThat(area).isNotEqualTo(legacy)
        assertThat(CanonicalHash.workflowStartCommandHash(base.copy(launchInputs = mapOf("area" to "billing")), definition)).isEqualTo(area)
        assertThat(CanonicalHash.workflowStartCommandHash(base.copy(launchInputs = mapOf("area" to "sales")), definition)).isNotEqualTo(area)
    }

    @Test
    fun `workflowProjectionHash matches the Node vector`() {
        val projection = linkedMapOf<String, Any?>(
            "schemaVersion" to "2",
            "workflowId" to "wf-canon-1",
            "workflowType" to "bmad-story",
            "title" to "Canonical demo",
            "status" to "ready",
            "steps" to listOf(
                linkedMapOf(
                    "id" to "a",
                    "name" to "A",
                    "status" to "ready",
                    "dependsOn" to emptyList<String>(),
                    "responsibility" to linkedMapOf("kind" to "agent", "name" to "dev"),
                ),
                linkedMapOf(
                    "id" to "b",
                    "name" to "B",
                    "status" to "pending",
                    "dependsOn" to listOf("a"),
                    "responsibility" to linkedMapOf("kind" to "human", "name" to "review"),
                ),
            ),
        )
        assertThat(CanonicalHash.workflowProjectionHash(projection))
            .isEqualTo("53e1ebed55f0e816505c4cd5ea1bdde1a4d83cc9481ba11ca91843e16e367e60")
    }

    @Test
    fun `workflowDefinition validation normalizes and hashes deterministically`() {
        val input = linkedMapOf<String, Any?>(
            "schemaVersion" to "1",
            "workflowType" to "bmad-story",
            "version" to "1.0.0",
            "title" to "Story",
            "steps" to listOf(
                linkedMapOf(
                    "id" to "a",
                    "name" to "A",
                    "responsibility" to linkedMapOf("kind" to "agent", "name" to "dev"),
                    "dependsOn" to emptyList<String>(),
                ),
            ),
        )
        val first = WorkflowDefinitionValidator.validate(input) as WorkflowDefinitionValidation.Valid
        val second = WorkflowDefinitionValidator.validate(input) as WorkflowDefinitionValidation.Valid
        assertThat(hashWorkflowDefinition(first.definition)).isEqualTo(hashWorkflowDefinition(second.definition))
        assertThat(canonicalizeWorkflowDefinition(first.definition)).contains("\"workflowType\":\"bmad-story\"")
    }

    @Test
    fun `a step responsibility without a model keeps the same digest as the legacy shape and a model changes it`() {
        val legacy = linkedMapOf<String, Any?>(
            "schemaVersion" to "1",
            "workflowType" to "wf",
            "version" to "1.0.0",
            "title" to "T",
            "steps" to listOf(
                linkedMapOf<String, Any?>(
                    "id" to "s1",
                    "name" to "S",
                    "responsibility" to linkedMapOf("kind" to "agent", "name" to "a"),
                    "dependsOn" to emptyList<String>(),
                ),
            ),
        )
        val withModel = legacy.toMutableMap().apply {
            put(
                "steps",
                listOf(
                    linkedMapOf<String, Any?>(
                        "id" to "s1",
                        "name" to "S",
                        "responsibility" to linkedMapOf("kind" to "agent", "name" to "a", "model" to "small"),
                        "dependsOn" to emptyList<String>(),
                    ),
                ),
            )
        }
        val plain = WorkflowDefinitionValidator.validate(legacy) as WorkflowDefinitionValidation.Valid
        val overridden = WorkflowDefinitionValidator.validate(withModel) as WorkflowDefinitionValidation.Valid
        // No model: the normalized definition carries no `model` key, so the digest is the historical one.
        assertThat(canonicalizeWorkflowDefinition(plain.definition)).doesNotContain("\"model\"")
        assertThat(hashWorkflowDefinition(plain.definition))
            .isEqualTo("d0bd249bb7c097e64e3bbfc3f03d19cd8977409e3b9cdf318184f080286321a4")
            .isNotEqualTo(hashWorkflowDefinition(overridden.definition))
        assertThat(hashWorkflowDefinition(overridden.definition))
            .isEqualTo(hashWorkflowDefinition((WorkflowDefinitionValidator.validate(withModel) as WorkflowDefinitionValidation.Valid).definition))
        assertThat(canonicalizeWorkflowDefinition(overridden.definition)).contains("\"model\":\"small\"")
    }

    @Test
    fun `a definition without execution keeps its historical digest and execution changes it deterministically`() {
        val without = linkedMapOf<String, Any?>(
            "schemaVersion" to "1",
            "workflowType" to "wf",
            "version" to "1.0.0",
            "title" to "T",
            "steps" to listOf(
                linkedMapOf<String, Any?>(
                    "id" to "s1",
                    "name" to "S",
                    "responsibility" to linkedMapOf("kind" to "agent", "name" to "a"),
                    "dependsOn" to emptyList<String>(),
                ),
            ),
        )
        val plain = WorkflowDefinitionValidator.validate(without) as WorkflowDefinitionValidation.Valid
        // Historical digest: a definition without `execution` must hash exactly as before this lot.
        assertThat(hashWorkflowDefinition(plain.definition))
            .isEqualTo("d0bd249bb7c097e64e3bbfc3f03d19cd8977409e3b9cdf318184f080286321a4")

        val withExecution = without + mapOf("execution" to mapOf("plugin" to "forge"))
        val first = WorkflowDefinitionValidator.validate(withExecution) as WorkflowDefinitionValidation.Valid
        val second = WorkflowDefinitionValidator.validate(withExecution) as WorkflowDefinitionValidation.Valid
        assertThat(hashWorkflowDefinition(first.definition))
            .isEqualTo("fb90fc605294e2bf5c0b7655a94760f41ff182805298dc07d6179ce112a032f8")
            .isEqualTo(hashWorkflowDefinition(second.definition))
            .isNotEqualTo(hashWorkflowDefinition(plain.definition))
        assertThat(canonicalizeWorkflowDefinition(first.definition)).contains("\"execution\":{\"plugin\":\"forge\"}")
    }
}
