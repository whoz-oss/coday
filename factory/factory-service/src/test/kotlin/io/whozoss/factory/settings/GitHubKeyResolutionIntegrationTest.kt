package io.whozoss.factory.settings

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.capability.CapabilityOutcome
import io.whozoss.factory.ci.GitHubChecksClient
import io.whozoss.factory.ci.GitHubChecksProperties
import io.whozoss.factory.ci.PullRequestChecksCapability
import io.whozoss.factory.ci.PullRequestChecksContext
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.workstream.WorkstreamService
import io.whozoss.factory.workstream.web.CreateWorkstreamRequest
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.transaction.PlatformTransactionManager

/**
 * Run -> Workstream -> Key resolution end to end: the real [GitHubKeyStore] feeds the real
 * [PullRequestChecksCapability], and a local HTTP server standing in for api.github.com records which bearer
 * each workstream sends. There is no other credential source to fall back to.
 */
class GitHubKeyResolutionIntegrationTest : Neo4jDomainIntegrationTest() {

    @Autowired private lateinit var neo4jClient: Neo4jClient
    @Autowired private lateinit var workstreams: WorkstreamService
    @Autowired private lateinit var transactionManager: PlatformTransactionManager
    @TempDir lateinit var repo: Path

    private lateinit var github: HttpServer
    private val pullsAuthorizations = mutableListOf<String?>()
    private var pullsStatus = 200
    private val cipherKey = "a-strong-key-for-tests"
    private val cipherSalt = "0123456789abcdef"
    private val logs = ListAppender<ILoggingEvent>()
    private val rootLogger get() = LoggerFactory.getLogger("ROOT") as Logger
    private var previousLevel: Level? = null

    private val org get() = ORGANIZATION_ID

    @BeforeEach
    fun start() {
        github = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        github.createContext("/") { exchange ->
            when (exchange.requestURI.path) {
                "/user" -> reply(exchange, 200, """{"login":"octocat"}""")
                "/repos/acme/widgets/pulls" -> {
                    pullsAuthorizations += exchange.requestHeaders.getFirst("Authorization")
                    reply(exchange, pullsStatus, if (pullsStatus == 200) "[]" else """{"message":"nope"}""")
                }
                else -> reply(exchange, 404, "{}")
            }
        }
        github.start()
        val dir = Files.createDirectories(repo.resolve(".git"))
        Files.writeString(dir.resolve("config"), "[remote \"origin\"]\n\turl = https://github.com/acme/widgets.git\n")
        Files.writeString(dir.resolve("HEAD"), "ref: refs/heads/feat/ci\n")
        logs.start()
        previousLevel = rootLogger.level
        rootLogger.level = Level.DEBUG
        rootLogger.addAppender(logs)
    }

    @AfterEach
    fun stop() {
        github.stop(0)
        rootLogger.detachAppender(logs)
        rootLogger.level = previousLevel
    }

