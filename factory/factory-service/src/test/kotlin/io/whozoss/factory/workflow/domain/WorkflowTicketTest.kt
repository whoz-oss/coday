package io.whozoss.factory.workflow.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class WorkflowTicketTest {
    @Test
    fun `jira keys and github references are returned normalized`() {
        assertThat(WorkflowTicket.displayReference("ABC-123")).isEqualTo("ABC-123")
        assertThat(WorkflowTicket.displayReference(" #123 ")).isEqualTo("#123")
        assertThat(WorkflowTicket.displayReference("123")).isEqualTo("#123")
        assertThat(WorkflowTicket.displayReference("owner/repo#123")).isEqualTo("owner/repo#123")
    }

    @Test
    fun `urls are reduced to their reference`() {
        assertThat(WorkflowTicket.displayReference("https://github.com/owner/repo/issues/12")).isEqualTo("owner/repo#12")
        assertThat(WorkflowTicket.displayReference("https://github.com/owner/repo/pull/12/")).isEqualTo("owner/repo#12")
        assertThat(WorkflowTicket.displayReference("https://github.com/owner/repo/issues/12#issuecomment-1")).isEqualTo("owner/repo#12")
        assertThat(WorkflowTicket.displayReference("https://whoz.atlassian.net/browse/WZ-35428")).isEqualTo("WZ-35428")
    }

    @Test
    fun `blank values give no reference`() {
        assertThat(WorkflowTicket.displayReference(null)).isNull()
        assertThat(WorkflowTicket.displayReference("   ")).isNull()
    }

    @Test
    fun `unrecognized values are kept as typed instead of being dropped`() {
        // Adapted (#1954 R1): these values used to give null, a typed ticket is now never dropped from a title.
        assertThat(WorkflowTicket.displayReference("github issue 1909")).isEqualTo("github issue 1909")
        assertThat(WorkflowTicket.displayReference("abc_slug")).isEqualTo("abc_slug")
        assertThat(WorkflowTicket.displayReference("0")).isEqualTo("0")
        assertThat(WorkflowTicket.displayReference("x_AB-12")).isEqualTo("x_AB-12")
        assertThat(WorkflowTicket.displayReference("a.AB-12")).isEqualTo("a.AB-12")
        assertThat(WorkflowTicket.displayReference("AB-0")).isEqualTo("AB-0")
        assertThat(WorkflowTicket.displayReference("https://github.com/owner/repo/issues/abc"))
            .isEqualTo("https://github.com/owner/repo/issues/abc")
    }

    @Test
    fun `unrecognized values are trimmed and have their whitespace collapsed`() {
        assertThat(WorkflowTicket.displayReference("  github \n issue\t 1909 ")).isEqualTo("github issue 1909")
    }

    @Test
    fun `a long unrecognized value is cut to 64 characters with an ellipsis`() {
        assertThat(WorkflowTicket.displayReference("x".repeat(64))).isEqualTo("x".repeat(64))
        assertThat(WorkflowTicket.displayReference("x".repeat(65))).isEqualTo("x".repeat(64) + "…")
    }

    @Test
    fun `recognized forms keep priority over the raw fallback`() {
        assertThat(WorkflowTicket.displayReference("see WZ-35428 for details")).isEqualTo("WZ-35428")
    }

    @Test
    fun `branch names are unchanged by the display reference`() {
        assertThat(WorkflowTicket.branchName("#123", workflowId = "w1")).isEqualTo("work/forge/123")
        assertThat(WorkflowTicket.branchName("owner/repo#123", workflowId = "w1")).isEqualTo("work/forge/123")
        assertThat(WorkflowTicket.branchName("ABC-1", workflowId = "w1")).isEqualTo("work/forge/ABC-1")
        // An unrecognized ticket shows in titles but never leaks into the branch name.
        assertThat(WorkflowTicket.branchName("github issue 1909", workflowId = "w1")).isEqualTo("work/forge/w1")
    }
}
