package io.whozoss.factory.workflow.domain

import io.whozoss.factory.workflow.service.toPolicyDefinition
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class WorkflowModelReconstructionTest {
    @Test
    fun `responsibility round trips and legacy map has no model`() {
        for (model in listOf(null, "small")) {
            val responsibility = WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Dev", model)
            assertThat(WorkflowStepResponsibility.fromJson(responsibility.toJson())).isEqualTo(responsibility)
            assertThat(responsibility.toJson().containsKey("model")).isEqualTo(model != null)
        }
    }

    @Test
    fun `stored definition and projection retain model when present`() {
        for (model in listOf(null, "small")) {
            val responsibility = WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Dev", model).toJson()
            val raw = mapOf("id" to "a", "name" to "A", "dependsOn" to emptyList<String>(), "responsibility" to responsibility)
            val record = WorkflowDefinitionRecord("demo", "1.0.0", "hash", mapOf("steps" to listOf(raw)))
            assertThat(record.toPolicyDefinition().steps.single().responsibility.model).isEqualTo(model)
            assertThat(WorkflowStepDefinition.fromProjection(raw)?.responsibility?.model).isEqualTo(model)
        }
    }

    @Test
    fun `delegation round trips and is serialized only when true`() {
        for (delegation in listOf(false, true)) {
            val responsibility = WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Dev", delegation = delegation)
            assertThat(WorkflowStepResponsibility.fromJson(responsibility.toJson())).isEqualTo(responsibility)
            assertThat(responsibility.toJson().containsKey("delegation")).isEqualTo(delegation)
        }
        assertThat(WorkflowStepResponsibility.fromJson(mapOf("kind" to "agent", "delegation" to "true"))?.delegation).isFalse()
    }

    @Test
    fun `stored definition and projection retain delegation when present`() {
        for (delegation in listOf(false, true)) {
            val responsibility = WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Dev", delegation = delegation).toJson()
            val raw = mapOf("id" to "a", "name" to "A", "dependsOn" to emptyList<String>(), "responsibility" to responsibility)
            val record = WorkflowDefinitionRecord("demo", "1.0.0", "hash", mapOf("steps" to listOf(raw)))
            assertThat(record.toPolicyDefinition().steps.single().responsibility.delegation).isEqualTo(delegation)
            assertThat(WorkflowStepDefinition.fromProjection(raw)?.responsibility?.delegation).isEqualTo(delegation)
        }
    }
}
