package io.whozoss.factory.workflow.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The optional `checkpoint` setting of a `human` step (#2116). */
class CheckpointSettingsTest {
    private fun definition(step: Map<String, Any?>) = mapOf(
        "schemaVersion" to "1", "workflowType" to "wf", "version" to "1.0.0", "title" to "Wf", "steps" to listOf(step),
    )

    private fun humanStep(extra: Map<String, Any?> = emptyMap()) = mapOf(
        "id" to "review", "name" to "Review", "responsibility" to mapOf("kind" to "human", "name" to "Owner"),
        "dependsOn" to emptyList<String>(),
    ) + extra

    private fun validate(step: Map<String, Any?>) = WorkflowDefinitionValidator.validate(definition(step))

    @Test
    fun `omitting checkpoint leaves the definition and its hash unchanged`() {
        val raw = definition(humanStep())
        val valid = WorkflowDefinitionValidator.validate(raw) as WorkflowDefinitionValidation.Valid
        assertThat(valid.definition).isEqualTo(raw)
        assertThat(hashWorkflowDefinition(valid.definition)).isEqualTo(hashWorkflowDefinition(raw))
        assertThat(valid.steps.single().checkpoint).isNull()
        assertThat(valid.steps.single().routingJson()).isEmpty()
    }

    @Test
    fun `a declared checkpoint is kept as written and changes the hash of that definition`() {
        val checkpoint = mapOf(
            "approve" to mapOf("label" to "Approve", "comment" to "optional"),
            "reject" to mapOf("label" to "Request changes", "comment" to "required"),
        )
        val valid = validate(humanStep(mapOf("checkpoint" to checkpoint))) as WorkflowDefinitionValidation.Valid
        assertThat((valid.definition["steps"] as List<*>).single()).isEqualTo(humanStep(mapOf("checkpoint" to checkpoint)))
        val without = WorkflowDefinitionValidator.validate(definition(humanStep())) as WorkflowDefinitionValidation.Valid
        assertThat(hashWorkflowDefinition(valid.definition)).isNotEqualTo(hashWorkflowDefinition(without.definition))
    }

    @Test
    fun `only the declared parts are serialized`() {
        val partial = mapOf("reject" to mapOf("comment" to "required"))
        val valid = validate(humanStep(mapOf("checkpoint" to partial))) as WorkflowDefinitionValidation.Valid
        assertThat(valid.steps.single().checkpoint?.toJson()).isEqualTo(partial)
    }

    @Test
    fun `defaults are applied when the gate opens`() {
        assertThat(resolveCheckpoint(null).map { it.toJson() }).containsExactly(
            mapOf("id" to "approve", "label" to "Approve", "comment" to "optional"),
            mapOf("id" to "reject", "label" to "Reject", "comment" to "optional"),
        )
        val settings = CheckpointSettings.parse(mapOf("reject" to mapOf("label" to "Request changes", "comment" to "required")))
        assertThat(resolveCheckpoint(settings).map { it.toJson() }).containsExactly(
            mapOf("id" to "approve", "label" to "Approve", "comment" to "optional"),
            mapOf("id" to "reject", "label" to "Request changes", "comment" to "required"),
        )
    }

    @Test
    fun `checkpoint is refused on a step that is not human`() {
        for (kind in listOf("agent", "code")) {
            val step = humanStep(mapOf("checkpoint" to mapOf("approve" to mapOf("label" to "Go"))))
                .plus("responsibility" to mapOf("kind" to kind, "name" to "Executor"))
            val invalid = validate(step) as WorkflowDefinitionValidation.Invalid
            assertThat(invalid.error.path).describedAs(kind).isEqualTo("steps[0].checkpoint")
            assertThat(invalid.error.details["reason"]).isEqualTo("checkpoint_requires_human_step")
        }
    }

    @Test
    fun `unknown keys, bad labels and bad comment rules are refused`() {
        val invalid = listOf(
            mapOf("other" to mapOf("label" to "x")),
            mapOf("approve" to mapOf("colour" to "green")),
            mapOf("approve" to mapOf("label" to "")),
            mapOf("approve" to mapOf("label" to "   ")),
            mapOf("approve" to mapOf("label" to "x".repeat(65))),
            mapOf("approve" to mapOf("label" to 3)),
            mapOf("reject" to mapOf("comment" to "mandatory")),
            mapOf("reject" to mapOf("comment" to true)),
            mapOf("reject" to "required"),
        )
        invalid.forEach {
            assertThat(CheckpointSettings.parse(it)).describedAs(it.toString()).isNull()
            assertThat(validate(humanStep(mapOf("checkpoint" to it)))).describedAs(it.toString())
                .isInstanceOf(WorkflowDefinitionValidation.Invalid::class.java)
        }
        assertThat(CheckpointSettings.parse(mapOf("approve" to mapOf("label" to "x".repeat(64))))).isNotNull
        assertThat(CheckpointSettings.parse(emptyMap<String, Any?>())).isEqualTo(CheckpointSettings())
    }

    @Test
    fun `a checkpoint survives the projection round trip`() {
        val step = mapOf("id" to "review", "name" to "Review", "responsibility" to mapOf("kind" to "human", "name" to "Owner"),
            "dependsOn" to emptyList<String>(), "checkpoint" to mapOf("approve" to mapOf("comment" to "none")))
        assertThat(WorkflowStepDefinition.fromProjection(step)?.checkpoint)
            .isEqualTo(CheckpointSettings(approve = CheckpointButton(comment = CheckpointComment.NONE)))
    }
}