    private fun reply(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private val properties get() = GitHubChecksProperties(apiBaseUrl = "http://127.0.0.1:${github.address.port}", requestTimeoutMs = 3_000)

    private fun newStore(key: String = cipherKey) = GitHubKeyStore(neo4jClient, SecretCipher(key, cipherSalt))

    private fun service() = GitHubKeyService(newStore(), GitHubChecksClient(properties), workstreams, transactionManager, agentOs)

    /** AgentOS lets the caller read any namespace in this suite. */
    private val agentOs =
        mockk<AgentOsProxyClient>().also {
            every { it.fetchNamespace(any(), any()) } answers { mapOf("id" to firstArg<String>()) }
        }

    private fun newCapability(from: GitHubKeyStore = newStore()) =
        PullRequestChecksCapability(properties, GitHubChecksClient(properties), from)

    private fun workstream(slug: String) {
        workstreams.create(
            TenantScope(org, slug),
            CreateWorkstreamRequest(slug = slug, name = "WS $slug", status = "active", namespaceId = UUID.randomUUID().toString()),
        )
    }

    private fun check(workstreamId: String, using: PullRequestChecksCapability = newCapability()): CapabilityOutcome =
        using.check("ci", repo, PullRequestChecksContext(null, null, null, org, workstreamId))

    private fun refused(outcome: CapabilityOutcome) = outcome as CapabilityOutcome.CodeRefused

    @Test
    fun `each workstream sends the token of its own key and a shared key serves all its workstreams`() {
        listOf("ws1", "ws2", "ws3").forEach(::workstream)
        val service = service()
        val keyA = service.create(org, "Key A", "tok-a", "alice")
        val keyB = service.create(org, "Key B", "tok-b", "alice")
        service.assign(org, keyA.keyId, listOf("ws1", "ws2"), false, "alice")
        service.assign(org, keyB.keyId, listOf("ws3"), false, "alice")

        check("ws1"); check("ws2"); check("ws3")

        assertThat(pullsAuthorizations).containsExactly("Bearer tok-a", "Bearer tok-a", "Bearer tok-b")
    }

    @Test
    fun `a replaced token is used by the next check of every workstream of the key`() {
        listOf("ws1", "ws2").forEach(::workstream)
        val service = service()
        val keyA = service.create(org, "Key A", "tok-a", "alice")
        service.assign(org, keyA.keyId, listOf("ws1", "ws2"), false, "alice")
        val capability = newCapability()
        check("ws1", capability)

        service.update(org, keyA.keyId, null, "tok-a-rotated", "alice")
        check("ws1", capability); check("ws2", capability)

        assertThat(pullsAuthorizations).containsExactly("Bearer tok-a", "Bearer tok-a-rotated", "Bearer tok-a-rotated")
    }

    @Test
    fun `a deleted key leaves its workstream refused without any request and never falls back to another key`() {
        listOf("ws1", "ws3").forEach(::workstream)
        val service = service()
        val keyA = service.create(org, "Key A", "tok-a", "alice")
        val keyB = service.create(org, "Key B", "tok-b", "alice")
        service.assign(org, keyA.keyId, listOf("ws1"), false, "alice")
        service.assign(org, keyB.keyId, listOf("ws3"), false, "alice")

        service.delete(org, keyB.keyId, "alice")
        val outcome = refused(check("ws3"))

        assertThat(outcome.code).isEqualTo("CI_GITHUB_KEY_MISSING")
        assertThat(outcome.message).contains("ws3")
        assertThat(pullsAuthorizations).isEmpty()
    }

    @Test
    fun `a workstream that never had a key is refused`() {
        workstream("ws1")
        service().create(org, "Unassigned", "tok-a", "alice")

        assertThat(refused(check("ws1")).code).isEqualTo("CI_GITHUB_KEY_MISSING")
        assertThat(pullsAuthorizations).isEmpty()
    }

    @Test
    fun `a key GitHub rejects is refused naming the key and no other key is tried`() {
        listOf("ws1", "ws3").forEach(::workstream)
        val service = service()
        val keyA = service.create(org, "Key A", "tok-a", "alice")
        val keyB = service.create(org, "Key B", "tok-b", "alice")
        service.assign(org, keyA.keyId, listOf("ws1"), false, "alice")
        service.assign(org, keyB.keyId, listOf("ws3"), false, "alice")
        pullsStatus = 401

        val outcome = refused(check("ws1"))

        assertThat(outcome.code).isEqualTo("CI_GITHUB_REFUSED")
        assertThat(outcome.message).contains("'Key A'", "HTTP 401").doesNotContain("tok-a")
        assertThat(pullsAuthorizations).containsExactly("Bearer tok-a")
    }

    @Test
    fun `a token sealed with another server key is unreadable and nothing is sent`() {
        workstream("ws1")
        val service = service()
        val keyA = service.create(org, "Key A", "tok-a", "alice")
        service.assign(org, keyA.keyId, listOf("ws1"), false, "alice")

        val outcome = refused(check("ws1", newCapability(newStore(key = "another-server-key"))))

        assertThat(outcome.code).isEqualTo("CI_GITHUB_KEY_UNREADABLE")
        assertThat(outcome.message).contains("'Key A'")
        assertThat(pullsAuthorizations).isEmpty()
    }

    @Test
    fun `a namespace configured before any workstream or run is served by the same workstream and key at its first run`() {
        val namespace = UUID.randomUUID().toString()
        assertThat(workstreams.findByNamespace(org, namespace)).isNull()
        val service = service()
        val keyA = service.create(org, "Key A", "tok-a", "alice")
        val keyB = service.create(org, "Key B", "tok-b", "alice")

        val assigned = service.assign(org, keyA.keyId, emptyList(), false, "alice", listOf(namespace))

        val configured = assigned.key.workstreamIds.single()
        // Exactly what WorkflowController.createRun and WorkstreamServiceController.startWorkflow do at the first run.
        val firstRun = workstreams.findOrInitializeForNamespace(org, namespace)
        assertThat(firstRun.workstreamId).isEqualTo(configured)
        check(firstRun.workstreamId)
        assertThat(pullsAuthorizations).containsExactly("Bearer tok-a")
        // The key of another namespace is not used for it.
        service.assign(org, keyB.keyId, emptyList(), false, "alice", listOf(UUID.randomUUID().toString()))
        check(firstRun.workstreamId)
        assertThat(pullsAuthorizations).containsExactly("Bearer tok-a", "Bearer tok-a")
    }

    @Test
    fun `no log line contains a token`() {
        workstream("ws1")
        val service = service()
        val keyA = service.create(org, "Key A", "tok-a-very-secret", "alice")
        service.assign(org, keyA.keyId, listOf("ws1"), false, "alice")
        service.update(org, keyA.keyId, null, "tok-a-rotated-secret", "alice")
        check("ws1")
        service.test(org, keyA.keyId)
        service.delete(org, keyA.keyId, "alice")

        val all = logs.list.joinToString("\n") { it.formattedMessage }
        assertThat(all).doesNotContain("tok-a-very-secret").doesNotContain("tok-a-rotated-secret")
    }
}
