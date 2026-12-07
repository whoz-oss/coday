package io.whozoss.factory.adapter.agentos

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class VerdictDeriverRuntimeProofTest {
    private val context = VerdictDeriver.DerivationContext("case-1")
    private val positioned = HighWaterMark("2026-01-01T00:00:00Z", "base")
    private val empty = HighWaterMark(null, null)

    @Test fun `old idle covered by baseline yields no proof`() {
        val result = derive(listOf(status("old", "case-1", "2025-12-31T23:59:59Z", "IDLE")), positioned)
        assertThat(result.runtimeProof).isNull()
        assertThat(result.verdict).isNull()
    }

    @Test fun `terminal event of another case and transient event yield no proof`() {
        val result = derive(listOf(status("other", "case-2", "2026-01-01T00:00:01Z", "IDLE"), CaseEventView("transient","ThinkingEvent","case-1","2026-01-01T00:00:02Z",emptyMap())), positioned)
        assertThat(result.runtimeProof).isNull()
    }

    @Test fun `fresh idle proves only current case while business verdict remains indeterminate`() {
        val result = derive(listOf(status("fresh", "case-1", "2026-01-01T00:00:01Z", "IDLE")), positioned)
        assertThat(result.runtimeProof).isEqualTo(VerdictDeriver.RuntimeCaseTerminationProof("case-1","attempt-1","fresh","IDLE"))
        assertThat(result.verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((result.verdict as AgentOsExecutionVerdict.Indeterminate).reason).isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
    }

    @Test fun `absent baseline never yields proof while explicitly captured empty baseline does`() {
        val events=listOf(status("fresh","case-1","2026-01-01T00:00:01Z","IDLE"))
        assertThat(derive(events,null).runtimeProof).isNull()
        assertThat(derive(events,empty).runtimeProof).isNotNull()
    }

    @Test fun `terminal followed by running does not prove termination`() {
        val result=derive(listOf(status("idle","case-1","2026-01-01T00:00:01Z","IDLE"),status("running","case-1","2026-01-01T00:00:02Z","RUNNING")),positioned)
        assertThat(result.runtimeProof).isNull()
        assertThat(result.verdict).isNull()
    }

    @Test fun `legacy derive preserves business verdict`() {
        val events=listOf(status("fresh","case-1","2026-01-01T00:00:01Z","IDLE"))
        assertThat(VerdictDeriver.derive(events,context)).isEqualTo(derive(events,empty).verdict)
    }

    @Test fun `an unresumed pause keeps the proof of its IDLE and derives a pause wait`() {
        val result = derive(listOf(running("r0"), limit("limit"), idle("idle")), empty)

        assertThat(result.runtimeProof).isEqualTo(VerdictDeriver.RuntimeCaseTerminationProof("case-1", "attempt-1", "idle", "IDLE"))
        assertThat(result.verdict).isInstanceOf(AgentOsExecutionVerdict.WaitingHuman::class.java)
        assertThat((result.verdict as AgentOsExecutionVerdict.WaitingHuman).waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_MAX_ITERATIONS)
    }

    @Test fun `AC12 - a question then IDLE then a turn-starting user message keeps the question wait and its proof`() {
        val result = derive(
            listOf(running("r0"), question("q1"), idle("idle"), userMessage("u1")),
            empty,
        )

        assertThat(result.runtimeProof).isEqualTo(VerdictDeriver.RuntimeCaseTerminationProof("case-1", "attempt-1", "idle", "IDLE"))
        assertThat(result.verdict).isInstanceOf(AgentOsExecutionVerdict.WaitingHuman::class.java)
        val verdict = result.verdict as AgentOsExecutionVerdict.WaitingHuman
        assertThat(verdict.waitKind).isEqualTo(VerdictDeriver.WAIT_KIND_QUESTION)
        assertThat(verdict.questionRef).isEqualTo("q1")
    }

    @Test fun `resume guard - a pause then IDLE then a turn-starting user message has no verdict and no proof`() {
        val result = derive(listOf(running("r0"), limit("limit"), idle("idle"), userMessage("u1")), empty)

        assertThat(result.verdict).isNull()
        assertThat(result.runtimeProof).isNull()
    }

    @Test fun `resume guard - a confirmation resolved after the IDLE has no verdict and no proof`() {
        val result = derive(
            listOf(running("r0"), agentRunning("ar1", "Reviewer"), pending("p1"), idle("idle"), resolved("c1", "p1")),
            empty,
        )

        assertThat(result.verdict).isNull()
        assertThat(result.runtimeProof).isNull()
    }

    @Test fun `a message that does not start a turn leaves the pause IDLE proof untouched`() {
        val result = derive(
            listOf(running("r0"), limit("limit"), idle("idle"), userMessage("u1", startsAgentTurn = false)),
            empty,
        )

        assertThat(result.runtimeProof?.eventId).isEqualTo("idle")
        assertThat(result.verdict).isInstanceOf(AgentOsExecutionVerdict.WaitingHuman::class.java)
    }

    @Test fun `a pause resumed then killed keeps the KILLED proof`() {
        val result = derive(
            listOf(running("r0"), limit("limit"), idle("idle"), userMessage("u1"), running("r1"), status("killed", "case-1", "2026-01-01T00:00:05Z", "KILLED")),
            empty,
        )

        assertThat(result.runtimeProof).isEqualTo(VerdictDeriver.RuntimeCaseTerminationProof("case-1", "attempt-1", "killed", "KILLED"))
        assertThat(result.verdict).isInstanceOf(AgentOsExecutionVerdict.Failed::class.java)
        assertThat((result.verdict as AgentOsExecutionVerdict.Failed).code).isEqualTo(VerdictDeriver.AGENT_CASE_KILLED)
    }

    @Test fun `a pause resumed then a normal finish proves the new IDLE and stays Indeterminate`() {
        val result = derive(
            listOf(running("r0"), limit("limit"), idle("idle"), userMessage("u1"), running("r1"), idle("idle2")),
            empty,
        )

        assertThat(result.runtimeProof).isEqualTo(VerdictDeriver.RuntimeCaseTerminationProof("case-1", "attempt-1", "idle2", "IDLE"))
        assertThat(result.verdict).isInstanceOf(AgentOsExecutionVerdict.Indeterminate::class.java)
        assertThat((result.verdict as AgentOsExecutionVerdict.Indeterminate).reason).isEqualTo(VerdictDeriver.AGENT_NO_STRUCTURED_RESULT)
    }

    private fun idle(id: String) = status(id, "case-1", "2026-01-01T00:00:03Z", "IDLE")
    private fun running(id: String) = status(id, "case-1", "2026-01-01T00:00:01Z", "RUNNING")
    private fun event(id: String, type: String, fields: Map<String, Any?> = emptyMap()) =
        CaseEventView(id, type, "case-1", "2026-01-01T00:00:02Z", mapOf<String, Any?>("id" to id, "type" to type, "caseId" to "case-1") + fields)
    private fun limit(id: String) = event(id, CaseEventView.AGENT_FINISHED_EVENT, mapOf("agentName" to "Builder", "maxIterationsReached" to 50))
    private fun question(id: String) = event(id, CaseEventView.QUESTION_EVENT, mapOf("question" to "Which branch?"))
    private fun agentRunning(id: String, agent: String) = event(id, CaseEventView.AGENT_RUNNING_EVENT, mapOf("agentName" to agent))
    private fun pending(id: String) = event(id, CaseEventView.PENDING_CONFIRMATION_EVENT, mapOf("toolName" to "deploy"))
    private fun resolved(id: String, pendingId: String) = event(id, CaseEventView.CONFIRMATION_RESOLVED_EVENT, mapOf("pendingEventId" to pendingId))
    private fun userMessage(id: String, startsAgentTurn: Boolean? = null): CaseEventView {
        val fields = mutableMapOf<String, Any?>("actor" to mapOf("role" to "USER"), "content" to "Continue")
        if (startsAgentTurn != null) fields["startsAgentTurn"] = startsAgentTurn
        return event(id, CaseEventView.MESSAGE_EVENT, fields)
    }

    private fun derive(events:List<CaseEventView>,baseline:HighWaterMark?)=VerdictDeriver.deriveWithProof(events,context,"attempt-1",baseline)
    private fun status(id:String,caseId:String,timestamp:String,status:String)=CaseEventView(id,CaseEventView.CASE_STATUS_EVENT,caseId,timestamp,mapOf("status" to status))
}
