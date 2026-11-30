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
    fun `blank or unrecognized values give no reference`() {
        assertThat(WorkflowTicket.displayReference(null)).isNull()
        assertThat(WorkflowTicket.displayReference("   ")).isNull()
        assertThat(WorkflowTicket.displayReference("abc_slug")).isNull()
        assertThat(WorkflowTicket.displayReference("0")).isNull()
        assertThat(WorkflowTicket.displayReference("x_AB-12")).isNull()
        assertThat(WorkflowTicket.displayReference("a.AB-12")).isNull()
        assertThat(WorkflowTicket.displayReference("AB-0")).isNull()
        assertThat(WorkflowTicket.displayReference("https://github.com/owner/repo/issues/abc")).isNull()
    }

    @Test
    fun `branch names are unchanged by the display reference`() {
        assertThat(WorkflowTicket.branchName("#123", workflowId = "w1")).isEqualTo("work/forge/123")
        assertThat(WorkflowTicket.branchName("owner/repo#123", workflowId = "w1")).isEqualTo("work/forge/123")
        assertThat(WorkflowTicket.branchName("ABC-1", workflowId = "w1")).isEqualTo("work/forge/ABC-1")
    }
}
