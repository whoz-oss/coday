package io.whozoss.factory.workspace

import io.mockk.every
import io.mockk.mockk
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.proxy.AgentOsUnavailableException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/**
 * Classification of what AgentOS answers to the read-only pre-check: a missing right (404/403) is
 * "inaccessible", while a refused identity (401), an outage (5xx) or a transport failure are technical errors that
 * must never be reported as "the namespace is not accessible".
 */
class AgentOsWorkspacePrecheckAdapterTest {

    private val proxy = mockk<AgentOsProxyClient>()
    private val adapter = AgentOsWorkspacePrecheckAdapter(proxy)
    private val namespace = "ns-1"

    private fun failure(status: Int?) = AgentOsUnavailableException("AgentOS ${status ?: "unreachable"}", null, status)

    private fun assertCode(block: () -> Any?, code: String) {
        assertThatThrownBy { block() }
            .isInstanceOf(WorkspacePrecheckException::class.java)
            .hasFieldOrPropertyWithValue("errorCode", code)
    }

    @Test
    fun `the caller identity is forwarded to AgentOS`() {
        every { proxy.fetchNamespace(namespace, "alice") } returns mapOf("id" to namespace)

        assertThat(adapter.isNamespaceAccessible(namespace, "alice")).isTrue()
    }

    @Test
    fun `an absent namespace (404) is reported inaccessible`() {
        every { proxy.fetchNamespace(namespace, "alice") } returns null

        assertThat(adapter.isNamespaceAccessible(namespace, "alice")).isFalse()
    }

    @Test
    fun `a refused caller (403) is reported inaccessible`() {
        every { proxy.fetchNamespace(namespace, "alice") } throws failure(403)

        assertThat(adapter.isNamespaceAccessible(namespace, "alice")).isFalse()
    }

    @Test
    fun `a 401 is an auth rejection, never an inaccessible namespace`() {
        every { proxy.fetchNamespace(namespace, null) } throws failure(401)

        assertCode({ adapter.isNamespaceAccessible(namespace, null) }, WorkspacePrecheckCodes.AGENTOS_AUTH_REJECTED)
    }

    @Test
    fun `a 5xx is an AgentOS outage, never an inaccessible namespace`() {
        every { proxy.fetchNamespace(namespace, "alice") } throws failure(503)

        assertCode({ adapter.isNamespaceAccessible(namespace, "alice") }, WorkspacePrecheckCodes.AGENTOS_UNAVAILABLE)
    }

    @Test
    fun `a transport failure is an AgentOS outage, never an inaccessible namespace`() {
        every { proxy.fetchNamespace(namespace, "alice") } throws failure(null)

        assertCode({ adapter.isNamespaceAccessible(namespace, "alice") }, WorkspacePrecheckCodes.AGENTOS_UNAVAILABLE)
    }

    @Test
    fun `the Git association read classifies 403 as inaccessible and 401 or 5xx as technical`() {
        every { proxy.fetchNamespaceGit(namespace, "alice") } throws failure(403)
        assertCode({ adapter.namespaceGitState(namespace, "alice") }, WorkspacePrecheckCodes.NAMESPACE_INACCESSIBLE)

        every { proxy.fetchNamespaceGit(namespace, "alice") } throws failure(401)
        assertCode({ adapter.namespaceGitState(namespace, "alice") }, WorkspacePrecheckCodes.AGENTOS_AUTH_REJECTED)

        every { proxy.fetchNamespaceGit(namespace, "alice") } throws failure(500)
        assertCode({ adapter.namespaceGitState(namespace, "alice") }, WorkspacePrecheckCodes.AGENTOS_UNAVAILABLE)
    }

    @Test
    fun `a missing Git association endpoint (404) stays an absent state`() {
        every { proxy.fetchNamespaceGit(namespace, "alice") } returns null

        assertThat(adapter.namespaceGitState(namespace, "alice")).isNull()
    }

    @Test
    fun `the agent list stays best-effort on an outage but fails closed on a 401`() {
        every { proxy.fetchAgents(namespace, "alice") } throws failure(503)
        assertThat(adapter.availableAgents(namespace, "alice")).isNull()

        every { proxy.fetchAgents(namespace, "alice") } throws failure(401)
        assertCode({ adapter.availableAgents(namespace, "alice") }, WorkspacePrecheckCodes.AGENTOS_AUTH_REJECTED)
    }

    @Test
    fun `the technical codes are answered 502 and the access refusal 403`() {
        every { proxy.fetchNamespace(namespace, null) } throws failure(401)
        val rejected = runCatching { adapter.isNamespaceAccessible(namespace, null) }.exceptionOrNull()
        assertThat((rejected as WorkspacePrecheckException).statusCode).isEqualTo(502)

        every { proxy.fetchNamespaceGit(namespace, "alice") } throws failure(403)
        val inaccessible = runCatching { adapter.namespaceGitState(namespace, "alice") }.exceptionOrNull()
        assertThat((inaccessible as WorkspacePrecheckException).statusCode).isEqualTo(403)
    }
}
