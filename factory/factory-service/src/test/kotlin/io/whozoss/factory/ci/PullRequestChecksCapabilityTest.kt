package io.whozoss.factory.ci

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.whozoss.factory.capability.CapabilityOutcome
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Deterministic CI check against a local HTTP server standing in for api.github.com: no LLM, no process, no network. */
class PullRequestChecksCapabilityTest {

    @TempDir lateinit var repo: Path

    private lateinit var server: HttpServer
    private val sha = "0123456789abcdef0123456789abcdef01234567"
    private val baseSha = "fedcba9876543210fedcba9876543210fedcba98"
    private val routes = HashMap<String, (HttpExchange) -> Unit>()
    private val requests = mutableListOf<Pair<String, String?>>()

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests += exchange.requestURI.path to exchange.requestHeaders.getFirst("Authorization")
            val handler = routes[exchange.requestURI.path]
            if (handler == null) reply(exchange, 404, "{}") else handler(exchange)
        }
        server.start()
    }

    @AfterEach
    fun stopServer() = server.stop(0)

    private fun reply(exchange: HttpExchange, status: Int, body: String, headers: Map<String, String> = emptyMap()) {
        val bytes = body.toByteArray()
        headers.forEach { (k, v) -> exchange.responseHeaders.add(k, v) }
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    /** Credential resolver stand-in: the key of workstream `ws`, replaceable per test. */
    private var resolution: GitHubCredentialResolution =
        GitHubCredentialResolution.Resolved(GitHubCredential("key-1", "Whoz CI", "secret-token"))
    private val resolved = mutableListOf<Pair<String, String>>()
    private val resolver = GitHubCredentialResolver { organizationId, workstreamId ->
        resolved += organizationId to workstreamId
        resolution
    }
    private val runContext = PullRequestChecksContext(null, null, null, "org", "ws")

    private fun capability(repository: String = ""): PullRequestChecksCapability {
        val properties = GitHubChecksProperties(apiBaseUrl = "http://127.0.0.1:${server.address.port}", repository = repository, requestTimeoutMs = 3_000)
        return PullRequestChecksCapability(properties, GitHubChecksClient(properties), resolver)
    }

    private fun props(allowedRepositories: List<String> = emptyList()) =
        GitHubChecksProperties(apiBaseUrl = "http://127.0.0.1:${server.address.port}", allowedRepositories = allowedRepositories)

    private fun git(origin: String? = "https://github.com/acme/widgets.git", branch: String? = "feat/ci", head: String? = sha) {
        val dir = Files.createDirectories(repo.resolve(".git"))
        Files.deleteIfExists(dir.resolve("config"))
        if (origin != null) Files.writeString(dir.resolve("config"), "[core]\n\tbare = false\n[remote \"origin\"]\n\turl = $origin\n")
        Files.writeString(dir.resolve("HEAD"), if (branch != null) "ref: refs/heads/$branch\n" else "$sha\n")
        if (branch != null && head != null) {
            Files.createDirectories(dir.resolve("refs/heads/${branch.substringBeforeLast('/', "")}"))
            Files.writeString(dir.resolve("refs/heads/$branch"), "$head\n")
        }
    }

    private fun pull(draft: Boolean = false, headSha: String = sha, branch: String = "feat/ci", state: String = "open", mergedAt: String? = null) =
        """[{"number":7,"state":"$state","merged_at":${mergedAt?.let { "\"$it\"" } ?: "null"},"html_url":"https://github.com/acme/widgets/pull/7","draft":$draft,"head":{"ref":"$branch","sha":"$headSha"}}]"""

    private fun run(id: Long, name: String, status: String, conclusion: String?, app: String = "github-actions") =
        """{"id":$id,"name":"$name","status":"$status","conclusion":${conclusion?.let { "\"$it\"" }},"html_url":"https://ci/$id","app":{"slug":"$app"},"output":{"summary":"summary of $name"}}"""

    private fun detail(mergeable: String = "true", state: String = "clean", headSha: String = sha) =
        """{"number":7,"mergeable":$mergeable,"mergeable_state":"$state","head":{"ref":"feat/ci","sha":"$headSha"},"base":{"ref":"main","sha":"$baseSha"}}"""

    private fun graphql(decision: String?) =
        """{"data":{"repository":{"pullRequest":{"reviewDecision":${decision?.let { "\"$it\"" } ?: "null"}}}}}"""

    private fun cleanDetail() = detail()

    /** Defaults describe a mergeable PR (`clean`) on which no review is required (`reviewDecision` null). */
    private fun serve(
        pull: String = pull(),
        runs: List<String> = emptyList(),
        statuses: String = "[]",
        detail: String = cleanDetail(),
        reviewDecision: String? = null,
    ) {
        routes["/repos/acme/widgets/pulls"] = { reply(it, 200, pull) }
        routes["/repos/acme/widgets/pulls/7"] = { reply(it, 200, detail) }
        routes["/graphql"] = { reply(it, 200, graphql(reviewDecision)) }
        routes["/repos/acme/widgets/commits/$sha/check-runs"] = { reply(it, 200, """{"total_count":${runs.size},"check_runs":[${runs.joinToString(",")}]}""") }
        routes["/repos/acme/widgets/commits/$sha/status"] = { reply(it, 200, """{"state":"success","statuses":$statuses}""") }
    }

    private fun check() = capability().check("ci", repo, runContext)

    private fun pendingReason(outcome: CapabilityOutcome) = (outcome as CapabilityOutcome.ExternalPending).reason
    private fun refusedCode(outcome: CapabilityOutcome) = (outcome as CapabilityOutcome.CodeRefused).code

    @Test
    fun `remote facts resolve repository and branch without trusting cached head`() {
        val proxy = io.mockk.mockk<io.whozoss.factory.proxy.AgentOsProxyClient>()
        val context = PullRequestChecksContext("ns", "root", "alice", "org", "ws")
        val properties = props()
        val remote = PullRequestChecksCapability(properties, GitHubChecksClient(properties), resolver, proxy)
        io.mockk.every { proxy.fetchWorkspaceChanges("root", "alice") } returns mapOf(
            "equipped" to true, "status" to "READY", "branch" to "feat/ci", "git" to mapOf("headSha" to "f".repeat(40)))
        serve(runs = listOf(run(1, "a", "completed", "success")))
        listOf("https://github.com/acme/widgets.git", "git@github.com:acme/widgets.git").forEach { url ->
            io.mockk.every { proxy.fetchNamespaceGit("ns", "alice") } returns mapOf("repositoryUrl" to url)
            val outcome = remote.check("ci", repo, context) as CapabilityOutcome.CiChecksCompleted
            assertThat(outcome.passed).isTrue()
            assertThat(outcome.headSha).isEqualTo(sha)
        }
        serve(pull = pull(state = "closed", mergedAt = "2026-11-27T21:00:00Z"))
        assertThat((remote.check("ci", repo, context) as CapabilityOutcome.CiChecksCompleted).passed).isTrue()
        io.mockk.every { proxy.fetchWorkspaceChanges("root", "alice") } returns mapOf("equipped" to true, "status" to "READY", "error" to "inspection failed")
        assertThat(pendingReason(remote.check("ci", repo, context))).isEqualTo("CI_AGENTOS_TRANSIENT")
        io.mockk.every { proxy.fetchWorkspaceChanges("root", "alice") } returns mapOf("equipped" to true, "status" to "READY")
        assertThat(refusedCode(remote.check("ci", repo, context))).isEqualTo("CI_BRANCH_UNRESOLVED")
        io.mockk.every { proxy.fetchNamespaceGit("ns", "alice") } throws IllegalStateException("unavailable")
        assertThat(pendingReason(remote.check("ci", repo, context))).isEqualTo("CI_AGENTOS_TRANSIENT")
    }

    @Test fun `remote check uses current PR head and local git takes precedence`() {
        val proxy = io.mockk.mockk<io.whozoss.factory.proxy.AgentOsProxyClient>()
        val context = PullRequestChecksContext("ns", "root", "alice", "org", "ws")
        val remoteProps = props()
        val remote = PullRequestChecksCapability(remoteProps, GitHubChecksClient(remoteProps), resolver, proxy)
        io.mockk.every { proxy.fetchNamespaceGit("ns", "alice") } returns mapOf("repositoryUrl" to "https://github.com/acme/widgets.git")
        io.mockk.every { proxy.fetchWorkspaceChanges("root", "alice") } returns mapOf("equipped" to true, "status" to "READY", "branch" to "feat/ci", "git" to mapOf("headSha" to "f".repeat(40)))
        serve(runs = listOf(run(1, "a", "completed", "success")))
        assertThat((remote.check("ci", repo, context) as CapabilityOutcome.CiChecksCompleted).headSha).isEqualTo(sha)
        assertThat(requests.map { it.first }).contains("/repos/acme/widgets/commits/$sha/check-runs")
        io.mockk.clearMocks(proxy, answers = false)
        git()
        assertThat((remote.check("ci", repo, context) as CapabilityOutcome.CiChecksCompleted).passed).isTrue()
        io.mockk.verify(exactly = 0) { proxy.fetchNamespaceGit(any(), any()) }
        io.mockk.verify(exactly = 0) { proxy.fetchWorkspaceChanges(any(), any()) }
    }

    @Test fun `remote repository outside allow list is refused before GitHub`() {
        val proxy = io.mockk.mockk<io.whozoss.factory.proxy.AgentOsProxyClient>()
        io.mockk.every { proxy.fetchNamespaceGit("ns", "alice") } returns mapOf("repositoryUrl" to "git@github.com:other/repo.git")
        val restrictedProps = props(allowedRepositories = listOf("acme/widgets"))
        val outcome = PullRequestChecksCapability(restrictedProps, GitHubChecksClient(restrictedProps), resolver, proxy).check("ci", repo, PullRequestChecksContext("ns", "root", "alice", "org", "ws"))
        assertThat(refusedCode(outcome)).isEqualTo("CI_REPOSITORY_NOT_ALLOWED")
        assertThat(requests).isEmpty()
    }

    @Test
    fun `all checks green passes and binds the verdict to the PR head`() {
        git(); serve(runs = listOf(run(1, "validate-ts", "completed", "success"), run(2, "validate-jvm", "completed", "skipped"), run(3, "merge-gate", "completed", "neutral")))
        val outcome = check() as CapabilityOutcome.CiChecksCompleted
        assertThat(outcome.passed).isTrue()
        assertThat(outcome.prNumber).isEqualTo(7)
        assertThat(outcome.headSha).isEqualTo(sha)
        assertThat(outcome.checks).hasSize(3)
        assertThat(outcome.failedChecks).isEmpty()
    }

    @Test
    fun `a running check or no check at all is pending`() {
        git(); serve(runs = listOf(run(1, "validate-ts", "completed", "success"), run(2, "validate-jvm", "in_progress", null)))
        assertThat(pendingReason(check())).isEqualTo("CI_CHECKS_PENDING")
        serve(runs = emptyList())
        assertThat(pendingReason(check())).isEqualTo("CI_CHECKS_PENDING")
    }

    @Test
    fun `a pending commit status is pending`() {
        git(); serve(runs = listOf(run(1, "a", "completed", "success")), statuses = """[{"context":"legacy","state":"pending","target_url":"","description":""}]""")
        assertThat(pendingReason(check())).isEqualTo("CI_CHECKS_PENDING")
    }

    @Test
    fun `a local head that differs from the PR head is pending and never a stale green`() {
        git(head = "f".repeat(40)); serve(runs = listOf(run(1, "a", "completed", "success")))
        assertThat(pendingReason(check())).isEqualTo("CI_HEAD_NOT_PUSHED")
    }

    @Test
    fun `a failure returns the failed checks with a truncated redacted log tail`() {
        git()
        val log = "header-dropped\n" + "x".repeat(40_000) + "\nGITHUB_TOKEN=ghs_supersecret\nAuthorization: Bearer abc123\nFAILED SomeTest"
        routes["/repos/acme/widgets/actions/jobs/2/logs"] = { reply(it, 200, log) }
        serve(runs = listOf(run(1, "validate-ts", "completed", "success"), run(2, "validate-jvm", "completed", "failure"), run(3, "external", "completed", "timed_out", app = "circleci")))
        val outcome = check() as CapabilityOutcome.CiChecksCompleted
        assertThat(outcome.passed).isFalse()
        assertThat(outcome.failedChecks.map { it["name"] }).containsExactly("validate-jvm", "external")
        val withLog = outcome.failedChecks.first()
        assertThat(withLog["logTruncated"]).isEqualTo(true)
        val excerpt = withLog["logExcerpt"] as String
        assertThat(excerpt).contains("FAILED SomeTest").doesNotContain("header-dropped", "ghs_supersecret", "abc123")
        assertThat(excerpt.length).isLessThanOrEqualTo(16_384 + 64)
        // A non GitHub Actions failure keeps its summary but never triggers a log download.
        assertThat(outcome.failedChecks.last()).doesNotContainKey("logExcerpt")
    }

    @Test
    fun `a cancelled or stale check is not a verdict and keeps polling`() {
        git(); serve(runs = listOf(run(1, "validate-ts", "completed", "success"), run(2, "validate-jvm", "completed", "cancelled")))
        assertThat(pendingReason(check())).isEqualTo("CI_CHECKS_NOT_CONCLUSIVE")
        serve(runs = listOf(run(1, "validate-ts", "completed", "stale")))
        assertThat(pendingReason(check())).isEqualTo("CI_CHECKS_NOT_CONCLUSIVE")
        serve(runs = listOf(run(1, "validate-ts", "completed", "action_required")))
        assertThat(pendingReason(check())).isEqualTo("CI_CHECKS_NOT_CONCLUSIVE")
    }

    @Test
    fun `a cancelled run followed by a successful rerun of the same name passes`() {
        git()
        val cancelled = run(1, "validate-jvm", "completed", "cancelled").replace("\"name\"", "\"started_at\":\"2026-01-01T10:00:00Z\",\"name\"")
        val rerun = run(2, "validate-jvm", "completed", "success").replace("\"name\"", "\"started_at\":\"2026-01-01T10:05:00Z\",\"name\"")
        serve(runs = listOf(cancelled, rerun))
        val outcome = check() as CapabilityOutcome.CiChecksCompleted
        assertThat(outcome.passed).isTrue()
        assertThat(outcome.checks).hasSize(1)
    }

    @Test
    fun `a failing status deep in the status list is a red verdict`() {
        git()
        val statuses = (1..60).joinToString(",", "[", "]") { i ->
            val state = if (i == 40) "failure" else "success"
            """{"context":"ctx-$i","state":"$state","target_url":"","description":""}"""
        }
        serve(runs = listOf(run(1, "a", "completed", "success")), statuses = statuses)
        val outcome = check() as CapabilityOutcome.CiChecksCompleted
        assertThat(outcome.passed).isFalse()
        assertThat(outcome.failedChecks.single()["name"]).isEqualTo("ctx-40")
    }

    @Test
    fun `a rate limited GitHub is pending with the requested delay`() {
        git()
        val reset = System.currentTimeMillis() / 1000 + 120
        routes["/repos/acme/widgets/pulls"] = {
            reply(it, 403, """{"message":"API rate limit exceeded"}""", mapOf("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to reset.toString()))
        }
        val outcome = check() as CapabilityOutcome.ExternalPending
        assertThat(outcome.reason).startsWith("CI_GITHUB_TRANSIENT")
        assertThat(outcome.retryAfterSeconds).isBetween(100, 125)

        routes["/repos/acme/widgets/pulls"] = { reply(it, 403, """{"message":"You have exceeded a secondary rate limit."}""") }
        assertThat(pendingReason(check())).startsWith("CI_GITHUB_TRANSIENT")

        routes["/repos/acme/widgets/pulls"] = { reply(it, 403, """{"message":"Forbidden"}""") }
        assertThat(refusedCode(check())).isEqualTo("CI_GITHUB_REFUSED")
    }

    @Test
    fun `a repository outside the allow list is refused before any call`() {
        git(origin = "https://github.com/evil/other.git"); serve()
        val restricted = PullRequestChecksCapability(
            props(allowedRepositories = listOf("Acme/Widgets")),
            GitHubChecksClient(props()),
            resolver,
        )
        assertThat(refusedCode(restricted.check("ci", repo, runContext))).isEqualTo("CI_REPOSITORY_NOT_ALLOWED")
        assertThat(requests).isEmpty()

        git(); serve(runs = listOf(run(1, "a", "completed", "success")))
        assertThat((restricted.check("ci", repo, runContext) as CapabilityOutcome.CiChecksCompleted).passed).isTrue()
    }

    @Test
    fun `a log cut in the middle of a secret keeps neither the partial secret nor more than the excerpt size`() {
        git()
        val excerptBytes = 16_384
        val secretLine = "GITHUB_TOKEN=ghp_" + "a".repeat(36) + "\n"
        // Only the last 20 bytes of the secret line fit in the excerpt: the cut lands INSIDE the token.
        val kept = 20
        val tailFiller = "y\n".repeat((excerptBytes - kept) / 2)
        val log = "x\n".repeat(2_621_440) + secretLine + tailFiller
        assertThat(log.length).isGreaterThan(5 * 1024 * 1024)
        routes["/repos/acme/widgets/actions/jobs/2/logs"] = { reply(it, 200, log) }
        serve(runs = listOf(run(2, "validate-jvm", "completed", "failure")))

        val outcome = check() as CapabilityOutcome.CiChecksCompleted

        val failed = outcome.failedChecks.single()
        val excerpt = failed["logExcerpt"] as String
        assertThat(failed["logTruncated"]).isEqualTo(true)
        assertThat(excerpt.toByteArray().size).isLessThanOrEqualTo(excerptBytes)
        assertThat(excerpt).startsWith("y\n")
        assertThat(excerpt).doesNotContain("aaaaaaaa", "GITHUB_TOKEN", "ghp_")
    }

    @Test
    fun `a failed commit status is a failure`() {
        git(); serve(runs = listOf(run(1, "a", "completed", "success")), statuses = """[{"context":"legacy","state":"failure","target_url":"https://legacy","description":"broke"}]""")
        val outcome = check() as CapabilityOutcome.CiChecksCompleted
        assertThat(outcome.passed).isFalse()
        assertThat(outcome.failedChecks.single()["name"]).isEqualTo("legacy")
    }

    @Test
    fun `a draft pull request is refused because its CI is skipped`() {
        git(); serve(pull = pull(draft = true))
        assertThat(refusedCode(check())).isEqualTo("CI_PR_IS_DRAFT")
    }

    @Test
    fun `no open pull request is refused`() {
        git(); serve(pull = "[]")
        assertThat(refusedCode(check())).isEqualTo("CI_PR_NOT_FOUND")
    }

    @Test
    fun `a closed unmerged pull request is refused`() {
        git(); serve(pull = pull(state = "closed", mergedAt = null))
        assertThat(refusedCode(check())).isEqualTo("CI_PR_NOT_FOUND")
    }

    @Test
    fun `an already merged pull request on the local head passes immediately for auto-merge`() {
        git(); serve(pull = pull(state = "closed", mergedAt = "2026-11-27T21:00:00Z"))
        val outcome = check() as CapabilityOutcome.CiChecksCompleted
        assertThat(outcome.passed).isTrue()
        assertThat(outcome.prNumber).isEqualTo(7)
        assertThat(outcome.headSha).isEqualTo(sha)
        assertThat(outcome.failedChecks).isEmpty()
    }

    @Test
    fun `a workstream without a key is refused before any git read or GitHub call`() {
        git(); serve()
        resolution = GitHubCredentialResolution.Missing("ws")

        val outcome = capability().check("ci", repo, runContext) as CapabilityOutcome.CodeRefused

        assertThat(outcome.code).isEqualTo("CI_GITHUB_KEY_MISSING")
        assertThat(outcome.message).contains("workstream 'ws'", "Admin page")
        assertThat(requests).isEmpty()
    }

    @Test
    fun `a check without run identity or with no context is refused as having no key and resolves nothing`() {
        git(); serve()

        assertThat(refusedCode(capability().check("ci", repo))).isEqualTo("CI_GITHUB_KEY_MISSING")
        assertThat(refusedCode(capability().check("ci", repo, PullRequestChecksContext("ns", "root", "alice")))).isEqualTo("CI_GITHUB_KEY_MISSING")
        assertThat(resolved).isEmpty()
        assertThat(requests).isEmpty()
    }

    @Test
    fun `a key whose token cannot be decrypted is refused with its name and never replaced`() {
        git(); serve()
        resolution = GitHubCredentialResolution.Unreadable("key-1", "Whoz CI")

        val outcome = capability().check("ci", repo, runContext) as CapabilityOutcome.CodeRefused

        assertThat(outcome.code).isEqualTo("CI_GITHUB_KEY_UNREADABLE")
        assertThat(outcome.message).contains("'Whoz CI'", "cannot be decrypted")
        assertThat(requests).isEmpty()
    }

    @Test
    fun `the credential is resolved for the organization and the workstream of the run at every poll`() {
        git(); serve(runs = listOf(run(1, "a", "completed", "success")))
        val capability = capability()

        capability.check("ci", repo, runContext)
        resolution = GitHubCredentialResolution.Resolved(GitHubCredential("key-1", "Whoz CI", "rotated-token"))
        capability.check("ci", repo, runContext)

        assertThat(resolved).containsExactly("org" to "ws", "org" to "ws")
        assertThat(requests.map { it.second }.distinct()).containsExactly("Bearer secret-token", "Bearer rotated-token")
    }

    @Test
    fun `an authentication error is refused naming the key and not retried as pending`() {
        git(); routes["/repos/acme/widgets/pulls"] = { reply(it, 401, """{"message":"Bad credentials"}""") }

        val outcome = check() as CapabilityOutcome.CodeRefused

        assertThat(outcome.code).isEqualTo("CI_GITHUB_REFUSED")
        assertThat(outcome.message).contains("GitHub key 'Whoz CI'", "HTTP 401").doesNotContain("secret-token")
        assertThat(requests.map { it.second }.distinct()).containsExactly("Bearer secret-token")
    }

    @Test
    fun `server errors and rate limiting are treated as pending`() {
        git()
        routes["/repos/acme/widgets/pulls"] = { reply(it, 503, "{}") }
        assertThat(pendingReason(check())).startsWith("CI_GITHUB_TRANSIENT")
        routes["/repos/acme/widgets/pulls"] = { reply(it, 429, "{}") }
        assertThat(pendingReason(check())).startsWith("CI_GITHUB_TRANSIENT")
    }

    @Test
    fun `an unreachable GitHub is treated as pending`() {
        git(); serve()
        server.stop(0)
        assertThat(pendingReason(check())).startsWith("CI_GITHUB_TRANSIENT")
    }

    @Test
    fun `the repository comes from an ssh origin and falls back to the property`() {
        git(origin = "git@github.com:acme/widgets.git"); serve(runs = listOf(run(1, "a", "completed", "success")))
        assertThat((check() as CapabilityOutcome.CiChecksCompleted).passed).isTrue()

        git(origin = null); serve(runs = listOf(run(1, "a", "completed", "success")))
        assertThat(refusedCode(capability().check("ci", repo, runContext))).isEqualTo("CI_REPOSITORY_UNRESOLVED")
        assertThat((capability(repository = "acme/widgets").check("ci", repo, runContext) as CapabilityOutcome.CiChecksCompleted).passed).isTrue()
    }

    @Test
    fun `a detached head has no branch to look up`() {
        git(branch = null); serve()
        assertThat(refusedCode(check())).isEqualTo("CI_BRANCH_UNRESOLVED")
    }

    @Test
    fun `the token is only sent as a bearer credential to the API`() {
        git(); serve(runs = listOf(run(1, "a", "completed", "success")))
        check()
        assertThat(requests).isNotEmpty()
        assertThat(requests.map { it.second }.distinct()).containsExactly("Bearer secret-token")
    }

    private val green = listOf(run(1, "validate-jvm", "completed", "success"))
    private val red = listOf(run(2, "validate-jvm", "completed", "failure"))

    @Test
    fun `a confirmed conflict with green checks fails with the references to merge the base branch`() {
        git(); serve(runs = green, detail = detail("false", "dirty"))

        val outcome = check() as CapabilityOutcome.CiChecksCompleted

        assertThat(outcome.passed).isFalse()
        assertThat(outcome.failedChecks).isEmpty()
        assertThat(outcome.conflict).isEqualTo(
            mapOf(
                "repository" to "acme/widgets", "prNumber" to 7, "prUrl" to "https://github.com/acme/widgets/pull/7",
                "baseRef" to "main", "baseSha" to baseSha, "headRef" to "feat/ci", "headSha" to sha, "mergeableState" to "dirty",
            ),
        )
        assertThat(outcome.pullRequestState).containsEntry("mergeable", false).containsEntry("mergeableState", "dirty")
    }

    @Test
    fun `a confirmed conflict fails even when no check was reported or checks are still running`() {
        git(); serve(runs = emptyList(), detail = detail("false", "dirty"))
        val none = check() as CapabilityOutcome.CiChecksCompleted
        assertThat(none.passed).isFalse()
        assertThat(none.conflict).isNotNull()
        assertThat(none.failedChecks).isEmpty()

        serve(runs = listOf(run(1, "a", "in_progress", null), run(2, "b", "completed", "failure")), detail = detail("false", "dirty"))
        val running = check() as CapabilityOutcome.CiChecksCompleted
        assertThat(running.passed).isFalse()
        assertThat(running.conflict).isNotNull()
        // Checks are not settled: no failed check is claimed and no log is downloaded.
        assertThat(running.failedChecks).isEmpty()
        assertThat(running.checks).hasSize(2)
    }

    @Test
    fun `a conflict together with a red CI reports both reasons`() {
        git(); serve(runs = red, detail = detail("false", "dirty"))

        val outcome = check() as CapabilityOutcome.CiChecksCompleted

        assertThat(outcome.passed).isFalse()
        assertThat(outcome.conflict).isNotNull()
        assertThat(outcome.failedChecks.map { it["name"] }).containsExactly("validate-jvm")
    }

    @Test
    fun `an unknown mergeability keeps polling then passes once GitHub answers`() {
        git()
        serve(runs = green, detail = detail("null", "unknown"))
        val computing = check() as CapabilityOutcome.ExternalPending
        assertThat(computing.reason).isEqualTo("PR_MERGEABILITY_UNKNOWN")
        assertThat(computing.category).isEqualTo("github_computing")

        serve(runs = green, detail = detail("true", "clean"))
        assertThat((check() as CapabilityOutcome.CiChecksCompleted).passed).isTrue()
    }

    @Test
    fun `an unknown mergeability never masks running or red checks`() {
        git()
        serve(runs = listOf(run(1, "a", "in_progress", null)), detail = detail("null", "unknown"))
        assertThat(pendingReason(check())).isEqualTo("CI_CHECKS_PENDING")
        serve(runs = red, detail = detail("null", "unknown"))
        val failed = check() as CapabilityOutcome.CiChecksCompleted
        assertThat(failed.passed).isFalse()
        assertThat(failed.conflict).isNull()
    }

    @Test
    fun `a required review is awaited until approved`() {
        git()
        serve(runs = green, reviewDecision = "REVIEW_REQUIRED")
        val waiting = check() as CapabilityOutcome.ExternalPending
        assertThat(waiting.reason).isEqualTo("PR_APPROVAL_REQUIRED")
        assertThat(waiting.category).isEqualTo("approval_required")
        assertThat(waiting.facts).containsEntry("reviewDecision", "REVIEW_REQUIRED").containsEntry("mergeableState", "clean")

        serve(runs = green, reviewDecision = "APPROVED")
        val approved = check() as CapabilityOutcome.CiChecksCompleted
        assertThat(approved.passed).isTrue()
        assertThat(approved.pullRequestState).containsEntry("reviewDecision", "APPROVED")
    }

    @Test
    fun `no review decision means no approval is imposed`() {
        git(); serve(runs = green, reviewDecision = null)
        assertThat((check() as CapabilityOutcome.CiChecksCompleted).passed).isTrue()
    }

    @Test
    fun `requested changes keep the step waiting for an approval`() {
        git(); serve(runs = green, reviewDecision = "CHANGES_REQUESTED")
        val waiting = check() as CapabilityOutcome.ExternalPending
        assertThat(waiting.reason).isEqualTo("PR_CHANGES_REQUESTED")
        assertThat(waiting.category).isEqualTo("approval_required")
    }

    @Test
    fun `a blocked or behind state with mergeable true is neither a conflict nor a wait`() {
        git()
        listOf("blocked", "behind", "unstable", "has_hooks").forEach { state ->
            serve(runs = green, detail = detail("true", state), reviewDecision = "APPROVED")
            val outcome = check() as CapabilityOutcome.CiChecksCompleted
            assertThat(outcome.passed).isTrue()
            assertThat(outcome.conflict).isNull()
            assertThat(outcome.pullRequestState).containsEntry("mergeableState", state)
        }
    }

    @Test
    fun `a blocked state alone is never a conflict even with red checks`() {
        git(); serve(runs = red, detail = detail("true", "blocked"))
        val outcome = check() as CapabilityOutcome.CiChecksCompleted
        assertThat(outcome.passed).isFalse()
        assertThat(outcome.conflict).isNull()
    }

    @Test
    fun `a pending review never masks a red CI nor a conflict`() {
        git()
        serve(runs = red, reviewDecision = "REVIEW_REQUIRED")
        val failed = check() as CapabilityOutcome.CiChecksCompleted
        assertThat(failed.passed).isFalse()
        assertThat(failed.failedChecks).hasSize(1)
        serve(runs = green, detail = detail("false", "dirty"), reviewDecision = "REVIEW_REQUIRED")
        assertThat((check() as CapabilityOutcome.CiChecksCompleted).conflict).isNotNull()
        // The review is only read when it can decide.
        requests.clear()
        serve(runs = red, reviewDecision = "REVIEW_REQUIRED")
        check()
        assertThat(requests.map { it.first }).doesNotContain("/graphql")
    }

    @Test
    fun `running checks wait with the ci_running category`() {
        git(); serve(runs = listOf(run(1, "a", "in_progress", null)))
        val outcome = check() as CapabilityOutcome.ExternalPending
        assertThat(outcome.reason).isEqualTo("CI_CHECKS_PENDING")
        assertThat(outcome.category).isEqualTo("ci_running")
    }

    @Test
    fun `a pull request head that moved between the list and the detail read is pending`() {
        git(); serve(runs = green, detail = detail(headSha = "e".repeat(40)))
        val outcome = check() as CapabilityOutcome.ExternalPending
        assertThat(outcome.reason).isEqualTo("PR_HEAD_CHANGED")
        assertThat(outcome.category).isEqualTo("github_computing")
    }

    @Test
    fun `GitHub failures while reading the state or the review stay transient or refused`() {
        git(); serve(runs = green)
        routes["/repos/acme/widgets/pulls/7"] = { reply(it, 503, "{}") }
        val transient = check() as CapabilityOutcome.ExternalPending
        assertThat(transient.reason).startsWith("CI_GITHUB_TRANSIENT")
        assertThat(transient.category).isEqualTo("github_unavailable")
        routes["/repos/acme/widgets/pulls/7"] = { reply(it, 404, "{}") }
        assertThat(refusedCode(check())).isEqualTo("CI_GITHUB_REFUSED")

        serve(runs = green)
        routes["/graphql"] = { reply(it, 200, """{"errors":[{"type":"FORBIDDEN"}]}""") }
        assertThat(refusedCode(check())).isEqualTo("CI_GITHUB_REFUSED")
        routes["/graphql"] = { reply(it, 502, "{}") }
        assertThat(pendingReason(check())).startsWith("CI_GITHUB_TRANSIENT")
        routes["/graphql"] = { reply(it, 200, """{"errors":[{"type":"INTERNAL"}]}""") }
        assertThat(pendingReason(check())).startsWith("CI_GITHUB_TRANSIENT")
    }

    @Test
    fun `the pull request state is re-read at every poll`() {
        git(); serve(runs = green, detail = detail("false", "dirty"))
        assertThat((check() as CapabilityOutcome.CiChecksCompleted).conflict).isNotNull()
        serve(runs = green, detail = detail("true", "clean"))
        assertThat((check() as CapabilityOutcome.CiChecksCompleted).passed).isTrue()
        assertThat(requests.count { it.first == "/repos/acme/widgets/pulls/7" }).isEqualTo(2)
    }
}
