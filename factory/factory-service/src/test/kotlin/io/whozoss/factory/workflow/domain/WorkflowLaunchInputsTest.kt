package io.whozoss.factory.workflow.domain

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** Unit tests of the declared launch inputs and of the validation of the create-run parameters. */
class WorkflowLaunchInputsTest {

    private fun input(
        name: String,
        type: WorkflowInputType,
        required: Boolean = false,
    ) = WorkflowInputDefinition(name, "Label of $name", type, required)

    private fun assertRefused(message: String, block: () -> Unit) {
        assertThatThrownBy(block)
            .isInstanceOf(WorkflowException::class.java)
            .hasFieldOrPropertyWithValue("errorCode", WorkflowErrorCodes.INVALID_START_REQUEST)
            .hasMessageContaining(message)
    }

    @Test
    fun `a definition without inputs keeps the optional ticket as free text`() {
        assertThat(WorkflowLaunchInputs.validate(null, mapOf("ticket" to "  WZ-1  "))).containsEntry("ticket", "WZ-1")
        assertThat(WorkflowLaunchInputs.validate(null, mapOf("ticket" to "  "))).isEmpty()
        assertThat(WorkflowLaunchInputs.validate(null, emptyMap())).isEmpty()
        // the historical contract accepts a legacy slug and caps it at 64 characters
        assertThat(WorkflowLaunchInputs.validate(null, mapOf("ticket" to "legacy-slug"))).containsEntry("ticket", "legacy-slug")
        assertRefused("at most 64") { WorkflowLaunchInputs.validate(null, mapOf("ticket" to "x".repeat(65))) }
    }

    @Test
    fun `an unknown parameter is refused whatever the declaration`() {
        assertRefused("Unsupported workflow parameters: b, z.") {
            WorkflowLaunchInputs.validate(null, mapOf("ticket" to "WZ-1", "z" to 1, "b" to 2))
        }
        assertRefused("Unsupported workflow parameters: ticket.") {
            WorkflowLaunchInputs.validate(emptyList(), mapOf("ticket" to "WZ-1"))
        }
        assertThat(WorkflowLaunchInputs.validate(emptyList(), emptyMap())).isEmpty()
    }

    @Test
    fun `a missing required input is refused and a blank one counts as missing`() {
        val declared = listOf(input("ticket", WorkflowInputType.INTEGER, required = true))
        assertRefused("Input 'ticket' is required.") { WorkflowLaunchInputs.validate(declared, emptyMap()) }
        assertRefused("Input 'ticket' is required.") { WorkflowLaunchInputs.validate(declared, mapOf("ticket" to "  ")) }
        assertRefused("Input 'ticket' is required.") { WorkflowLaunchInputs.validate(declared, mapOf("ticket" to null)) }
    }

    @Test
    fun `an integer comes from a number or a digit string and is normalized to a number`() {
        val declared = listOf(input("ticket", WorkflowInputType.INTEGER, required = true))
        assertThat(WorkflowLaunchInputs.validate(declared, mapOf("ticket" to 1912))).containsEntry("ticket", 1912L)
        assertThat(WorkflowLaunchInputs.validate(declared, mapOf("ticket" to " 1912 "))).containsEntry("ticket", 1912L)
        assertThat(WorkflowLaunchInputs.validate(declared, mapOf("ticket" to 1912.0))).containsEntry("ticket", 1912L)
        listOf<Any>(0, -3, "0", "012", "12a", "#12", 1.5, true, "1".repeat(13), 1_000_000_000_000L).forEach { bad ->
            assertRefused("must be a positive integer") { WorkflowLaunchInputs.validate(declared, mapOf("ticket" to bad)) }
        }
    }

    @Test
    fun `a ticket input accepts Jira keys and GitHub references only`() {
        val declared = listOf(input("ticket", WorkflowInputType.TICKET, required = true))
        listOf("ABC-123", "#123", "123", "owner/repo#123").forEach { good ->
            assertThat(WorkflowLaunchInputs.validate(declared, mapOf("ticket" to good))).containsEntry("ticket", good)
        }
        listOf<Any>("abc-1", "ABC-0", "free text", 123).forEach { bad ->
            assertRefused("must be a ticket reference") { WorkflowLaunchInputs.validate(declared, mapOf("ticket" to bad)) }
        }
    }

    @Test
    fun `a text input is trimmed capped at 256 characters and a blank one is absent`() {
        val declared = listOf(input("area", WorkflowInputType.TEXT))
        assertThat(WorkflowLaunchInputs.validate(declared, mapOf("area" to "  billing "))).containsEntry("area", "billing")
        assertThat(WorkflowLaunchInputs.validate(declared, mapOf("area" to "   "))).isEmpty()
        assertThat(WorkflowLaunchInputs.validate(declared, mapOf("area" to "x".repeat(256)))).hasSize(1)
        assertRefused("a text of at most 256 characters") { WorkflowLaunchInputs.validate(declared, mapOf("area" to "x".repeat(257))) }
        assertRefused("a text of at most 256 characters") { WorkflowLaunchInputs.validate(declared, mapOf("area" to 3)) }
    }

    @Test
    fun `ticketOf reads a string or an integral number`() {
        assertThat(WorkflowLaunchInputs.ticketOf(mapOf("ticket" to 1912))).isEqualTo("1912")
        assertThat(WorkflowLaunchInputs.ticketOf(mapOf("ticket" to 1912L))).isEqualTo("1912")
        assertThat(WorkflowLaunchInputs.ticketOf(mapOf("ticket" to " WZ-1 "))).isEqualTo("WZ-1")
        assertThat(WorkflowLaunchInputs.ticketOf(mapOf("ticket" to "  "))).isNull()
        assertThat(WorkflowLaunchInputs.ticketOf(emptyMap())).isNull()
    }

    @Test
    fun `declaredInputs is null for a definition without the key and parses the normalized block otherwise`() {
        assertThat(WorkflowLaunchInputs.declaredInputs(mapOf("steps" to emptyList<Any>()))).isNull()
        assertThat(WorkflowLaunchInputs.declaredInputs(mapOf("inputs" to emptyList<Any>()))).isEmpty()
        val declared = WorkflowLaunchInputs.declaredInputs(
            mapOf("inputs" to listOf(input("ticket", WorkflowInputType.INTEGER, required = true).toJson())),
        )
        assertThat(declared).containsExactly(input("ticket", WorkflowInputType.INTEGER, required = true))
    }
}
