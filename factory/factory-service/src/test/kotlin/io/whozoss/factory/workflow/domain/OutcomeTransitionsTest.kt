package io.whozoss.factory.workflow.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class OutcomeTransitionsTest {
    private fun step(id: String, vararg deps: String) = WorkflowStepDefinition(id, id,
        WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Executor"), deps.toList())
    private fun returning(target: String, max: Int? = null) = OutcomeTransitions(fail = OutcomeAction("return", target, max))
    private fun researching(target: String, max: Int? = null) =
        OutcomeTransitions(needsResearch = OutcomeAction("return", target, max))

    @Test
    fun `strict actions reject unknown fields missing destinations fractions and misplaced budgets`() {
        assertThat(OutcomeTransitions.parse(mapOf("fail" to mapOf("action" to "return", "target" to "analyze"))))
            .isEqualTo(returning("analyze"))
        // needsResearch follows the exact same block / return rules as fail.
        assertThat(OutcomeTransitions.parse(mapOf("needsResearch" to mapOf("action" to "return", "target" to "a", "maxCycles" to 3))))
            .isEqualTo(researching("a", 3))
        assertThat(OutcomeTransitions.parse(mapOf("needsResearch" to mapOf("action" to "block"))))
            .isEqualTo(OutcomeTransitions(needsResearch = OutcomeAction("block")))
        val invalid = listOf(
            mapOf("fail" to mapOf("action" to "return")),
            mapOf("fail" to mapOf("action" to "return", "target" to "a", "maxCycles" to 1.5)),
            mapOf("fail" to mapOf("action" to "return", "target" to "a", "maxCycles" to 0)),
            mapOf("fail" to mapOf("action" to "block", "target" to "a")),
            mapOf("pass" to mapOf("action" to "activate", "target" to "a", "maxCycles" to 2)),
            mapOf("pass" to mapOf("action" to "jump", "target" to "a")),
            mapOf("needsResearch" to mapOf("action" to "return")),
            mapOf("needsResearch" to mapOf("action" to "block", "target" to "a")),
            mapOf("needsResearch" to mapOf("action" to "block", "maxCycles" to 2)),
            mapOf("needsResearch" to mapOf("action" to "return", "target" to "a", "maxCycles" to 1.5)),
            mapOf("needsResearch" to mapOf("action" to "return", "target" to "a", "maxCycles" to 0)),
            mapOf("needsResearch" to mapOf("action" to "return", "target" to "a", "maxCycles" to 11)),
            mapOf("needsResearch" to mapOf("action" to "retry", "target" to "a")),
            mapOf("needsResearch" to mapOf("action" to "return", "target" to "a", "extra" to true)),
            mapOf("unknownOutcome" to mapOf("action" to "block")),
        )
        invalid.forEach { assertThat(OutcomeTransitions.parse(it)).describedAs(it.toString()).isNull() }
    }

    @Test
    fun `return scope includes every descendant and preserves unrelated branches`() {
        val steps = listOf(step("a"), step("b", "a"), step("review", "b").copy(outcomeTransitions = returning("a")),
            step("approval", "review").copy(responsibility = WorkflowStepResponsibility(ResponsibilityKind.HUMAN, "Owner")),
            step("independent"))
        assertThat(OutcomeReplayPlan.error(steps)).isNull()
        assertThat(OutcomeReplayPlan.scope(steps, "a")).containsExactlyInAnyOrder("a", "b", "review", "approval")
        assertThat(OutcomeReplayPlan.error(steps.map { if (it.id == "review") it.copy(outcomeTransitions = returning("independent")) else it }))
            .isEqualTo("return_target_must_be_self_or_ancestor")
        assertThat(OutcomeReplayPlan.error(listOf(step("a").copy(outcomeTransitions = returning("a"))))).isNull()
    }

    @Test
    fun `PASS destination retains AND and other successor activation`() {
        val steps = listOf(step("a").copy(outcomeTransitions = OutcomeTransitions(pass = OutcomeAction("activate", "join"))),
            step("b"), step("join", "a", "b"), step("other", "a"))
        assertThat(OutcomeReplayPlan.error(steps)).isNull()
        val statuses = mapOf("a" to "completed", "b" to "running", "join" to "pending", "other" to "pending")
        assertThat(SessionSequencer.evaluate(steps, statuses).ready).containsExactly("other")
        assertThat(SessionSequencer.evaluate(steps, statuses + ("b" to "completed")).ready).containsExactly("join", "other")
    }

    @Test
    fun `partial decision replay and overlapping regions are rejected`() {
        val decision = step("choose").copy(decision = WorkflowDecision("single", listOf(WorkflowRoute("x", "front"), WorkflowRoute("y", "back"))))
        val steps = listOf(decision, step("front", "choose"), step("back", "choose"),
            step("join", "front", "back").copy(join = "choose", outcomeTransitions = returning("front")))
        assertThat(OutcomeReplayPlan.error(steps)).isEqualTo("return_splits_decision_region")
        assertThat(OutcomeReplayPlan.error(steps.map { if (it.id == "join") it.copy(outcomeTransitions = returning("choose")) else it })).isNull()
        assertThat(OutcomeReplayPlan.error(listOf(step("a"), step("b", "a").copy(outcomeTransitions = returning("a")),
            step("c", "b").copy(outcomeTransitions = returning("b"))))).isEqualTo("overlapping_return_regions")
    }

    @Test
    fun `code return declarations are explicitly rejected`() {
        val candidate = step("work").copy(responsibility = WorkflowStepResponsibility(ResponsibilityKind.CODE, "Executor"),
            outcomeTransitions = returning("work"))
        assertThat(OutcomeReplayPlan.error(listOf(candidate))).isEqualTo("return_requires_agent_result")
    }

    private fun human(id: String, vararg deps: String) = step(id, *deps)
        .copy(responsibility = WorkflowStepResponsibility(ResponsibilityKind.HUMAN, "Owner"))

    @Test
    fun `a human step may declare fail return to itself or an ancestor`() {
        val steps = listOf(step("plan"), human("review", "plan").copy(outcomeTransitions = returning("plan", 3)))
        assertThat(OutcomeReplayPlan.error(steps)).isNull()
        assertThat(OutcomeReplayPlan.scope(steps, "plan")).containsExactlyInAnyOrder("plan", "review")
        assertThat(OutcomeReplayPlan.error(listOf(human("solo").copy(outcomeTransitions = returning("solo"))))).isNull()
    }

    @Test
    fun `a human fail return still refuses bad targets and shared rules`() {
        // Not an ancestor.
        val unrelated = listOf(step("plan"), step("other"), human("review", "plan").copy(outcomeTransitions = returning("other")))
        assertThat(OutcomeReplayPlan.error(unrelated)).isEqualTo("return_target_must_be_self_or_ancestor")
        // Unknown target.
        val missing = listOf(step("plan"), human("review", "plan").copy(outcomeTransitions = returning("nowhere")))
        assertThat(OutcomeReplayPlan.error(missing)).isEqualTo("return_target_must_be_self_or_ancestor")
        // A region that would recreate the work branch is refused for a human gate too.
        val branch = listOf(step("prepare").copy(responsibility = WorkflowStepResponsibility(ResponsibilityKind.CODE, "prepare-work-branch")),
            human("review", "prepare").copy(outcomeTransitions = returning("prepare")))
        assertThat(OutcomeReplayPlan.error(branch)).isEqualTo("return_replays_branch_initialization")
        // Overlapping regions with a different budget are still refused.
        val overlapping = listOf(step("a"), step("b", "a").copy(outcomeTransitions = returning("a", 2)),
            human("c", "b").copy(outcomeTransitions = returning("a", 5)))
        assertThat(OutcomeReplayPlan.error(overlapping)).isEqualTo("overlapping_return_regions")
    }

    @Test
    fun `a human step cannot return on needsResearch`() {
        val steps = listOf(step("plan"), human("review", "plan").copy(outcomeTransitions = researching("plan")))
        assertThat(OutcomeReplayPlan.error(steps)).isEqualTo("return_requires_agent_result")
    }

    @Test
    fun `return is accepted on the github-pr-checks code step only`() {
        val ci = step("ci", "a").copy(
            responsibility = WorkflowStepResponsibility(ResponsibilityKind.CODE, "github-pr-checks"),
            outcomeTransitions = returning("a"),
        )
        assertThat(OutcomeReplayPlan.error(listOf(step("a"), ci))).isNull()
        // Any other code step keeps the explicit rejection.
        val build = ci.copy(responsibility = WorkflowStepResponsibility(ResponsibilityKind.CODE, "build"))
        assertThat(OutcomeReplayPlan.error(listOf(step("a"), build))).isEqualTo("return_requires_agent_result")
        // A human step named like the CI capability is a plain human step: it returns as a reviewer rejection,
        // and this does not make it a CI step.
        val human = ci.copy(responsibility = WorkflowStepResponsibility(ResponsibilityKind.HUMAN, "github-pr-checks"))
        assertThat(OutcomeReplayPlan.error(listOf(step("a"), human))).isNull()
    }

    @Test
    fun `needsResearch return is accepted on agent steps only`() {
        val agent = listOf(step("design"), step("build", "design").copy(outcomeTransitions = researching("design")))
        assertThat(OutcomeReplayPlan.error(agent)).isNull()
        // A step may also return to itself.
        assertThat(OutcomeReplayPlan.error(listOf(step("solo").copy(outcomeTransitions = researching("solo"))))).isNull()

        // Code and human steps never produce NEEDS_RESEARCH, including the CI capability that may declare fail.return.
        val rejected = listOf(
            ResponsibilityKind.CODE to "build",
            ResponsibilityKind.CODE to "github-pr-checks",
            ResponsibilityKind.HUMAN to "Owner",
        )
        for ((kind, name) in rejected) {
            val candidate = step("work", "design").copy(
                responsibility = WorkflowStepResponsibility(kind, name),
                outcomeTransitions = researching("design"),
            )
            assertThat(OutcomeReplayPlan.error(listOf(step("design"), candidate)))
                .describedAs("$kind $name")
                .isEqualTo("return_requires_agent_result")
        }
        // The CI step keeps its fail.return, which stays valid.
        val ci = step("ci", "design").copy(
            responsibility = WorkflowStepResponsibility(ResponsibilityKind.CODE, "github-pr-checks"),
            outcomeTransitions = returning("design"),
        )
        assertThat(OutcomeReplayPlan.error(listOf(step("design"), ci))).isNull()
    }

    @Test
    fun `needsResearch return applies the same target and region rules as fail return`() {
        val steps = listOf(step("a"), step("b", "a"), step("independent"))
        fun with(transitions: OutcomeTransitions) = steps.map { if (it.id == "b") it.copy(outcomeTransitions = transitions) else it }
        assertThat(OutcomeReplayPlan.error(with(OutcomeTransitions(needsResearch = OutcomeAction("return")))))
            .isEqualTo("invalid_outcome_transitions")
        assertThat(OutcomeReplayPlan.error(with(researching("independent")))).isEqualTo("return_target_must_be_self_or_ancestor")
        assertThat(OutcomeReplayPlan.error(with(researching("missing")))).isEqualTo("return_target_must_be_self_or_ancestor")

        val decision = step("choose").copy(decision = WorkflowDecision("single", listOf(WorkflowRoute("x", "front"), WorkflowRoute("y", "back"))))
        val branching = listOf(decision, step("front", "choose"), step("back", "choose"),
            step("join", "front", "back").copy(join = "choose", outcomeTransitions = researching("front")))
        assertThat(OutcomeReplayPlan.error(branching)).isEqualTo("return_splits_decision_region")
        assertThat(OutcomeReplayPlan.error(branching.map { if (it.id == "join") it.copy(outcomeTransitions = researching("choose")) else it })).isNull()

        val withBranchSetup = listOf(
            step("setup").copy(responsibility = WorkflowStepResponsibility(ResponsibilityKind.AGENT, "Gitay")),
            step("build", "setup").copy(outcomeTransitions = researching("setup")),
        )
        assertThat(OutcomeReplayPlan.error(withBranchSetup)).isEqualTo("return_replays_branch_initialization")
    }

    @Test
    fun `fail return and needsResearch return share one region budget`() {
        // The same step declaring both on the same target and budget is accepted.
        val both = OutcomeTransitions(fail = OutcomeAction("return", "design", 2), needsResearch = OutcomeAction("return", "design", 2))
        assertThat(OutcomeReplayPlan.error(listOf(step("design"), step("build", "design").copy(outcomeTransitions = both)))).isNull()

        // Several steps returning to the same ancestor with the same budget (default 2 vs explicit 2) are accepted.
        val shared = listOf(
            step("design"),
            step("build", "design").copy(outcomeTransitions = researching("design", 2)),
            step("review", "build").copy(outcomeTransitions = returning("design")),
        )
        assertThat(OutcomeReplayPlan.error(shared)).isNull()

        // A mismatched budget on the same region is rejected, whatever the outcome kind.
        val mismatch = shared.map { if (it.id == "build") it.copy(outcomeTransitions = researching("design", 3)) else it }
        assertThat(OutcomeReplayPlan.error(mismatch)).isEqualTo("overlapping_return_regions")
        val mismatchOnSameStep = OutcomeTransitions(fail = OutcomeAction("return", "design", 2), needsResearch = OutcomeAction("return", "design", 4))
        assertThat(OutcomeReplayPlan.error(listOf(step("design"), step("build", "design").copy(outcomeTransitions = mismatchOnSameStep))))
            .isEqualTo("overlapping_return_regions")

        // Distinct overlapping regions are rejected too.
        val overlapping = listOf(step("a"), step("b", "a").copy(outcomeTransitions = researching("a")),
            step("c", "b").copy(outcomeTransitions = returning("b")))
        assertThat(OutcomeReplayPlan.error(overlapping)).isEqualTo("overlapping_return_regions")
    }

    @Test
    fun `the domain CI constant equals the capability step name`() {
        assertThat(OutcomeReplayPlan.CI_RETURN_CAPABLE).isEqualTo(io.whozoss.factory.capability.GITHUB_PR_CHECKS)
    }

    @Test
    fun `canonical serialization is opt in and survives policy reconstruction`() {
        val legacyStep = mapOf("id" to "a", "name" to "a", "responsibility" to mapOf("kind" to "agent", "name" to "Executor"), "dependsOn" to emptyList<String>())
        val raw = mapOf("schemaVersion" to "1", "workflowType" to "test", "version" to "1.0.0", "title" to "Test", "steps" to listOf(legacyStep))
        val legacy = WorkflowDefinitionValidator.validate(raw) as WorkflowDefinitionValidation.Valid
        assertThat(legacy.definition).isEqualTo(raw)
        val transition = returning("a").toJson()
        val valid = WorkflowDefinitionValidator.validate(raw + ("steps" to listOf(legacyStep + ("outcomeTransitions" to transition)))) as WorkflowDefinitionValidation.Valid
        assertThat(valid.steps.single().outcomeTransitions).isEqualTo(returning("a"))
        assertThat((valid.definition["steps"] as List<*>).single()).isEqualTo(legacyStep + ("outcomeTransitions" to transition))
    }

    @Test
    fun `omitting needsResearch keeps the canonical serialization and hash byte identical`() {
        // No needsResearch key is ever emitted when it is not declared.
        assertThat(returning("a").toJson()).isEqualTo(mapOf("fail" to mapOf("action" to "return", "target" to "a")))
        assertThat(returning("a").toJson()).doesNotContainKey("needsResearch")
        assertThat(OutcomeTransitions(pass = OutcomeAction("continue")).toJson()).doesNotContainKey("needsResearch")

        val legacyStep = mapOf("id" to "a", "name" to "a", "responsibility" to mapOf("kind" to "agent", "name" to "Executor"), "dependsOn" to emptyList<String>())
        val raw = mapOf("schemaVersion" to "1", "workflowType" to "test", "version" to "1.0.0", "title" to "Test", "steps" to listOf(legacyStep))
        val withFail = raw + ("steps" to listOf(legacyStep + ("outcomeTransitions" to returning("a").toJson())))
        val validated = WorkflowDefinitionValidator.validate(withFail) as WorkflowDefinitionValidation.Valid
        assertThat(hashWorkflowDefinition(validated.definition)).isEqualTo(hashWorkflowDefinition(withFail))

        // Declaring it is serialized, and does change the hash of that (new) definition.
        val withResearch = raw + ("steps" to listOf(legacyStep + ("outcomeTransitions" to researching("a", 2).toJson())))
        val research = WorkflowDefinitionValidator.validate(withResearch) as WorkflowDefinitionValidation.Valid
        assertThat(research.steps.single().outcomeTransitions).isEqualTo(researching("a", 2))
        assertThat((research.definition["steps"] as List<*>).single())
            .isEqualTo(legacyStep + ("outcomeTransitions" to mapOf("needsResearch" to mapOf("action" to "return", "target" to "a", "maxCycles" to 2))))
        assertThat(hashWorkflowDefinition(research.definition)).isNotEqualTo(hashWorkflowDefinition(validated.definition))
    }

    @Test
    fun `the definition validator refuses needsResearch return on a code step`() {
        val codeStep = mapOf("id" to "a", "name" to "a", "responsibility" to mapOf("kind" to "code", "name" to "github-pr-checks"), "dependsOn" to emptyList<String>())
        val raw = mapOf("schemaVersion" to "1", "workflowType" to "test", "version" to "1.0.0", "title" to "Test",
            "steps" to listOf(codeStep + ("outcomeTransitions" to researching("a").toJson())))
        val invalid = WorkflowDefinitionValidator.validate(raw)
        assertThat(invalid).isInstanceOf(WorkflowDefinitionValidation.Invalid::class.java)
        assertThat((invalid as WorkflowDefinitionValidation.Invalid).error.details["reason"]).isEqualTo("return_requires_agent_result")
    }
}
