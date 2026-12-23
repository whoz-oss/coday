package io.whozoss.factory.workflow.domain

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * The shipped Coday default workflow is valid and usable: the latest version in `factory/workflows/coday-ticket-delivery.json`,
 * older ones in `factory/workflows/coday-ticket-delivery/<version>.json`.
 * 1.0.0 stays pinned by existing runs and is never edited; 1.1.0 adds the merge-conflict replay of the architect.
 */
class CodayTicketDeliveryDefinitionTest {
    private val versions = listOf("1.0.0", "1.1.0")

    /** The repository root: the closest ancestor of the working directory that holds the shipped files. */
    private val repositoryRoot: Path =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve(relative(versions.first()))) }

    private fun relative(version: String): Path =
        if (version == LATEST) {
            Path.of("factory", "workflows", "coday-ticket-delivery.json")
        } else {
            Path.of("factory", "workflows", "coday-ticket-delivery", "$version.json")
        }

    private companion object {
        /** The version held by `coday-ticket-delivery.json`; older ones live in the `coday-ticket-delivery` folder. */
        const val LATEST = "1.1.0"
    }

    @Suppress("UNCHECKED_CAST")
    private fun raw(version: String): Map<String, Any?> =
        ObjectMapper().readValue(Files.readAllBytes(repositoryRoot.resolve(relative(version))), Map::class.java) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun steps(version: String): List<Map<String, Any?>> = raw(version)["steps"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun responsibility(step: Map<String, Any?>) = step["responsibility"] as Map<String, Any?>

    @Test
    fun `each file is a valid canonical definition with the expected identity`() {
        versions.forEach { version ->
            val raw = raw(version)
            val validation = WorkflowDefinitionValidator.validate(raw)

            assertThat(validation).describedAs("$version: $validation").isInstanceOf(WorkflowDefinitionValidation.Valid::class.java)
            assertThat((raw["title"] as String).length).isLessThanOrEqualTo(256)
            assertThat(raw["workflowType"]).isEqualTo("coday-ticket-delivery")
            assertThat(raw["version"]).isEqualTo(version)
        }
    }

    @Test
    fun `every agent of the flow exists in the repository agents folder`() {
        versions.forEach { version ->
            val agents = steps(version).map(::responsibility).filter { it["kind"] == "agent" }.map { it["name"] as String }.toSet()

            assertThat(agents).containsExactlyInAnyOrder("Archay", "Frontay", "Sway", "Reviewer")
            agents.forEach { name ->
                assertThat(Files.isRegularFile(repositoryRoot.resolve("agents").resolve("$name.yaml"))).describedAs("agents/$name.yaml").isTrue()
            }
        }
    }

    @Test
    fun `the architect routes to frontend and backend and the reviewer joins them`() {
        versions.forEach { version ->
            val steps = steps(version)
            val architect = steps.single { it["id"] == "architect-design" }
            @Suppress("UNCHECKED_CAST")
            val decision = architect["decision"] as Map<String, Any?>
            @Suppress("UNCHECKED_CAST")
            val routes = (decision["routes"] as List<Map<String, Any?>>).map { it["name"] }
            val reviewer = steps.single { it["id"] == "reviewer-review" }

            assertThat(routes).containsExactlyInAnyOrder("frontend", "backend")
            assertThat(reviewer["join"]).isEqualTo("architect-design")
        }
    }

    @Test
    fun `the only code step is github-pr-checks and its failure returns to the architect`() {
        versions.forEach { version ->
            val steps = steps(version)
            val code = steps.map(::responsibility).filter { it["kind"] == "code" }

            assertThat(code.map { it["name"] }).containsExactly("github-pr-checks")
            @Suppress("UNCHECKED_CAST")
            val fail = (steps.single { it["id"] == "ci-checks" }["outcomeTransitions"] as Map<String, Any?>)["fail"] as Map<String, Any?>
            assertThat(fail).containsEntry("action", "return").containsEntry("target", "architect-design").containsEntry("maxCycles", 6)
        }
    }

    @Test
    fun `1_1_0 lets the architect resolve a merge conflict while 1_0_0 is unchanged`() {
        val oldArchitect = steps("1.0.0").single { it["id"] == "architect-design" }
        val newArchitect = steps("1.1.0").single { it["id"] == "architect-design" }

        assertThat(oldArchitect.toString()).doesNotContain("PR_MERGE_CONFLICT")
        assertThat(newArchitect["entry"].toString()).contains("PR_MERGE_CONFLICT", "pr-merge-conflict")
        assertThat(newArchitect["mission"] as String).contains("merge conflict", "merge commit is the only commit allowed")
        assertThat(raw("1.0.0")["version"]).isEqualTo("1.0.0")
    }
}
