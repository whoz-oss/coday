package io.whozoss.factory.workflow.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Unit tests of the declarative session format accepted by
 * [WorkflowDefinitionValidator] (W8.2).
 *
 * The legacy format remains `id` + `name` + `dependsOn` + `responsibility`.
 * Explicit prose contracts are covered by [ExplicitStepContractTest]. No
 * orchestration property (`gate`, `retry`, `onFailure`, `briefTemplate`…) is
 * accepted — orchestration remains controlled by Factory, not by prose.
 */
class WorkflowDefinitionValidatorTest {

    private fun step(
        id: String,
        kind: String = "agent",
        name: String = "Agent",
        dependsOn: List<String> = emptyList(),
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> = linkedMapOf<String, Any?>(
        "id" to id,
        "name" to "Step $id",
        "responsibility" to linkedMapOf<String, Any?>("kind" to kind, "name" to name),
        "dependsOn" to dependsOn,
    ) + extra

    private fun definition(vararg steps: Map<String, Any?>): Map<String, Any?> = linkedMapOf(
        "schemaVersion" to "1",
        "workflowType" to "demo",
        "version" to "1.0.0",
        "title" to "Demo workflow",
        "steps" to steps.toList(),
    )

    private fun errorCode(input: Any?): String? =
        (WorkflowDefinitionValidator.validate(input) as? WorkflowDefinitionValidation.Invalid)?.error?.code

    private fun errorPath(input: Any?): String? =
        (WorkflowDefinitionValidator.validate(input) as? WorkflowDefinitionValidation.Invalid)?.error?.path

    @Test
    fun `accepts the minimal declarative format with mixed agent code and human steps`() {
        val result = WorkflowDefinitionValidator.validate(
            definition(
                step("design", kind = "agent", name = "architect"),
                step("build", kind = "code", name = "forge-frontend-verification", dependsOn = listOf("design")),
                step("review", kind = "human", name = "reviewer", dependsOn = listOf("build")),
            ),
        )

        assertThat(result).isInstanceOf(WorkflowDefinitionValidation.Valid::class.java)
        val steps = (result as WorkflowDefinitionValidation.Valid).steps
        assertThat(steps.map { it.id }).containsExactly("design", "build", "review")
        assertThat(steps.map { it.responsibility.kind })
            .containsExactly(ResponsibilityKind.AGENT, ResponsibilityKind.CODE, ResponsibilityKind.HUMAN)
        assertThat(steps[1].responsibility.name).isEqualTo("forge-frontend-verification")
        assertThat(steps[1].dependsOn).containsExactly("design")
    }

    @Test
    fun `normalizes a step to exactly id name responsibility dependsOn`() {
        val result = WorkflowDefinitionValidator.validate(definition(step("one")))
        val normalized = (result as WorkflowDefinitionValidation.Valid).definition
        @Suppress("UNCHECKED_CAST")
        val normalizedStep = (normalized["steps"] as List<Map<String, Any?>>).first()
        assertThat(normalizedStep.keys).containsExactly("id", "name", "responsibility", "dependsOn")
        @Suppress("UNCHECKED_CAST")
        val responsibility = normalizedStep["responsibility"] as Map<String, Any?>
        assertThat(responsibility.keys).containsExactly("kind", "name")
    }

    @Test
    fun `rejects an orchestration gate field on a step`() {
        assertThat(errorCode(definition(step("one", extra = mapOf("gate" to "manual")))))
            .isEqualTo(WorkflowDefinitionErrorCodes.INVALID_VALUE)
        assertThat(errorPath(definition(step("one", extra = mapOf("gate" to "manual"))))).isEqualTo("steps[0]")
    }

    @Test
    fun `rejects retry onFailure and briefTemplate orchestration fields`() {
        assertThat(errorCode(definition(step("one", extra = mapOf("retry" to 3)))))
            .isEqualTo(WorkflowDefinitionErrorCodes.INVALID_VALUE)
        assertThat(errorCode(definition(step("one", extra = mapOf("onFailure" to "fail")))))
            .isEqualTo(WorkflowDefinitionErrorCodes.INVALID_VALUE)
        assertThat(errorCode(definition(step("one", extra = mapOf("briefTemplate" to "x")))))
            .isEqualTo(WorkflowDefinitionErrorCodes.INVALID_VALUE)
    }

    @Test
    fun `rejects an unknown field inside responsibility`() {
        val bad = linkedMapOf<String, Any?>(
            "id" to "one",
            "name" to "Step one",
            "responsibility" to linkedMapOf<String, Any?>("kind" to "agent", "name" to "dev", "retry" to 1),
            "dependsOn" to emptyList<String>(),
        )
        assertThat(errorCode(definition(bad))).isEqualTo(WorkflowDefinitionErrorCodes.INVALID_RESPONSIBILITY)
    }

    @Test
    fun `rejects an invalid responsibility kind`() {
        assertThat(errorCode(definition(step("one", kind = "machine"))))
            .isEqualTo(WorkflowDefinitionErrorCodes.INVALID_RESPONSIBILITY)
    }

    @Test
    fun `requires a responsibility name`() {
        val bad = linkedMapOf<String, Any?>(
            "id" to "one",
            "name" to "Step one",
            "responsibility" to linkedMapOf<String, Any?>("kind" to "code"),
            "dependsOn" to emptyList<String>(),
        )
        assertThat(errorCode(definition(bad))).isEqualTo(WorkflowDefinitionErrorCodes.INVALID_VALUE)
        assertThat(errorPath(definition(bad))).isEqualTo("steps[0].responsibility.name")
    }

    @Test
    fun `rejects duplicate step ids`() {
        assertThat(errorCode(definition(step("one"), step("one"))))
            .isEqualTo(WorkflowDefinitionErrorCodes.DUPLICATE_STEP_ID)
    }

    @Test
    fun `rejects a dependency on an unknown step`() {
        assertThat(errorCode(definition(step("one", dependsOn = listOf("missing")))))
            .isEqualTo(WorkflowDefinitionErrorCodes.MISSING_DEPENDENCY)
    }

    @Test
    fun `rejects a self dependency`() {
        assertThat(errorCode(definition(step("one", dependsOn = listOf("one")))))
            .isEqualTo(WorkflowDefinitionErrorCodes.SELF_DEPENDENCY)
    }

    @Test
    fun `rejects a cycle in the DAG`() {
        assertThat(errorCode(definition(step("one", dependsOn = listOf("two")), step("two", dependsOn = listOf("one")))))
            .isEqualTo(WorkflowDefinitionErrorCodes.DEPENDENCY_CYCLE)
    }

    @Test
    fun `rejects an unknown top-level field`() {
        val bad = definition(step("one")) + mapOf("orchestration" to "smart")
        assertThat(errorCode(bad)).isEqualTo(WorkflowDefinitionErrorCodes.INVALID_VALUE)
        assertThat(errorPath(bad)).isEqualTo("$")
    }

    // ------------------------------------------------------------------
    // Optional execution plugin selection (Factory Forge)
    // ------------------------------------------------------------------

    private fun definitionWithExecution(execution: Any?): Map<String, Any?> =
        definition(step("one")) + mapOf("execution" to execution)

    @Test
    fun `normalizes a valid execution plugin selection`() {
        val result = WorkflowDefinitionValidator.validate(definitionWithExecution(mapOf("plugin" to "forge")))
        val normalized = (result as WorkflowDefinitionValidation.Valid).definition
        assertThat(normalized["execution"]).isEqualTo(mapOf("plugin" to "forge"))
    }

    @Test
    fun `omits the execution key when the block is absent`() {
        val result = WorkflowDefinitionValidator.validate(definition(step("one")))
        val normalized = (result as WorkflowDefinitionValidation.Valid).definition
        assertThat(normalized).doesNotContainKey("execution")
    }

    @Test
    fun `rejects a non-map execution block`() {
        assertThat(errorCode(definitionWithExecution("forge"))).isEqualTo(WorkflowDefinitionErrorCodes.INVALID_VALUE)
        assertThat(errorPath(definitionWithExecution("forge"))).isEqualTo("execution")
    }

    @Test
    fun `rejects an unknown key inside execution`() {
        val bad = definitionWithExecution(mapOf("plugin" to "forge", "extra" to "x"))
        assertThat(errorCode(bad)).isEqualTo(WorkflowDefinitionErrorCodes.INVALID_VALUE)
        assertThat(errorPath(bad)).isEqualTo("execution")
    }

    @Test
    fun `rejects a non-string blank or unsafe execution plugin`() {
        assertThat(errorCode(definitionWithExecution(mapOf("plugin" to 123))))
            .isEqualTo(WorkflowDefinitionErrorCodes.INVALID_VALUE)
        assertThat(errorPath(definitionWithExecution(mapOf("plugin" to 123)))).isEqualTo("execution.plugin")
        assertThat(errorCode(definitionWithExecution(mapOf("plugin" to "  "))))
            .isEqualTo(WorkflowDefinitionErrorCodes.INVALID_VALUE)
        assertThat(errorCode(definitionWithExecution(mapOf("plugin" to "bad id!"))))
            .isEqualTo(WorkflowDefinitionErrorCodes.INVALID_VALUE)
        assertThat(errorCode(definitionWithExecution(mapOf("plugin" to "a".repeat(129)))))
            .isEqualTo(WorkflowDefinitionErrorCodes.INVALID_VALUE)
    }

    // ------------------------------------------------------------------
    // Optional AgentOS model override on an agent step (WZ-36392)
    // ------------------------------------------------------------------

    private fun stepWithModel(kind: String, model: Any?): Map<String, Any?> = linkedMapOf<String, Any?>(
        "id" to "one",
        "name" to "Step one",
        "responsibility" to linkedMapOf<String, Any?>("kind" to kind, "name" to "dev", "model" to model),
        "dependsOn" to emptyList<String>(),
    )

    @Test
    fun `accepts and normalizes a model override on an agent step`() {
        val result = WorkflowDefinitionValidator.validate(definition(stepWithModel("agent", "claude-sonnet-4-5")))
        assertThat(result).isInstanceOf(WorkflowDefinitionValidation.Valid::class.java)
        val steps = (result as WorkflowDefinitionValidation.Valid).steps
        assertThat(steps.single().responsibility.model).isEqualTo("claude-sonnet-4-5")
        @Suppress("UNCHECKED_CAST")
        val normalizedResponsibility = ((result.definition["steps"] as List<Map<String, Any?>>).single()["responsibility"] as Map<String, Any?>)
        assertThat(normalizedResponsibility).containsEntry("model", "claude-sonnet-4-5")
    }

    @Test
    fun `uses the shared model identifier vectors`() {
        for (valid in listOf("small", "claude-sonnet-4-5", "anthropic.claude-3-5-sonnet-20240620-v1:0")) {
            assertThat(WorkflowDefinitionValidator.validate(definition(stepWithModel("agent", valid))))
                .describedAs("model=$valid").isInstanceOf(WorkflowDefinitionValidation.Valid::class.java)
        }
        for (invalid in listOf("", "  ", "has space", "a://b", "https://x/m", "a".repeat(129), "-lead")) {
            assertThat(errorCode(definition(stepWithModel("agent", invalid))))
                .describedAs("model=$invalid").isEqualTo(WorkflowDefinitionErrorCodes.INVALID_VALUE)
            assertThat(errorPath(definition(stepWithModel("agent", invalid))))
                .isEqualTo("steps[0].responsibility.model")
        }
    }

    @Test
    fun `accepts an API model name with a version separator`() {
        val result = WorkflowDefinitionValidator.validate(
            definition(stepWithModel("agent", "anthropic.claude-3-5-sonnet-20240620-v1:0")),
        )
        assertThat(result).isInstanceOf(WorkflowDefinitionValidation.Valid::class.java)
    }

    @Test
    fun `refuses a model override on a human or code step`() {
        assertThat(errorCode(definition(stepWithModel("human", "small"))))
            .isEqualTo(WorkflowDefinitionErrorCodes.INVALID_RESPONSIBILITY)
        assertThat(errorPath(definition(stepWithModel("human", "small")))).isEqualTo("steps[0].responsibility")
        assertThat(errorCode(definition(stepWithModel("code", "small"))))
            .isEqualTo(WorkflowDefinitionErrorCodes.INVALID_RESPONSIBILITY)
    }

    @Test
    fun `refuses a model that is blank, unsafe, too long, a URL or not a string`() {
        for (bad in listOf("  ", "has space", "a".repeat(129), "https://example.invalid/model", 42)) {
            assertThat(errorCode(definition(stepWithModel("agent", bad))))
                .describedAs("model=$bad")
                .isEqualTo(WorkflowDefinitionErrorCodes.INVALID_VALUE)
            assertThat(errorPath(definition(stepWithModel("agent", bad))))
                .describedAs("model=$bad")
                .isEqualTo("steps[0].responsibility.model")
        }
    }

    @Test
    fun `a definition without a model keeps the legacy normalized responsibility`() {
        val result = WorkflowDefinitionValidator.validate(definition(step("one", name = "dev")))
        val steps = (result as WorkflowDefinitionValidation.Valid).steps
        assertThat(steps.single().responsibility.model).isNull()
        @Suppress("UNCHECKED_CAST")
        val normalizedResponsibility = ((result.definition["steps"] as List<Map<String, Any?>>).single()["responsibility"] as Map<String, Any?>)
        assertThat(normalizedResponsibility.keys).containsExactly("kind", "name")
    }
}
