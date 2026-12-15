package io.whozoss.factory.ci

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** The GitHub client against local servers: token confinement, rate limits, bounded log download. */
class GitHubChecksClientTest {

    private class Recorded(val path: String, val authorization: String?)

    private lateinit var api: HttpServer
    private lateinit var other: HttpServer
    private val apiRoutes = HashMap<String, (HttpExchange) -> Unit>()
    private val otherRoutes = HashMap<String, (HttpExchange) -> Unit>()
    private val apiRequests = mutableListOf<Recorded>()
    private val otherRequests = mutableListOf<Recorded>()

    private fun start(routes: Map<String, (HttpExchange) -> Unit>, log: MutableList<Recorded>): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            log += Recorded(exchange.requestURI.path, exchange.requestHeaders.getFirst("Authorization"))
            val handler = routes[exchange.requestURI.path]
            if (handler == null) reply(exchange, 404, "{}") else handler(exchange)
        }
        server.start()
        return server
    }

    @BeforeEach
    fun startServers() {
        api = start(apiRoutes, apiRequests)
        other = start(otherRoutes, otherRequests)
    }

    @AfterEach
    fun stopServers() {
        api.stop(0)
        other.stop(0)
    }

    private fun reply(exchange: HttpExchange, status: Int, body: String, headers: Map<String, String> = emptyMap()) {
        val bytes = body.toByteArray()
        headers.forEach { (k, v) -> exchange.responseHeaders.add(k, v) }
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) } else exchange.close()
    }

    private val token = "secret-token"

    private fun client(maxLogDownloadBytes: Long = 20L * 1024 * 1024) = GitHubChecksClient(
        GitHubChecksProperties(
            apiBaseUrl = "http://127.0.0.1:${api.address.port}",
            requestTimeoutMs = 5_000, maxLogDownloadBytes = maxLogDownloadBytes,
        ),
    )

    private fun checkRunsRoute(link: String?) {
        apiRoutes["/repos/acme/widgets/commits/abc/check-runs"] = {
            reply(it, 200, """{"check_runs":[{"name":"a"}]}""", if (link == null) emptyMap() else mapOf("Link" to "<$link>; rel=\"next\""))
        }
    }

    @Test
    fun `a Link header pointing to another port is not followed and never receives the token`() {
        checkRunsRoute("http://127.0.0.1:${other.address.port}/steal?token=1")
        otherRoutes["/steal"] = { reply(it, 200, """{"check_runs":[]}""") }

        val result = client().checkRuns(token, "acme", "widgets", "abc")

        assertThat(result).isInstanceOf(GitHubResult.Refused::class.java)
        assertThat((result as GitHubResult.Refused).message).doesNotContain("token").doesNotContain("steal")
        assertThat(otherRequests).isEmpty()
    }

    @Test
    fun `a Link header pointing to another host is not followed`() {
        checkRunsRoute("https://evil.example.com/repos/acme/widgets/commits/abc/check-runs?page=2")

        val result = client().checkRuns(token, "acme", "widgets", "abc")

        assertThat(result).isInstanceOf(GitHubResult.Refused::class.java)
    }

    @Test
    fun `a same origin Link header is followed with the token`() {
        var calls = 0
        apiRoutes["/repos/acme/widgets/commits/abc/check-runs"] = {
            calls++
            val next = "http://127.0.0.1:${api.address.port}/repos/acme/widgets/commits/abc/check-runs?page=2"
            if (it.requestURI.query?.contains("page=2") == true) reply(it, 200, """{"check_runs":[{"name":"b"}]}""")
            else reply(it, 200, """{"check_runs":[{"name":"a"}]}""", mapOf("Link" to "<$next>; rel=\"next\""))
        }

        val result = client().checkRuns(token, "acme", "widgets", "abc") as GitHubResult.Ok

        assertThat(result.value.map { it.path("name").asText() }).containsExactly("a", "b")
        assertThat(calls).isEqualTo(2)
        assertThat(apiRequests.map { it.authorization }.distinct()).containsExactly("Bearer secret-token")
    }

    @Test
    fun `the log redirect target never receives the token`() {
        apiRoutes["/repos/acme/widgets/actions/jobs/9/logs"] = {
            reply(it, 302, "", mapOf("Location" to "http://127.0.0.1:${other.address.port}/archive/9"))
        }
        otherRoutes["/archive/9"] = { reply(it, 200, "line one\nline two\n") }

        val result = client().jobLogTail(token, "acme", "widgets", 9, 1024) as GitHubResult.Ok

        assertThat(result.value.text).isEqualTo("line one\nline two\n")
        assertThat(otherRequests).hasSize(1)
        assertThat(otherRequests.single().authorization).isNull()
    }

    @Test
    fun `a 5 MiB log is bounded, cut at a line boundary and leaves no partial secret`() {
        val max = 16_384
        val secretLine = "GITHUB_TOKEN=supersecretvalue\n"
        // The cut falls inside the secret line: only its last 11 bytes (`ecretvalue` + newline) survive the ring.
        val keptOfSecret = 11
        val tailFiller = "y\n".repeat((max - keptOfSecret) / 2) + "y"
        val log = "x\n".repeat(2_621_440) + secretLine + tailFiller
        apiRoutes["/repos/acme/widgets/actions/jobs/7/logs"] = { reply(it, 200, log) }

        val tail = (client().jobLogTail(token, "acme", "widgets", 7, max) as GitHubResult.Ok).value

        assertThat(tail.truncated).isTrue()
        assertThat(tail.text.toByteArray().size).isLessThanOrEqualTo(max)
        assertThat(tail.text).doesNotContain("ecretvalue").doesNotContain("GITHUB_TOKEN")
        assertThat(tail.text).startsWith("y\n")
    }

    @Test
    fun `the download stops after the configured cap`() {
        apiRoutes["/repos/acme/widgets/actions/jobs/8/logs"] = { reply(it, 200, "z\n".repeat(100_000)) }

        val tail = (client(maxLogDownloadBytes = 50_000).jobLogTail(token, "acme", "widgets", 8, 1024) as GitHubResult.Ok).value

        assertThat(tail.truncated).isTrue()
        assertThat(tail.text.toByteArray().size).isLessThanOrEqualTo(1024)
    }

    @Test
    fun `a rate limited 403 is transient with the delay GitHub asked for`() {
        val reset = System.currentTimeMillis() / 1000 + 120
        apiRoutes["/repos/acme/widgets/pulls"] = {
            reply(it, 403, """{"message":"API rate limit exceeded"}""", mapOf("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to reset.toString()))
        }

        val result = client().findOpenPullRequest(token, "acme", "widgets", "feat") as GitHubResult.Transient

        assertThat(result.retryAfterSeconds).isBetween(100, 125)
    }

    @Test
    fun `a secondary rate limit 403 is transient and a plain 403 is refused`() {
        apiRoutes["/repos/acme/widgets/pulls"] = { reply(it, 403, """{"message":"You have exceeded a secondary rate limit."}""") }
        assertThat(client().findOpenPullRequest(token, "acme", "widgets", "feat")).isInstanceOf(GitHubResult.Transient::class.java)

        apiRoutes["/repos/acme/widgets/pulls"] = { reply(it, 403, """{"message":"Resource not accessible by integration"}""") }
        assertThat(client().findOpenPullRequest(token, "acme", "widgets", "feat")).isInstanceOf(GitHubResult.Refused::class.java)
    }

    @Test
    fun `Retry-After on a 429 is honoured`() {
        apiRoutes["/repos/acme/widgets/pulls"] = { reply(it, 429, "{}", mapOf("Retry-After" to "90")) }

        val result = client().findOpenPullRequest(token, "acme", "widgets", "feat") as GitHubResult.Transient

        assertThat(result.retryAfterSeconds).isEqualTo(90)
    }

    @Test
    fun `the properties print no credential and keep no token source`() {
        val properties = GitHubChecksProperties(apiBaseUrl = "https://api.github.com")

        assertThat(properties.toString()).doesNotContain("token").contains("apiBaseUrl=https://api.github.com")
    }

    @Test
    fun `the credential prints its key name and never its token`() {
        val credential = GitHubCredential("key-1", "Whoz", "ghs_veryverysecret")

        assertThat(credential.toString()).doesNotContain("ghs_veryverysecret").contains("Whoz", "<redacted>")
    }

    @Test
    fun `the masked hint never reveals a whole token`() {
        assertThat(GitHubChecksProperties.maskedHint("ghp_abcdefghijklmnopqrstuvwxyz0123456789")).isEqualTo("ghp_…6789")
        assertThat(GitHubChecksProperties.maskedHint("short")).isEqualTo("****")
        assertThat(GitHubChecksProperties.maskedHint("12345678")).isEqualTo("****")
        assertThat(GitHubChecksProperties.maskedHint("")).isEqualTo("****")
    }

    @Test
    fun `each call sends the token it is given and no other`() {
        apiRoutes["/repos/acme/widgets/pulls"] = { reply(it, 200, "[]") }

        client().findOpenPullRequest("tok-a", "acme", "widgets", "feat")
        client().findOpenPullRequest("tok-b", "acme", "widgets", "feat")

        assertThat(apiRequests.map { it.authorization }).containsExactly("Bearer tok-a", "Bearer tok-b")
    }

    @Test
    fun `verifyToken reports the login and scopes of a token GitHub accepts`() {
        apiRoutes["/user"] = { reply(it, 200, """{"login":"octocat"}""", mapOf("X-OAuth-Scopes" to "repo, read:org")) }

        val result = client().verifyToken("ghp_candidate") as GitHubTokenVerification.Connected

        assertThat(result.login).isEqualTo("octocat")
        assertThat(result.scopes).isEqualTo("repo, read:org")
        assertThat(apiRequests.map { it.authorization }).containsExactly("Bearer ghp_candidate")
    }

    @Test
    fun `verifyToken says invalid on 401 and on a plain 403 that rate_limit also refuses`() {
        apiRoutes["/user"] = { reply(it, 401, """{"message":"Bad credentials"}""") }
        val unauthorized = client().verifyToken("bad") as GitHubTokenVerification.Invalid
        assertThat(unauthorized.message).isEqualTo("GitHub rejected this token (HTTP 401).")

        apiRoutes["/user"] = { reply(it, 403, """{"message":"Forbidden"}""") }
        apiRoutes["/rate_limit"] = { reply(it, 403, """{"message":"Forbidden"}""") }
        val forbidden = client().verifyToken("bad") as GitHubTokenVerification.Invalid
        assertThat(forbidden.message).isEqualTo("GitHub rejected this token (HTTP 403).")
    }

    @Test
    fun `verifyToken accepts an installation token that cannot read the user but can read rate_limit`() {
        apiRoutes["/user"] = { reply(it, 403, """{"message":"Resource not accessible by integration"}""") }
        apiRoutes["/rate_limit"] = { reply(it, 200, """{"resources":{}}""") }

        val result = client().verifyToken("ghs_installation") as GitHubTokenVerification.Connected

        assertThat(result.login).isNull()
    }

    @Test
    fun `verifyToken says unreachable on a server error, a rate limit and a network failure`() {
        apiRoutes["/user"] = { reply(it, 503, "{}") }
        assertThat(client().verifyToken("t")).isInstanceOf(GitHubTokenVerification.Unreachable::class.java)

        apiRoutes["/user"] = { reply(it, 403, """{"message":"API rate limit exceeded"}""", mapOf("x-ratelimit-remaining" to "0")) }
        val limited = client().verifyToken("t") as GitHubTokenVerification.Unreachable
        assertThat(limited.message).startsWith("Could not reach GitHub (")

        api.stop(0)
        assertThat(client().verifyToken("t")).isInstanceOf(GitHubTokenVerification.Unreachable::class.java)
    }

    @Test
    fun `verifyToken of a blank token is invalid without any request`() {
        val result = client().verifyToken("   ")

        assertThat(result).isInstanceOf(GitHubTokenVerification.Invalid::class.java)
        assertThat(apiRequests).isEmpty()
    }

    private fun detail(mergeable: String, state: String?) =
        """{"number":7,"mergeable":$mergeable,${state?.let { "\"mergeable_state\":\"$it\"," } ?: ""}"head":{"ref":"feat/x","sha":"aaa"},"base":{"ref":"main","sha":"bbb"}}"""

    @Test
    fun `pullRequestState parses mergeable true false and null with the refs and shas`() {
        apiRoutes["/repos/acme/widgets/pulls/7"] = { reply(it, 200, detail("true", "clean")) }
        val clean = (client().pullRequestState(token, "acme", "widgets", 7) as GitHubResult.Ok).value
        assertThat(clean).isEqualTo(GitHubPullRequestState("feat/x", "aaa", "main", "bbb", true, "clean"))

        apiRoutes["/repos/acme/widgets/pulls/7"] = { reply(it, 200, detail("false", "dirty")) }
        val dirty = (client().pullRequestState(token, "acme", "widgets", 7) as GitHubResult.Ok).value
        assertThat(dirty.mergeable).isFalse()
        assertThat(dirty.mergeableState).isEqualTo("dirty")

        apiRoutes["/repos/acme/widgets/pulls/7"] = { reply(it, 200, detail("null", "unknown")) }
        val computing = (client().pullRequestState(token, "acme", "widgets", 7) as GitHubResult.Ok).value
        assertThat(computing.mergeable).isNull()
        assertThat(computing.mergeableState).isEqualTo("unknown")

        apiRoutes["/repos/acme/widgets/pulls/7"] = { reply(it, 200, detail("null", null)) }
        assertThat((client().pullRequestState(token, "acme", "widgets", 7) as GitHubResult.Ok).value.mergeableState).isEqualTo("unknown")
        assertThat(apiRequests.map { it.authorization }.distinct()).containsExactly("Bearer secret-token")
    }

    @Test
    fun `pullRequestState keeps the HTTP failure classification`() {
        apiRoutes["/repos/acme/widgets/pulls/7"] = { reply(it, 404, "{}") }
        assertThat(client().pullRequestState(token, "acme", "widgets", 7)).isInstanceOf(GitHubResult.Refused::class.java)
        apiRoutes["/repos/acme/widgets/pulls/7"] = { reply(it, 429, "{}", mapOf("Retry-After" to "45")) }
        assertThat((client().pullRequestState(token, "acme", "widgets", 7) as GitHubResult.Transient).retryAfterSeconds).isEqualTo(45)
        apiRoutes["/repos/acme/widgets/pulls/7"] = { reply(it, 200, "not json") }
        assertThat(client().pullRequestState(token, "acme", "widgets", 7)).isInstanceOf(GitHubResult.Transient::class.java)
    }

    private fun decision(value: String) =
        """{"data":{"repository":{"pullRequest":{"reviewDecision":$value}}}}"""

    @Test
    fun `reviewDecision parses every value and null and posts the query to the graphql endpoint only`() {
        var posted: String? = null
        apiRoutes["/graphql"] = { exchange ->
            posted = String(exchange.requestBody.readAllBytes())
            reply(exchange, 200, decision("\"REVIEW_REQUIRED\""))
        }
        assertThat((client().reviewDecision(token, "acme", "widgets", 7) as GitHubResult.Ok).value).isEqualTo("REVIEW_REQUIRED")
        assertThat(posted).contains("reviewDecision", "\"owner\":\"acme\"", "\"repo\":\"widgets\"", "\"number\":7")

        listOf("APPROVED", "CHANGES_REQUESTED").forEach { value ->
            apiRoutes["/graphql"] = { reply(it, 200, decision("\"$value\"")) }
            assertThat((client().reviewDecision(token, "acme", "widgets", 7) as GitHubResult.Ok).value).isEqualTo(value)
        }
        apiRoutes["/graphql"] = { reply(it, 200, decision("null")) }
        assertThat((client().reviewDecision(token, "acme", "widgets", 7) as GitHubResult.Ok).value).isNull()

        assertThat(apiRequests.map { it.path }.distinct()).containsExactly("/graphql")
        assertThat(apiRequests.map { it.authorization }.distinct()).containsExactly("Bearer secret-token")
        assertThat(otherRequests).isEmpty()
    }

    @Test
    fun `a GraphQL error is never read as no review required`() {
        apiRoutes["/graphql"] = { reply(it, 200, """{"data":null,"errors":[{"type":"FORBIDDEN","message":"Resource not accessible"}]}""") }
        assertThat(client().reviewDecision(token, "acme", "widgets", 7)).isInstanceOf(GitHubResult.Refused::class.java)

        apiRoutes["/graphql"] = { reply(it, 200, """{"errors":[{"type":"INSUFFICIENT_SCOPES"}]}""") }
        assertThat(client().reviewDecision(token, "acme", "widgets", 7)).isInstanceOf(GitHubResult.Refused::class.java)

        apiRoutes["/graphql"] = { reply(it, 200, """{"errors":[{"type":"NOT_FOUND"}]}""") }
        assertThat(client().reviewDecision(token, "acme", "widgets", 7)).isInstanceOf(GitHubResult.Refused::class.java)

        apiRoutes["/graphql"] = { reply(it, 200, """{"errors":[{"type":"SOMETHING_ELSE"}]}""") }
        assertThat(client().reviewDecision(token, "acme", "widgets", 7)).isInstanceOf(GitHubResult.Transient::class.java)

        apiRoutes["/graphql"] = { reply(it, 200, "not json") }
        assertThat(client().reviewDecision(token, "acme", "widgets", 7)).isInstanceOf(GitHubResult.Transient::class.java)

        apiRoutes["/graphql"] = { reply(it, 200, """{"data":{"repository":null}}""") }
        assertThat(client().reviewDecision(token, "acme", "widgets", 7)).isInstanceOf(GitHubResult.Transient::class.java)
    }

    @Test
    fun `reviewDecision classifies HTTP failures and rate limits like any GitHub call`() {
        apiRoutes["/graphql"] = { reply(it, 429, "{}", mapOf("Retry-After" to "30")) }
        assertThat((client().reviewDecision(token, "acme", "widgets", 7) as GitHubResult.Transient).retryAfterSeconds).isEqualTo(30)

        val reset = System.currentTimeMillis() / 1000 + 120
        apiRoutes["/graphql"] = {
            reply(it, 403, """{"message":"API rate limit exceeded"}""", mapOf("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to reset.toString()))
        }
        assertThat((client().reviewDecision(token, "acme", "widgets", 7) as GitHubResult.Transient).retryAfterSeconds).isBetween(100, 125)

        apiRoutes["/graphql"] = { reply(it, 502, "{}") }
        assertThat(client().reviewDecision(token, "acme", "widgets", 7)).isInstanceOf(GitHubResult.Transient::class.java)

        apiRoutes["/graphql"] = { reply(it, 401, """{"message":"Bad credentials"}""") }
        assertThat((client().reviewDecision(token, "acme", "widgets", 7) as GitHubResult.Refused).code).isEqualTo(401)
    }

    @Test
    fun `the GraphQL endpoint is derived from the REST base URL`() {
        assertThat(graphqlUri("https://api.github.com").toString()).isEqualTo("https://api.github.com/graphql")
        assertThat(graphqlUri("https://api.github.com/").toString()).isEqualTo("https://api.github.com/graphql")
        assertThat(graphqlUri("https://ghe.example.com/api/v3").toString()).isEqualTo("https://ghe.example.com/api/graphql")
        assertThat(graphqlUri("https://ghe.example.com/api/v3/").toString()).isEqualTo("https://ghe.example.com/api/graphql")
        assertThat(graphqlUri("http://127.0.0.1:8080").toString()).isEqualTo("http://127.0.0.1:8080/graphql")
    }
}
