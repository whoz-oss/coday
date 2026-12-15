package io.whozoss.factory.settings

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.ci.GitHubChecksClient
import io.whozoss.factory.ci.GitHubChecksProperties
import io.whozoss.factory.error.FactoryException
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.proxy.AgentOsUnavailableException
import io.whozoss.factory.workstream.WorkstreamService
import io.whozoss.factory.workstream.web.CreateWorkstreamRequest
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.transaction.PlatformTransactionManager

/** [GitHubKeyService] against embedded Neo4j and a local server standing in for api.github.com. */
class GitHubKeyServiceIntegrationTest : Neo4jDomainIntegrationTest() {

    @Autowired private lateinit var neo4jClient: Neo4jClient
    @Autowired private lateinit var workstreams: WorkstreamService
    @Autowired private lateinit var transactionManager: PlatformTransactionManager

    private lateinit var github: HttpServer
    private var userStatus = 200
    private val userCalls = mutableListOf<String?>()
    private val other = "org-other"
    private val cipherKey = "a-strong-key-for-tests"
    private val cipherSalt = "0123456789abcdef"

    /** Namespaces AgentOS lets the caller read; every other id answers 404 (null), like AgentOS does. */
    private val readableNamespaces = mutableSetOf<String>()
    private val agentOs = mockk<AgentOsProxyClient>()

