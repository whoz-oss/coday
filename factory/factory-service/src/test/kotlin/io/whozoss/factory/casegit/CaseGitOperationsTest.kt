package io.whozoss.factory.casegit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CaseGitOperationsTest {
    /** Answers each GIT tool from a script, recording (caseId, tool, payload). */
    private class ScriptedTools(private val answers: Map<String, MutableList<AppToolResult>>) : AppTools {
        val calls = mutableListOf<Triple<String?, String, Map<String, Any?>>>()

        override fun call(namespaceId: String, caseId: String?, toolName: String, payload: Map<String, Any?>): AppToolResult {
            calls += Triple(caseId, toolName, payload)
            return answers[toolName]?.removeFirstOrNull() ?: error("unexpected $toolName")
        }
    }

    private fun ok(text: String) = AppToolResult(true, text)

    private val detached = ok("HEAD is detached at abc123\nNo local changes")
    private fun onBranch(pushed: Boolean, changes: Boolean) = ok(
        buildString {
            appendLine("On branch factory/BUG-7 at abc123")
            appendLine(if (pushed) "The branch matches the last pushed or fetched commit" else "The branch has not been pushed")
            append(if (changes) "Changes (1):\n M src/Order.kt" else "No local changes")
        },
    )

    @Test
    fun `a detached worktree gets the branch at the same commit`() {
        val tools = ScriptedTools(
            mapOf(
                "GIT__git_status" to mutableListOf(detached, onBranch(pushed = false, changes = false)),
                "GIT__git_create_branch" to mutableListOf(ok("Switched to new branch factory/BUG-7 at abc123")),
            ),
        )

        val run = CaseGitOperations(tools).ensureBranch("ns", "root-case", "factory/BUG-7")

        assertTrue(run.passed, run.log)
        assertEquals(listOf("GIT__git_status", "GIT__git_create_branch", "GIT__git_status"), tools.calls.map { it.second })
        assertTrue(tools.calls.all { it.first == "root-case" })
        assertEquals(mapOf("name" to "factory/BUG-7"), tools.calls[1].third)
    }

    @Test
    fun `already on the branch is a no-op, another branch is refused`() {
        val same = ScriptedTools(mapOf("GIT__git_status" to mutableListOf(onBranch(pushed = false, changes = true))))
        assertTrue(CaseGitOperations(same).ensureBranch("ns", "c", "factory/BUG-7").passed)
        assertEquals(1, same.calls.size)

        val other = ScriptedTools(mapOf("GIT__git_status" to mutableListOf(ok("On branch main at abc123\nNo local changes"))))
        val refused = CaseGitOperations(other).ensureBranch("ns", "c", "factory/BUG-7")
        assertFalse(refused.passed)
        assertTrue("'main'" in refused.failure!!)
    }

    @Test
    fun `commits the agents' changes, pushes and opens a draft pull request`() {
        val tools = ScriptedTools(
            mapOf(
                "GIT__git_status" to mutableListOf(onBranch(pushed = false, changes = true)),
                "GIT__git_commit" to mutableListOf(ok("Committed def456 on factory/BUG-7")),
                "GIT__git_push" to mutableListOf(ok("Pushed factory/BUG-7 at def456")),
                "GIT__git_create_pull_request" to mutableListOf(ok("Opened pull request #42: https://github.com/acme/api/pull/42")),
            ),
        )

        val run = CaseGitOperations(tools).openPullRequest("ns", "root-case", "factory/BUG-7", "BUG-7: NPE", "[BUG-7] NPE", "body")

        assertTrue(run.passed, run.log)
        assertEquals(42, run.pullRequestNumber)
        assertEquals("https://github.com/acme/api/pull/42", run.pullRequestUrl)
        assertEquals(mapOf("message" to "BUG-7: NPE"), tools.calls[1].third)
        assertEquals(mapOf("title" to "[BUG-7] NPE", "body" to "body", "draft" to true), tools.calls[3].third)
        assertTrue("Opened pull request #42" in run.log)
    }

    @Test
    fun `an already committed and pushed branch only gets its pull request`() {
        val tools = ScriptedTools(
            mapOf(
                "GIT__git_status" to mutableListOf(onBranch(pushed = true, changes = false)),
                "GIT__git_create_pull_request" to mutableListOf(ok("Opened pull request #3: https://github.com/acme/api/pull/3")),
            ),
        )

        val run = CaseGitOperations(tools).openPullRequest("ns", "c", "factory/BUG-7", "m", "t", "b")

        assertTrue(run.passed)
        assertEquals(listOf("GIT__git_status", "GIT__git_create_pull_request"), tools.calls.map { it.second })
    }

    @Test
    fun `a replayed step gets back the pull request it already opened`() {
        val tools = ScriptedTools(
            mapOf(
                "GIT__git_status" to mutableListOf(onBranch(pushed = true, changes = false)),
                "GIT__git_create_pull_request" to mutableListOf(ok("Pull request #42 is already open: https://github.com/acme/api/pull/42")),
            ),
        )

        val run = CaseGitOperations(tools).openPullRequest("ns", "c", "factory/BUG-7", "m", "t", "b")

        assertTrue(run.passed)
        assertEquals(42, run.pullRequestNumber)
        assertEquals("https://github.com/acme/api/pull/42", run.pullRequestUrl)
        assertEquals(listOf("GIT__git_status", "GIT__git_create_pull_request"), tools.calls.map { it.second })
    }

    @Test
    fun `a refusal stops the step with its reason, nothing after it runs`() {
        val tools = ScriptedTools(
            mapOf(
                "GIT__git_status" to mutableListOf(onBranch(pushed = false, changes = false)),
                "GIT__git_push" to mutableListOf(AppToolResult(false, "", "AUTHORIZATION_REQUIRED", "authorize integration 'GIT'")),
            ),
        )

        val run = CaseGitOperations(tools).openPullRequest("ns", "c", "factory/BUG-7", "m", "t", "b")

        assertFalse(run.passed)
        assertEquals("push refused", run.failure)
        assertTrue("AUTHORIZATION_REQUIRED" in run.log)
        assertNull(run.pullRequestUrl)
        assertEquals(listOf("GIT__git_status", "GIT__git_push"), tools.calls.map { it.second })
    }

    @Test
    fun `the pull request needs the run's branch checked out`() {
        val tools = ScriptedTools(mapOf("GIT__git_status" to mutableListOf(detached)))

        val run = CaseGitOperations(tools).openPullRequest("ns", "c", "factory/BUG-7", "m", "t", "b")

        assertFalse(run.passed)
        assertTrue("detached HEAD" in run.failure!!)
    }
}
