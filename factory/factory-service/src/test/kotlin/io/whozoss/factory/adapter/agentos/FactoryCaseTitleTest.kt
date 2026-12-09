package io.whozoss.factory.adapter.agentos

import io.whozoss.factory.workflow.domain.ResponsibilityKind
import io.whozoss.factory.workflow.domain.WorkflowStepDefinition
import io.whozoss.factory.workflow.domain.WorkflowStepResponsibility
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class FactoryCaseTitleTest {
    @Test
    fun `instructions are a bounded excerpt when no explicit title exists`() {
        val instructions = "  Analyze   login\nfailures " + "x".repeat(120)

        assertThat(rootCaseTitle("https://whoz.atlassian.net/browse/WZ-35428", null, instructions))
            .isEqualTo("WZ-35428 Analyze login failures " + "x".repeat(77) + "…")
    }

    @Test
    fun `explicit title takes precedence over instructions`() {
        assertThat(rootCaseTitle("WZ-35428", " Review authentication ", "Analyze login failures"))
            .isEqualTo("WZ-35428 Review authentication")
    }

    @Test
    fun `github issue references prefix the title like a jira key`() {
        assertThat(rootCaseTitle("#1731", "Fix login", null)).isEqualTo("#1731 Fix login")
        assertThat(rootCaseTitle("1731", null, null)).isEqualTo("#1731")
        assertThat(rootCaseTitle("whoz-oss/coday#1731", null, "Analyze")).isEqualTo("whoz-oss/coday#1731 Analyze")
    }

    @Test
    fun `github and jira urls are reduced to their reference`() {
        assertThat(rootCaseTitle("https://github.com/whoz-oss/coday/issues/1731", "T", null))
            .isEqualTo("whoz-oss/coday#1731 T")
        assertThat(rootCaseTitle("https://whoz.atlassian.net/browse/WZ-35428", null, null)).isEqualTo("WZ-35428")
    }

    @Test
    fun `unrecognized ticket text is kept as typed in the title`() {
        // Adapted (#1954 R1): an unrecognized ticket used to be dropped.
        assertThat(rootCaseTitle("abc_slug", "T", null)).isEqualTo("abc_slug T")
        assertThat(rootCaseTitle("github issue 1909", null, null)).isEqualTo("github issue 1909")
        assertThat(rootCaseTitle(null, null, null)).isNull()
    }

    @Test
    fun `a launch with nothing is named after the short entry step name`() {
        assertThat(rootCaseTitle(null, null, null, "Technical assessment")).isEqualTo("Technical assessment")
        assertThat(rootCaseTitle("  ", " ", " ", "x".repeat(40))).isEqualTo("x".repeat(30) + "…")
        assertThat(rootCaseTitle(null, null, null, "  ")).isNull()
    }

    @Test
    fun `the entry step name is only a fallback`() {
        assertThat(rootCaseTitle("#12", null, null, "Entry")).isEqualTo("#12")
        assertThat(rootCaseTitle(null, "My title", null, "Entry")).isEqualTo("My title")
        assertThat(rootCaseTitle(null, null, "Do it", "Entry")).isEqualTo("Do it")
    }

    @Test
    fun `the instance variant applies the entry step name to new workflows only`() {
        val generated = mapOf("caseTitleExplicit" to false, "title" to "Entry")
        assertThat(rootCaseTitle(generated, "Entry step")).isEqualTo("Entry step")
        assertThat(rootCaseTitle(generated)).isNull()
        val legacy = mapOf("title" to "Legacy title")
        assertThat(rootCaseTitle(legacy, "Entry step")).isEqualTo("Legacy title")
    }

    @Test
    fun `step names are cut to 30 characters`() {
        assertThat(shortStepName("x".repeat(29))).isEqualTo("x".repeat(29))
        assertThat(shortStepName("x".repeat(30))).isEqualTo("x".repeat(30))
        assertThat(shortStepName("x".repeat(31))).isEqualTo("x".repeat(30) + "…")
        assertThat(shortStepName("  Padded  ")).isEqualTo("Padded")
        assertThat(shortStepName("Implement the change and write the tests in full")).isEqualTo("Implement the change and write…")
        // Trailing blanks of the cut are removed before the ellipsis.
        assertThat(shortStepName("a".repeat(29) + " tail")).isEqualTo("a".repeat(29) + "…")
    }

    @Test
    fun `sub-case titles are numbered from the second attempt`() {
        assertThat(stepCaseTitle("Step B", 1)).isEqualTo("Step B")
        assertThat(stepCaseTitle("Step B", 2)).isEqualTo("Step B #2")
        assertThat(stepCaseTitle("Step B", 3)).isEqualTo("Step B #3")
        // The suffix is added after the cut, so it is never truncated.
        assertThat(stepCaseTitle("x".repeat(40), 2)).isEqualTo("x".repeat(30) + "… #2")
    }

    @Test
    fun `the entry step name is that of the single entry agent step`() {
        fun step(id: String, kind: ResponsibilityKind, vararg deps: String) =
            WorkflowStepDefinition(id, "Name $id", WorkflowStepResponsibility(kind), deps.toList())
        assertThat(entryAgentStepName(listOf(step("a", ResponsibilityKind.AGENT), step("b", ResponsibilityKind.AGENT, "a"))))
            .isEqualTo("Name a")
        assertThat(entryAgentStepName(listOf(step("a", ResponsibilityKind.AGENT), step("b", ResponsibilityKind.AGENT)))).isNull()
        assertThat(entryAgentStepName(listOf(step("c", ResponsibilityKind.CODE)))).isNull()
        assertThat(entryAgentStepName(emptyList())).isNull()
    }
}
