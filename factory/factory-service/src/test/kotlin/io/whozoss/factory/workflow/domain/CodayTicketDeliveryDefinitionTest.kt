package io.whozoss.factory.workflow.domain

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/** The shipped Coday default workflow (`factory/workflows/coday-ticket-delivery/1.0.0.json`) is valid and usable. */
class CodayTicketDeliveryDefinitionTest {
    private val relative = Path.of("factory", "workflows", "coday-ticket-delivery", "1.0.0.json")

    /** The repository root: the closest ancestor of the working directory that holds the shipped file. */
    private val repositoryRoot: Path =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }.first { Files.isRegularFile(it.resolve(relative)) }

    @Suppress("UNCHECKED_CAST")
    private val raw: Map<String, Any?> =
        ObjectMapper().readValue(Files.readAllBytes(repositoryRoot.resolve(relative)), Map::class.java) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private val steps: List<Map<String, Any?>> = raw["steps"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun responsibility(step: Map<String, Any?>) = step["responsibility"] as Map<String, Any?>

    @Test
    fun `the file is a valid canonical definition with the expected identity`() {
        val validation = WorkflowDefinitionValidator.validate(raw)

        assertThat(validation).describedAs(validation.toString()).isInstanceOf(WorkflowDefinitionValidation.Valid::class.java)
        assertThat((raw["title"] as String).length).isLessThanOrEqualTo(256)
        assertThat(raw["workflowType"]).isEqualTo("coday-ticket-delivery")
        assertThat(raw["version"]).isEqualTo("1.0.0")
    }

    @Test
    fun `every agent of the flow exists in the repository agents folder`() {
        val agents = steps.map(::responsibility).filter { it["kind"] == "agent" }.map { it["name"] as String }.toSet()

        assertThat(agents).containsExactlyInAnyOrder("Archay", "Frontay", "Sway", "Reviewer")
        agents.forEach { name ->
            assertThat(Files.isRegularFile(repositoryRoot.resolve("agents").resolve("$name.yaml"))).describedAs("agents/$name.yaml").isTrue()
        }
    }

    @Test
    fun `the architect routes to frontend and backend and the reviewer joins them`() {
        val architect = steps.single { it["id"] == "architect-design" }
        @Suppress("UNCHECKED_CAST")
        val decision = architect["decision"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val routes = (decision["routes"] as List<Map<String, Any?>>).map { it["name"] }
        val reviewer = steps.single { it["id"] == "reviewer-review" }

        assertThat(routes).containsExactlyInAnyOrder("frontend", "backend")
        assertThat(reviewer["join"]).isEqualTo("architect-design")
    }

    @Test
    fun `the only code step is github-pr-checks`() {
        val code = steps.map(::responsibility).filter { it["kind"] == "code" }

        assertThat(code.map { it["name"] }).containsExactly("github-pr-checks")
    }
}
