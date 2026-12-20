package io.whozoss.durable.pipeline

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SupervisorBriefingTest {
    private fun brief(items: Map<String, String> = mapOf("a" to "- A"), instructions: String? = null) =
        Brief("text", Briefed(items = items, instructions = instructions, tools = true))

    @Test
    fun `an unknown case, then one message in five, is complete`() {
        val briefing = SupervisorBriefing()
        assertNull(briefing.known("c1"))
        briefing.posted("c1", null, brief())
        repeat(SupervisorBriefing.FULL_EVERY - 1) {
            val known = assertNotNull(briefing.known("c1"))
            briefing.posted("c1", known, brief())
        }
        assertNull(briefing.known("c1"), "the periodic complete message is due")
        assertNull(briefing.known("other"))
    }

    @Test
    fun `the items block is whole, then the changes, then one line when nothing changed`() {
        val current = linkedMapOf("a" to "- A [FIXING]", "b" to "- B [TICKETED]", "c" to "- C [DETECTED]")
        val whole = SupervisorBriefing.itemsBlock(current, null, 2)
        assertContains(whole, "- A [FIXING]")
        assertFalse("C [DETECTED]" in whole)
        assertContains(whole, "… and 1 more: call `list_items`")

        val delta = SupervisorBriefing.itemsBlock(current, mapOf("a" to "- A [TICKETED]", "b" to "- B [TICKETED]", "z" to "- Z [FIXING] · wf=9"), 10)
        assertContains(delta, "~ A [FIXING]")
        assertContains(delta, "+ C [DETECTED]")
        assertContains(delta, "- Z [FIXING]: no longer followed")
        assertFalse("B [TICKETED]" in delta)

        assertEquals(
            "Items: unchanged since your last message (3 followed; `list_items` for the details).\n",
            SupervisorBriefing.itemsBlock(current, current, 10),
        )
    }

    @Test
    fun `the owner's instructions are given whole once, then a reminder, again when changed, and their removal is said`() {
        val h1 = SupervisorBriefing.hash("Group by component")
        val h2 = SupervisorBriefing.hash("Never on Fridays")
        assertNull(SupervisorBriefing.hash("  "))
        assertEquals("FULL", SupervisorBriefing.instructionsBlock("FULL", h1, null))
        assertContains(SupervisorBriefing.instructionsBlock("FULL", h1, Briefed(instructions = h1))!!, "unchanged")
        assertEquals("FULL", SupervisorBriefing.instructionsBlock("FULL", h2, Briefed(instructions = h1)))
        assertContains(SupervisorBriefing.instructionsBlock(null, null, Briefed(instructions = h1))!!, "removed")
        assertNull(SupervisorBriefing.instructionsBlock(null, null, Briefed()))
    }
}
