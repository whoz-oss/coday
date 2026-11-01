package io.whozoss.factory.workflow.domain

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * The bundled `bug-fix` definition started by coday-durable for critical code incidents:
 * a linear chain analyse → branch → fix → build → tests → review → draft PR → human review, the
 * branch and the PR being Factory code steps in the run's AgentOS worktree.
 */
class BugFixDefinitionTest {
    private fun load(): WorkflowDefinitionValidation.Valid {
        val stream = requireNotNull(javaClass.getResourceAsStream("/sessions/bug-fix-1.1.0.json"))
        val raw = jacksonObjectMapper().readValue(stream, Map::class.java)
        return assertIs<WorkflowDefinitionValidation.Valid>(WorkflowDefinitionValidator.validate(raw))
    }

    @Test
    fun `bundled bug-fix 1_1 is a linear chain ending on a human review`() {
        val valid = load()
        assertEquals("bug-fix", valid.definition["workflowType"])
        assertEquals("1.1.0", valid.definition["version"])
        assertNull(executionPolicyOf(valid.definition))

        val ids = valid.steps.map { it.id }
        assertEquals(listOf("analyse", "prepare-branch", "fix", "build", "tests", "review", "open-pr", "human-review"), ids)
        valid.steps.forEachIndexed { index, step ->
            assertEquals(if (index == 0) emptyList() else listOf(ids[index - 1]), step.dependsOn, step.id)
        }
        assertEquals(ResponsibilityKind.HUMAN, valid.steps.last().responsibility.kind)
    }

    @Test
    fun `branch and pull request are Factory code steps, agents only analyse, fix and review`() {
        val steps = load().steps.associateBy { it.id }
        mapOf("prepare-branch" to "create-case-branch", "build" to "build", "tests" to "tests", "open-pr" to "open-pull-request")
            .forEach { (id, name) ->
                assertEquals(ResponsibilityKind.CODE, steps.getValue(id).responsibility.kind, id)
                assertEquals(name, steps.getValue(id).responsibility.name, id)
            }
        assertEquals(
            mapOf("analyse" to "BugAnalyst", "fix" to "BugFixer", "review" to "BugReviewer"),
            steps.values.filter { it.responsibility.kind == ResponsibilityKind.AGENT }.associate { it.id to it.responsibility.name },
        )
    }

    @Test
    fun `nothing in the definition merges or delivers`() {
        val steps = load().steps
        assertFalse(steps.any { it.responsibility.name == "Delivery" }, "the PR adapter is a stub: no Factory delivery step")
        assertFalse(steps.any { it.id.contains("merge") })
        assertFalse(steps.any { it.responsibility.name == "prepare-work-branch" })
    }
}