    @BeforeEach
    fun start() {
        every { agentOs.fetchNamespace(any(), any()) } answers {
            val namespaceId = firstArg<String>()
            if (namespaceId in readableNamespaces) mapOf("id" to namespaceId, "name" to "Name of $namespaceId") else null
        }
        github = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        github.createContext("/") { exchange ->
            val body = if (exchange.requestURI.path == "/user") {
                userCalls += exchange.requestHeaders.getFirst("Authorization")
                if (userStatus == 200) """{"login":"octocat"}""" else """{"message":"Bad credentials"}"""
            } else "{}"
            val status = if (exchange.requestURI.path == "/user") userStatus else 404
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        github.start()
    }

    @AfterEach
    fun stop() = github.stop(0)

    private fun service(cipherKey: String = this.cipherKey): GitHubKeyService {
        val properties = GitHubChecksProperties(apiBaseUrl = "http://127.0.0.1:${github.address.port}", requestTimeoutMs = 3_000)
        return GitHubKeyService(
            GitHubKeyStore(neo4jClient, SecretCipher(cipherKey, cipherSalt)),
            GitHubChecksClient(properties), workstreams, transactionManager, agentOs,
        )
    }

    private fun workstream(slug: String, organizationId: String = ORGANIZATION_ID) {
        workstreams.create(
            TenantScope(organizationId, slug),
            CreateWorkstreamRequest(slug = slug, name = "WS $slug", status = "active", namespaceId = UUID.randomUUID().toString()),
        )
    }

    private fun assignmentNodes(workstreamId: String): Long =
        neo4jClient.query("MATCH (a:GitHubKeyAssignment {organizationId: \$org, workstreamId: \$ws}) RETURN count(a) AS n")
            .bindAll(mapOf("org" to ORGANIZATION_ID, "ws" to workstreamId)).fetch().one().get()["n"] as Long

    private fun failure(block: () -> Unit): FactoryException = catchThrowable { block() } as FactoryException

    /** A fresh namespace id that AgentOS lets the caller read but that has never had a workstream. */
    private fun readableNamespace(): String = UUID.randomUUID().toString().also { readableNamespaces += it }

    private fun count(label: String): Long =
        neo4jClient.query("MATCH (n:$label) RETURN count(n) AS n").fetch().one().get()["n"] as Long

    private fun workstreamsOfNamespace(namespaceId: String, organizationId: String = ORGANIZATION_ID): List<String> =
        neo4jClient.query("MATCH (w:Workstream {organizationId: \$org, namespaceId: \$ns}) RETURN w.workstreamId AS id")
            .bindAll(mapOf("org" to organizationId, "ns" to namespaceId)).fetch().all().map { it["id"] as String }

    private val org = ORGANIZATION_ID

    @Test
    fun `a created key is verified, sealed at rest, masked and readable after a restart`() {
        val created = service().create(org, "  Whoz  ", "ghp_abcdefghijklmnopqrstuvwxyz0123456789", "alice")

        assertThat(created.name).isEqualTo("Whoz")
        assertThat(created.status).isEqualTo("connected")
        assertThat(created.login).isEqualTo("octocat")
        assertThat(created.maskedToken).isEqualTo("ghp_…6789")
        assertThat(created.toString()).doesNotContain("ghp_abcdefghijklmnopqrstuvwxyz0123456789")
        val stored = neo4jClient.query("MATCH (k:GitHubKey {keyId: \$id}) RETURN k.token AS token")
            .bind(created.keyId).to("id").fetch().one().get()["token"] as String
        assertThat(stored).startsWith("enc:v1:").doesNotContain("ghp_abcdefghijklmnopqrstuvwxyz0123456789")

        // A new service instance simulates a Factory restart with the same server key.
        val restarted = service()
        assertThat(restarted.overview(org).keys.single().name).isEqualTo("Whoz")
        assertThat(GitHubKeyStore(neo4jClient, SecretCipher(cipherKey, cipherSalt)).readToken(org, created.keyId))
            .isEqualTo("ghp_abcdefghijklmnopqrstuvwxyz0123456789")
        assertThat(GitHubKeyStore(neo4jClient, SecretCipher("another-key", cipherSalt)).readToken(org, created.keyId)).isNull()
    }

    @Test
    fun `a token GitHub rejects is a 422 and nothing is stored, a rejected replacement keeps the previous token`() {
        userStatus = 401
        val rejected = failure { service().create(org, "Bad", "tok-bad", "alice") }
        assertThat(rejected.statusCode).isEqualTo(422)
        assertThat(rejected.errorCode).isEqualTo("GITHUB_TOKEN_REJECTED")
        assertThat(service().overview(org).keys).isEmpty()

        userStatus = 200
        val key = service().create(org, "Good", "tok-good", "alice")
        userStatus = 401
        assertThat(failure { service().update(org, key.keyId, null, "tok-new", "alice") }.statusCode).isEqualTo(422)
        assertThat(GitHubKeyStore(neo4jClient, SecretCipher(cipherKey, cipherSalt)).readToken(org, key.keyId)).isEqualTo("tok-good")
    }

    @Test
    fun `an unreachable GitHub does not block the save and is reported in the status`() {
        userStatus = 503

        val created = service().create(org, "Offline", "tok-offline", "alice")

        assertThat(created.status).isEqualTo("unreachable")
        assertThat(created.message).startsWith("Could not reach GitHub")
    }

    @Test
    fun `invalid names and tokens are 400 and change nothing`() {
        listOf(null, "", "   ", "x".repeat(101), "bad\nname").forEach { name ->
            val error = failure { service().create(org, name, "tok", "alice") }
            assertThat(error.statusCode).isEqualTo(400)
            assertThat(error.errorCode).isEqualTo("INVALID_GITHUB_KEY_NAME")
        }
        listOf(null, "", "   ", "with space", "with\nnewline", "x".repeat(513)).forEach { token ->
            val error = failure { service().create(org, "Name", token, "alice") }
            assertThat(error.statusCode).isEqualTo(400)
            assertThat(error.errorCode).isEqualTo("INVALID_VALUE")
        }
        assertThat(failure { service().update(org, UUID.randomUUID().toString(), null, null, "alice") }.errorCode).isEqualTo("BAD_REQUEST")
        assertThat(userCalls).isEmpty()
        assertThat(service().overview(org).keys).isEmpty()
    }

    @Test
    fun `a name is unique per organization, case-insensitively, and a rename can keep its own name`() {
        val service = service()
        val key = service.create(org, "Whoz", "tok-1", "alice")

        val duplicate = failure { service.create(org, "WHOZ", "tok-2", "alice") }
        assertThat(duplicate.statusCode).isEqualTo(409)
        assertThat(duplicate.errorCode).isEqualTo("GITHUB_KEY_NAME_CONFLICT")
        val second = service.create(org, "Other", "tok-3", "alice")
        assertThat(failure { service.update(org, second.keyId, "whoz", null, "alice") }.errorCode).isEqualTo("GITHUB_KEY_NAME_CONFLICT")
        assertThat(service.update(org, key.keyId, "Whoz", null, "alice").name).isEqualTo("Whoz")
        assertThat(service.update(org, key.keyId, "Renamed", null, "alice").name).isEqualTo("Renamed")
        // The same name is free in another organization.
        assertThat(service.create(other, "Whoz", "tok-4", "bob").name).isEqualTo("Whoz")
    }

    @Test
    fun `assigning a workstream held by another key needs a transfer and a refusal changes nothing`() {
        listOf("ws1", "ws2").forEach { workstream(it) }
        val service = service()
        val a = service.create(org, "A", "tok-a", "alice")
        val b = service.create(org, "B", "tok-b", "alice")
        service.assign(org, a.keyId, listOf("ws1"), false, "alice")

        val refused = failure { service.assign(org, b.keyId, listOf("ws1", "ws2"), false, "alice") }

        assertThat(refused.statusCode).isEqualTo(409)
        assertThat(refused.errorCode).isEqualTo("GITHUB_KEY_TRANSFER_REQUIRED")
        val conflicts = (refused.details as Map<*, *>)["conflicts"] as List<*>
        assertThat(conflicts).hasSize(1)
        assertThat((conflicts.single() as Map<*, *>)["workstreamId"]).isEqualTo("ws1")
        assertThat((conflicts.single() as Map<*, *>)["currentKeyName"]).isEqualTo("A")
        val unchanged = service.overview(org).workstreams.associate { it.workstreamId to it.githubKeyId }
        assertThat(unchanged).containsEntry("ws1", a.keyId).containsEntry("ws2", null)

        val moved = service.assign(org, b.keyId, listOf("ws1", "ws2"), true, "alice")

        assertThat(moved.transferredWorkstreamIds).containsExactly("ws1")
        assertThat(moved.key.workstreamIds).containsExactly("ws1", "ws2")
        assertThat(moved.workstreams.associate { it.workstreamId to it.githubKeyId }).containsEntry("ws1", b.keyId)
        assertThat(assignmentNodes("ws1")).isEqualTo(1)
    }

    @Test
    fun `the requested set is exact, so workstreams removed from a key stay keyless and delete reports the impacted ones`() {
        listOf("ws1", "ws2", "ws3").forEach { workstream(it) }
        val service = service()
        val a = service.create(org, "A", "tok-a", "alice")
        service.assign(org, a.keyId, listOf("ws1", "ws2", "ws3"), false, "alice")

        val narrowed = service.assign(org, a.keyId, listOf("ws1"), false, "alice")

        assertThat(narrowed.unassignedWorkstreamIds).containsExactly("ws2", "ws3")
        assertThat(narrowed.workstreams.filter { it.githubKeyId == null }.map { it.workstreamId }).containsExactly("ws2", "ws3")
        val deleted = service.delete(org, a.keyId, "alice")
        assertThat(deleted.unassignedWorkstreamIds).containsExactly("ws1")
        assertThat(service.overview(org).keys).isEmpty()
        assertThat(service.overview(org).workstreams.map { it.githubKeyId }).containsOnlyNulls()
        assertThat(assignmentNodes("ws1")).isZero()
    }

    @Test
    fun `an unknown workstream is a 404 and writes nothing`() {
        workstream("ws1")
        val service = service()
        val a = service.create(org, "A", "tok-a", "alice")

        val error = failure { service.assign(org, a.keyId, listOf("ws1", "ghost"), false, "alice") }

        assertThat(error.statusCode).isEqualTo(404)
        assertThat(error.errorCode).isEqualTo("WORKSTREAM_NOT_FOUND")
        assertThat((error.details as Map<*, *>)["workstreamIds"]).isEqualTo(listOf("ghost"))
        assertThat(assignmentNodes("ws1")).isZero()
    }

    @Test
    fun `concurrent transfers of one workstream to two keys leave exactly one assignment`() {
        workstream("ws1")
        val service = service()
        val a = service.create(org, "A", "tok-a", "alice")
        val b = service.create(org, "B", "tok-b", "alice")
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val futures = (0 until threads).map { index ->
            pool.submit {
                ready.countDown()
                go.await()
                service.assign(org, if (index % 2 == 0) a.keyId else b.keyId, listOf("ws1"), true, "alice")
            }
        }
        ready.await()
        go.countDown()
        futures.forEach { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()

        assertThat(assignmentNodes("ws1")).isEqualTo(1)
        val holders = service.overview(org).keys.filter { "ws1" in it.workstreamIds }
        assertThat(holders).hasSize(1)
    }

    @Test
    fun `another organization cannot read, update, test, assign or delete a key nor assign a workstream of this one`() {
        workstream("ws1")
        workstream("ws9", other)
        val service = service()
        val a = service.create(org, "A", "tok-a", "alice")

        assertThat(service.overview(other).keys).isEmpty()
        assertThat(service.overview(other).workstreams.map { it.workstreamId }).containsExactly("ws9")
        listOf<() -> Unit>(
            { service.update(other, a.keyId, "Hijack", null, "mallory") },
            { service.test(other, a.keyId) },
            { service.assign(other, a.keyId, listOf("ws9"), true, "mallory") },
            { service.delete(other, a.keyId, "mallory") },
        ).forEach { call ->
            val error = failure(call)
            assertThat(error.statusCode).isEqualTo(404)
            assertThat(error.errorCode).isEqualTo("GITHUB_KEY_NOT_FOUND")
        }
        val ownKey = service.create(other, "Own", "tok-own", "mallory")
        val foreign = failure { service.assign(other, ownKey.keyId, listOf("ws1"), true, "mallory") }
        assertThat(foreign.statusCode).isEqualTo(404)
        assertThat(foreign.errorCode).isEqualTo("WORKSTREAM_NOT_FOUND")
        assertThat(service.overview(org).keys.single().name).isEqualTo("A")
        assertThat(assignmentNodes("ws1")).isZero()
    }

    @Test
    fun `test re-verifies the stored token and records the fresh status`() {
        val service = service()
        val key = service.create(org, "A", "tok-a", "alice")
        userCalls.clear()
        userStatus = 401

        val tested = service.test(org, key.keyId)

        assertThat(tested.status).isEqualTo("invalid")
        assertThat(userCalls).containsExactly("Bearer tok-a")
        assertThat(service.overview(org).keys.single().status).isEqualTo("invalid")
        // A token sealed by another server key cannot be tested.
        userStatus = 200
        assertThat(service("another-key").test(org, key.keyId).status).isEqualTo("invalid")
    }

    @Test
    fun `reading the overview initializes no workstream and starts no run for an accessible namespace without workstream`() {
        readableNamespace()
        val service = service()
        service.create(org, "A", "tok-a", "alice")
        val workstreamsBefore = count("Workstream")
        val instancesBefore = count("WorkflowInstance")

        service.overview(org)
        service.overview(org)

        assertThat(count("Workstream")).isEqualTo(workstreamsBefore)
        assertThat(count("WorkflowInstance")).isEqualTo(instancesBefore)
        verify(exactly = 0) { agentOs.fetchNamespace(any(), any()) }
    }

    @Test
    fun `assigning a namespace without workstream initializes its workstream and the key without any run`() {
        val namespace = readableNamespace()
        val service = service()
        val a = service.create(org, "A", "tok-a", "alice")

        val result = service.assign(org, a.keyId, emptyList(), false, "alice", listOf(namespace.uppercase()))

        val initialized = workstreamsOfNamespace(namespace).single()
        assertThat(initialized).isEqualTo("namespace-$namespace")
        assertThat(result.key.workstreamIds).containsExactly(initialized)
        val row = result.workstreams.single { it.workstreamId == initialized }
        assertThat(row.status).isEqualTo("active")
        assertThat(row.namespaceId).isEqualTo(namespace)
        assertThat(row.githubKeyId).isEqualTo(a.keyId)
        assertThat(count("WorkflowInstance")).isZero()
        assertThat(assignmentNodes(initialized)).isEqualTo(1)
        // The caller identity is the one AgentOS authorizes.
        verify { agentOs.fetchNamespace(namespace, "alice") }

        // Saving the same destination again is idempotent.
        service.assign(org, a.keyId, emptyList(), false, "alice", listOf(namespace))
        assertThat(workstreamsOfNamespace(namespace)).containsExactly(initialized)
        assertThat(assignmentNodes(initialized)).isEqualTo(1)
    }

    @Test
    fun `a namespace that already has a workstream resolves to it and leaves its identity, status and settings untouched`() {
        val namespace = readableNamespace()
        workstreams.create(
            TenantScope(org, "custom-ws"),
            CreateWorkstreamRequest(
                slug = "custom-ws", name = "Custom name", status = "paused", namespaceId = namespace,
                allowedWorkflowTypes = listOf("ticket-delivery"), governancePolicyRef = "policy-1",
            ),
        )
        val before = workstreams.listByOrganization(org).single { it["workstreamId"] == "custom-ws" }
        val service = service()
        val a = service.create(org, "A", "tok-a", "alice")

        val result = service.assign(org, a.keyId, emptyList(), false, "alice", listOf(namespace))

        assertThat(result.key.workstreamIds).containsExactly("custom-ws")
        assertThat(workstreamsOfNamespace(namespace)).containsExactly("custom-ws")
        assertThat(workstreams.listByOrganization(org).single { it["workstreamId"] == "custom-ws" }).isEqualTo(before)
        assertThat(result.workstreams.single().status).isEqualTo("paused")
    }

    @Test
    fun `an unknown or unauthorized namespace is a 404 and nothing is written, even next to a valid one`() {
        val allowed = readableNamespace()
        val refused = UUID.randomUUID().toString()
        workstream("ws1")
        val service = service()
        val a = service.create(org, "A", "tok-a", "alice")
        service.assign(org, a.keyId, listOf("ws1"), false, "alice")
        val workstreamsBefore = count("Workstream")

        val error = failure { service.assign(org, a.keyId, emptyList(), false, "alice", listOf(allowed, refused)) }

        assertThat(error.statusCode).isEqualTo(404)
        assertThat(error.errorCode).isEqualTo("NAMESPACE_NOT_FOUND")
        assertThat((error.details as Map<*, *>)["namespaceIds"]).isEqualTo(listOf(refused))
        assertThat(count("Workstream")).isEqualTo(workstreamsBefore)
        assertThat(workstreamsOfNamespace(allowed)).isEmpty()
        assertThat(service.overview(org).keys.single().workstreamIds).containsExactly("ws1")
        assertThat(assignmentNodes("ws1")).isEqualTo(1)
    }

    @Test
    fun `a namespace id that is not a UUID is a 400 and nothing is written`() {
        val allowed = readableNamespace()
        val service = service()
        val a = service.create(org, "A", "tok-a", "alice")
        val workstreamsBefore = count("Workstream")

        val error = failure { service.assign(org, a.keyId, emptyList(), false, "alice", listOf(allowed, "not-a-uuid")) }

        assertThat(error.statusCode).isEqualTo(400)
        assertThat(error.errorCode).isEqualTo("INVALID_WORKSTREAM_NAMESPACE")
        assertThat(count("Workstream")).isEqualTo(workstreamsBefore)
        assertThat(service.overview(org).keys.single().workstreamIds).isEmpty()
    }

    @Test
    fun `an unreachable AgentOS is a 502 and nothing is written`() {
        val namespace = readableNamespace()
        every { agentOs.fetchNamespace(any(), any()) } throws AgentOsUnavailableException("AgentOS is down")
        val service = service()
        val a = service.create(org, "A", "tok-a", "alice")

        val error = failure { service.assign(org, a.keyId, emptyList(), false, "alice", listOf(namespace)) }

        assertThat(error.statusCode).isEqualTo(502)
        assertThat(error.errorCode).isEqualTo("AGENTOS_UNAVAILABLE")
        assertThat(count("Workstream")).isZero()
        assertThat(service.overview(org).keys.single().workstreamIds).isEmpty()
    }

    @Test
    fun `a namespace whose workstream holds another key needs an explicit transfer that carries the namespace id`() {
        val namespace = readableNamespace()
        val service = service()
        val a = service.create(org, "A", "tok-a", "alice")
        val b = service.create(org, "B", "tok-b", "alice")
        val held = service.assign(org, a.keyId, emptyList(), false, "alice", listOf(namespace)).key.workstreamIds.single()

        val refused = failure { service.assign(org, b.keyId, emptyList(), false, "alice", listOf(namespace)) }

        assertThat(refused.statusCode).isEqualTo(409)
        assertThat(refused.errorCode).isEqualTo("GITHUB_KEY_TRANSFER_REQUIRED")
        val conflict = ((refused.details as Map<*, *>)["conflicts"] as List<*>).single() as Map<*, *>
        assertThat(conflict["workstreamId"]).isEqualTo(held)
        assertThat(conflict["namespaceId"]).isEqualTo(namespace)
        assertThat(conflict["currentKeyName"]).isEqualTo("A")
        assertThat(service.overview(org).workstreams.single().githubKeyId).isEqualTo(a.keyId)

        val moved = service.assign(org, b.keyId, emptyList(), true, "alice", listOf(namespace))

        assertThat(moved.transferredWorkstreamIds).containsExactly(held)
        assertThat(service.overview(org).workstreams.single().githubKeyId).isEqualTo(b.keyId)
        assertThat(assignmentNodes(held)).isEqualTo(1)
    }

    @Test
    fun `concurrent assignments of one fresh namespace converge to one workstream and one assignment`() {
        val namespace = readableNamespace()
        val service = service()
        val a = service.create(org, "A", "tok-a", "alice")
        val b = service.create(org, "B", "tok-b", "alice")
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val futures = (0 until threads).map { index ->
            pool.submit {
                ready.countDown()
                go.await()
                service.assign(org, if (index % 2 == 0) a.keyId else b.keyId, emptyList(), true, "alice", listOf(namespace))
            }
        }
        ready.await()
        go.countDown()
        futures.forEach { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()

        val initialized = workstreamsOfNamespace(namespace).single()
        assertThat(assignmentNodes(initialized)).isEqualTo(1)
        assertThat(service.overview(org).keys.filter { initialized in it.workstreamIds }).hasSize(1)
        assertThat(count("WorkflowInstance")).isZero()
    }

    @Test
    fun `the same namespace id in another organization initializes that organization's own workstream`() {
        val namespace = readableNamespace()
        val service = service()
        val a = service.create(org, "A", "tok-a", "alice")
        val own = service.create(other, "Own", "tok-own", "mallory")
        service.assign(org, a.keyId, emptyList(), false, "alice", listOf(namespace))

        val result = service.assign(other, own.keyId, emptyList(), false, "mallory", listOf(namespace))

        assertThat(workstreamsOfNamespace(namespace, org)).hasSize(1)
        assertThat(workstreamsOfNamespace(namespace, other)).hasSize(1)
        assertThat(result.key.workstreamIds).containsExactly(workstreamsOfNamespace(namespace, other).single())
        assertThat(service.overview(org).keys.single().workstreamIds).containsExactly(workstreamsOfNamespace(namespace, org).single())
        assertThat(service.overview(other).workstreams.single().githubKeyId).isEqualTo(own.keyId)
    }
}
