package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.annotation.EnabledCondition
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.Spec
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.caseFlow.CaseNodeNeo4jRepository
import io.whozoss.agentos.chatbridge.ChatBridgeThreadKey
import io.whozoss.agentos.config.Neo4jSchemaInitializer
import org.neo4j.driver.AuthTokens
import org.neo4j.driver.Driver
import org.neo4j.driver.GraphDatabase
import org.neo4j.driver.Session
import org.neo4j.driver.summary.ProfiledPlan
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.DefaultApplicationArguments
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.data.neo4j.repository.query.Query
import org.springframework.test.context.ActiveProfiles
import org.testcontainers.containers.Neo4jContainer
import org.testcontainers.utility.DockerImageName
import java.util.Random
import java.util.UUID
import kotlin.reflect.KClass

class PerfEnabled : EnabledCondition {
    override fun enabled(kclass: KClass<out Spec>): Boolean = System.getenv("AGENTOS_PERF") == "1"
}

/**
 * LOCAL-ONLY measurement, not a test: the chat bridge lookups `findReplyCandidates`, `findLatestByExternalThreadId` and
 * `findLatestByExternalReplyThreadId` under several index designs, on a seeded database, over three thread-id formats and several
 * adversarial data distributions. It asserts only what holds whatever the design (same ids) and PRINTS the numbers. Skipped unless
 * `AGENTOS_PERF=1`, so `nx run-many test` never runs it. On the embedded harness it wipes the shared database and restores the
 * production schema at the end.
 *
 * ```
 * cd agentos && AGENTOS_PERF=1 ./gradlew :agentos-service:test \
 *   --tests 'io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jCaseReplyCandidatesPerfSpec' --rerun --info
 * ```
 *
 * `AGENTOS_PERF_DESIGNS=PROD,A (` keeps only the designs whose name starts with one of the comma-separated prefixes.
 * The PROD design runs the real Neo4jSchemaInitializer and measures its index; every other design drops that index first.
 *
 * Against a Neo4j 5.26 container instead of the embedded 2026.x harness (needs Docker; the image must be pullable or local):
 * add `AGENTOS_PERF_NEO4J_IMAGE=neo4j:5.26.6-community` to the environment.
 *
 * `--rerun` because the env vars are no Gradle input (a cached "up-to-date" would hide the output); `--info` to show stdout.
 * The table sits between the `==== PERF` markers; the profiled plans of the SLACK_LIKE profile follow it. Rows named "control" or
 * "reference" are not candidates: the control orders by the key (what the constraint on the thread-id format forbids), the reference
 * needs a stored property. Statistics are resampled after each index change so the planner does not plan from a half-seeded database.
 */
@EnabledIf(PerfEnabled::class)
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class EmbeddedNeo4jCaseReplyCandidatesPerfSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var embeddedDriver: Driver

    @Autowired lateinit var embeddedClient: Neo4jClient

    private lateinit var db: Driver

    private enum class Profile { SLACK_LIKE, UUID, RANDOM }

    private enum class Scenario(
        val label: String,
        val webCases: Int = 0,
    ) {
        BASE("base"),
        WEB_100("web-newest-100", 100),
        WEB_1000("web-newest-1000", 1_000),
        WEB_5000("web-newest-5000", 5_000),
        MIXED("mixed-50/50-channels"),
        REPLIED("90%-newest-replied"),
        OTHER_CHANNEL("90%-newest-TEAMS"),
        NO_MATCH("all-TEAMS(no-SLACK)"),
    }

    private data class Seed(
        val id: String,
        val ns: String,
        val user: String,
        val channel: String?,
        val thread: String?,
        val replyThread: String?,
        val createdMillis: Long,
        val removed: Boolean,
        val admin: Boolean,
    ) {
        val key get() = channel?.let { c -> thread?.let { "chat-bridge:$c:$it" } ?: "chat-bridge:$c" }
        val replyKey get() = replyThread?.let { "chat-bridge:$channel:$it" }

        fun isCandidate(prefix: String) = key?.startsWith(prefix) == true && replyKey == null && !removed && admin
    }

    private class Op(
        val name: String,
        val details: String,
        val rows: Long,
        val inRows: Long,
        val dbHits: Long,
        val depth: Int,
    )

    private class Measure(
        val profile: Profile,
        val scenario: Scenario,
        val design: String,
        val query: String,
        val user: String,
        val ids: List<String>,
        val expected: List<String>?,
        val ops: List<Op>,
        val medianMs: Double,
    ) {
        val dbHits get() = ops.sumOf { it.dbHits }
        val caseIndexRows get() = ops.filter { it.name.contains("Index") && it.details.contains(":Case(") }.sumOf { it.rows }
        val scans get() = ops.map { it.name }.filter { it == "NodeByLabelScan" || it == "AllNodesScan" }.distinct().joinToString("+").ifEmpty { "-" }
        val sorts
            get() =
                ops
                    .filter { it.name in setOf("Sort", "Top", "PartialSort", "PartialTop") }
                    .joinToString("+") { "${it.name}(in=${it.inRows})" }
                    .ifEmpty { "-" }
        val access
            get() =
                ops.firstOrNull { it.details.contains(":Case(") && it.name.contains("Index") }?.let { it.name + " " + Regex("c:Case\\(([^)]*)\\)").find(it.details)?.value }
                    ?: if (ops.any { it.name == "NodeUniqueIndexSeek" && it.details.contains("ns:Namespace") }) "namespace walk" else "?"
    }

    private class Design(
        val name: String,
        val indexes: List<String>,
        val candidates: String,
        val onlyBase: Boolean = false,
        val realSchema: Boolean = false,
    )

    private fun profileOps(
        plan: ProfiledPlan,
        depth: Int = 0,
    ): List<Op> {
        val name = plan.operatorType().substringBefore('@')
        val details = plan.arguments()["Details"]?.asString().orEmpty() + plan.arguments()["Order"]?.let { " [order ${it.asString()}]" }.orEmpty()
        return listOf(Op(name, details, plan.records(), plan.children().firstOrNull()?.records() ?: 0, plan.dbHits(), depth)) +
            plan.children().flatMap { profileOps(it, depth + 1) }
    }

    private fun repoQuery(method: String): String =
        CaseNodeNeo4jRepository::class.java.methods
            .single { it.name == method }
            .getAnnotation(Query::class.java)
            .value

    private fun measure(
        profile: Profile,
        scenario: Scenario,
        design: String,
        label: String,
        user: String,
        query: String,
        params: Map<String, Any>,
        expected: List<String>?,
    ): Measure =
        db.session().use { session ->
            val result = session.run("PROFILE $query", params)
            val ids = result.list { it["c"].asNode()["id"].asString() }
            val ops = profileOps(result.consume().profile())
            repeat(WARMUP) { run(session, query, params) }
            val times = List(RUNS) { System.nanoTime().let { start -> run(session, query, params); (System.nanoTime() - start) / 1e6 } }.sorted()
            Measure(profile, scenario, design, label, user, ids, expected, ops, times[RUNS / 2])
        }

    private fun run(
        session: Session,
        query: String,
        params: Map<String, Any>,
    ) = session.run(query, params).list()

    private fun write(cypher: String) = db.session().use { it.run(cypher).consume() }

    private fun setIndexes(ddl: List<String>) {
        listOf(T0_NAME, PROD_NAME, A_NAME, A3_NAME, A3B_NAME, B_NAME).forEach { write("DROP INDEX $it IF EXISTS") }
        ddl.forEach(::write)
        write("CALL db.awaitIndexes(300)")
        write("CALL db.resampleOutdatedIndexes()")
        write("CALL db.awaitIndexes(300)")
    }

    private fun thread(
        profile: Profile,
        createdMillis: Long,
        rnd: Random,
    ): String =
        when (profile) {
            Profile.SLACK_LIKE -> "${createdMillis / 1000}.${100_000 + rnd.nextInt(900_000)}"
            Profile.UUID -> UUID(rnd.nextLong(), rnd.nextLong()).toString()
            Profile.RANDOM -> String(CharArray(1 + rnd.nextInt(ChatBridgeThreadKey.MAX_THREAD_LENGTH)) { THREAD_ALPHABET[rnd.nextInt(THREAD_ALPHABET.length)] })
        }

    /** The structure (users, channels, ids, created, flags) is the same for every profile: only the thread ids change. */
    private fun seed(
        profile: Profile,
        scenario: Scenario,
    ): List<Seed> {
        val rnd = Random(42)
        val threads = Random(7)
        val extra = Random(99)
        val namespaces = List(NAMESPACES) { UUID(rnd.nextLong(), rnd.nextLong()).toString() }
        val users = List(NAMESPACES * USERS_PER_NAMESPACE) { UUID(rnd.nextLong(), rnd.nextLong()).toString() }
        val createdSlots = (0 until CASES).shuffled(rnd)
        val focus = setOf(users[HEAVY_USER], users[TYPICAL_USER]) + if (scenario == Scenario.NO_MATCH) setOf(users[WHALE_USER]) else emptySet()
        var cases =
            List(CASES) { i ->
                val u =
                    when {
                        i < WHALE_CASES -> WHALE_USER
                        i < WHALE_CASES + HEAVY_CASES -> HEAVY_USER
                        i < WHALE_CASES + HEAVY_CASES + TYPICAL_CASES -> TYPICAL_USER
                        else -> 3 + rnd.nextInt(users.size - 3)
                    }
                val channel = if (rnd.nextInt(100) < 90) "SLACK" else "TEAMS"
                val perMessage = rnd.nextInt(100) >= 1
                val id = UUID(rnd.nextLong(), rnd.nextLong()).toString()
                val createdMillis = FIRST_CREATED + createdSlots[i] * 60_000L
                val thread = thread(profile, createdMillis, threads).takeIf { perMessage }
                val replyThread = thread(profile, createdMillis + 1_000, threads).takeIf { perMessage && rnd.nextInt(100) < 10 }
                Seed(
                    id = id,
                    ns = namespaces[u / USERS_PER_NAMESPACE],
                    user = users[u],
                    channel = channel,
                    thread = thread,
                    replyThread = replyThread,
                    createdMillis = createdMillis,
                    removed = rnd.nextInt(100) < 3,
                    admin = rnd.nextInt(100) >= 3,
                )
            }
        if (scenario != Scenario.BASE) {
            cases =
                cases.map {
                    when {
                        it.user !in focus -> it
                        scenario == Scenario.MIXED -> it.copy(channel = if (extra.nextBoolean()) "SLACK" else "TEAMS")
                        else -> it.copy(channel = "SLACK")
                    }
                }
        }
        if (scenario == Scenario.NO_MATCH) cases = cases.map { if (it.user in focus) it.copy(channel = "TEAMS") else it }
        if (scenario == Scenario.OTHER_CHANNEL) {
            val teams =
                focus
                    .flatMap { user -> cases.filter { it.user == user }.sortedByDescending { it.createdMillis }.let { it.take(it.size * 9 / 10) } }
                    .map { it.id }
                    .toSet()
            cases = cases.map { if (it.id in teams) it.copy(channel = "TEAMS") else it }
        }
        if (scenario == Scenario.REPLIED) {
            val replied =
                focus
                    .flatMap { user -> cases.filter { it.user == user }.sortedByDescending { it.createdMillis }.let { it.take(it.size * 9 / 10) } }
                    .filter { it.thread != null }
                    .map { it.id }
                    .toSet()
            cases = cases.map { if (it.id in replied && it.replyThread == null) it.copy(replyThread = thread(profile, it.createdMillis + 1_000, threads)) else it }
        }
        if (scenario.webCases > 0) {
            var slot = CASES
            val web =
                focus.flatMap { user ->
                    val ns = cases.first { it.user == user }.ns
                    List(scenario.webCases) {
                        Seed(UUID(extra.nextLong(), extra.nextLong()).toString(), ns, user, null, null, null, FIRST_CREATED + slot++ * 60_000L, removed = false, admin = true)
                    }
                }
            cases = cases + web
        }
        write("MATCH (n) DETACH DELETE n")
        namespaces.chunked(BATCH).forEach { db.session().use { s -> s.run("UNWIND \$ids AS id CREATE (:Namespace {id: id, name: id})", mapOf("ids" to it)).consume() } }
        users.chunked(BATCH).forEach { db.session().use { s -> s.run("UNWIND \$ids AS id CREATE (:User {id: id})", mapOf("ids" to it)).consume() } }
        cases.chunked(BATCH).forEach { batch ->
            val rows =
                batch.map {
                    mapOf(
                        "id" to it.id, "ns" to it.ns, "user" to it.user, "key" to it.key, "reply" to it.replyKey,
                        "created" to it.createdMillis, "removed" to if (it.removed) true else null, "admin" to it.admin,
                    )
                }
            db.session().use { s ->
                s
                    .run(
                        """UNWIND ${'$'}rows AS row
                           MATCH (ns:Namespace {id: row.ns}) MATCH (u:User {id: row.user})
                           CREATE (c:Case {id: row.id, namespaceId: row.ns, status: 'IDLE', title: 't', externalThreadId: row.key,
                                           externalReplyThreadId: row.reply, createdBy: row.user, removed: row.removed,
                                           created: datetime({epochMillis: row.created}), modified: datetime({epochMillis: row.created})})
                                 -[:BELONGS_TO]->(ns)
                           FOREACH (_ IN CASE WHEN row.admin THEN [1] ELSE [] END | CREATE (u)-[:ADMIN]->(c))""",
                        mapOf("rows" to rows),
                    ).consume()
            }
        }
        // Design B only: the stored channel is derived from the key, which no other design reads.
        write("MATCH (c:Case) WHERE c.externalThreadId STARTS WITH 'chat-bridge:' AND size(split(c.externalThreadId, ':')) >= 3 SET c.channel = split(c.externalThreadId, ':')[1]")
        return cases
    }

    private fun runAll(client: Neo4jClient) {
        Neo4jSchemaInitializer(client).run(DefaultApplicationArguments())
        val prefix = ChatBridgeThreadKey.channelPrefix("SLACK")
        val currentQuery = repoQuery("findReplyCandidates")
        val exactQuery = repoQuery("findLatestByExternalThreadId")
        val replyExactQuery = repoQuery("findLatestByExternalReplyThreadId")
        val a3bHint = "USING INDEX c:Case(createdBy, created, externalThreadId)"
        val designs =
            listOf(
                Design("PROD real schema (Neo4jSchemaInitializer)", emptyList(), currentQuery, realSchema = true),
                Design("baseline T0 (externalThreadId, createdBy)", listOf(T0), currentQuery),
                Design("A (createdBy, externalThreadId)", listOf(A), currentQuery),
                Design("A3 (createdBy, created)", listOf(A3), q3()),
                Design("A3 + A, hinted A3", listOf(A3, A), q3("USING INDEX c:Case(createdBy, created)")),
                Design("A3b (createdBy, created, externalThreadId)", listOf(A3B), q3()),
                Design("A3b + A", listOf(A3B, A), q3()),
                Design("A3b + A, hinted A3b", listOf(A3B, A), q3(a3bHint)),
                Design("A3b + T0", listOf(A3B, T0), q3()),
                Design("A3b + T0, hinted A3b", listOf(A3B, T0), q3(a3bHint)),
                Design("B reference (createdBy, channel, created) + T0", listOf(T0, BI), qB()),
                Design("K control: order by key, on A", listOf(A), qKey(), onlyBase = true),
            )
        val runs = Profile.entries.map { it to Scenario.BASE } + Scenario.entries.filter { it != Scenario.BASE }.map { Profile.SLACK_LIKE to it }
        val results = mutableListOf<Measure>()
        runs.forEach { (profile, scenario) ->
            val cases = seed(profile, scenario)
            val byUser = cases.groupBy { it.user }
            val users =
                buildList {
                    add("typical" to cases[WHALE_CASES + HEAVY_CASES].user)
                    add("heavy" to cases[WHALE_CASES].user)
                    if (scenario == Scenario.BASE || scenario == Scenario.NO_MATCH) add("whale" to cases.first().user)
                }.map { (n, u) -> "$n(${byUser.getValue(u).size})" to u }
            fun newestCandidates(user: String) = byUser.getValue(user).filter { it.isCandidate(prefix) }.sortedByDescending { it.createdMillis }.map { it.id }

            val only = System.getenv("AGENTOS_PERF_DESIGNS")?.split(',')
            designs.filter { (!it.onlyBase || scenario == Scenario.BASE) && (only == null || only.any { p -> it.name.startsWith(p) }) }.forEach { design ->
                setIndexes(design.indexes)
                if (design.realSchema) Neo4jSchemaInitializer(client).run(DefaultApplicationArguments())
                users.forEach { (label, user) ->
                    val mine = byUser.getValue(user)
                    val ns = mine.first().ns
                    val exactSample = mine.filter { it.thread != null && it.admin && !it.removed }.minBy { it.createdMillis }
                    val replySample = mine.filter { it.replyThread != null && it.admin && !it.removed }.minByOrNull { it.createdMillis }
                    val params =
                        mapOf(
                            "namespaceId" to ns, "creatorId" to user, "keyPrefix" to prefix, "limit" to LIMIT, "channel" to "SLACK",
                            "externalThreadId" to exactSample.key!!, "externalReplyThreadId" to (replySample?.replyKey ?: "none"),
                        )
                    val control = design.name.startsWith("K ")
                    results += measure(profile, scenario, design.name, "candidates", label, design.candidates, params, if (control) null else newestCandidates(user).take(LIMIT))
                    if (!control) {
                        results += measure(profile, scenario, design.name, "exact thread (oldest)", label, exactQuery, params, listOf(exactSample.id))
                        if (replySample != null) results += measure(profile, scenario, design.name, "exact reply (oldest)", label, replyExactQuery, params, listOf(replySample.id))
                    }
                }
            }
        }
        printResults(results)

        results.filter { it.expected != null }.forEach { it.ids shouldBe it.expected }
        results
            .filter { it.query == "candidates" && it.scenario == Scenario.BASE && !it.design.startsWith("K ") }
            .groupBy { it.design to it.user }
            .forEach { (_, same) -> same.map { it.ids }.distinct().size shouldBe 1 }

        write("MATCH (n) DETACH DELETE n")
        setIndexes(emptyList())
        Neo4jSchemaInitializer(client).run(DefaultApplicationArguments())
    }

    private fun printResults(results: List<Measure>) {
        val version = db.session().use { it.run("CALL dbms.components() YIELD name, versions WHERE name = 'Neo4j Kernel' RETURN name + ' ' + versions[0] AS v").single()["v"].asString() }
        val control = results.filter { it.design.startsWith("K ") }.associate { Triple(it.profile, it.scenario, it.user) to it.ids }
        val reference = results.filter { it.design.startsWith("A (") && it.query == "candidates" }.associate { Triple(it.profile, it.scenario, it.user) to it.ids }
        val out = StringBuilder("\n==== PERF ($version): $CASES base cases, $NAMESPACES namespaces x $USERS_PER_NAMESPACE users, LIMIT $LIMIT, median of $RUNS runs after $WARMUP warm-up ====\n")
        val rows =
            listOf(listOf("profile", "scenario", "design", "query", "user(cases)", "dbHits", "caseIdxRows", "scans", "sort/top", "median ms", "access", "ids")) +
                results.map {
                    val key = Triple(it.profile, it.scenario, it.user)
                    listOf(
                        it.profile.name, it.scenario.label, it.design, it.query, it.user, it.dbHits.toString(), it.caseIndexRows.toString(), it.scans, it.sorts,
                        "%.2f".format(it.medianMs), it.access,
                        if (it.design.startsWith("K ")) (if (it.ids == reference[key]) "newest" else "NOT the newest") else if (it.ids == it.expected) "ok" else "WRONG",
                    )
                }
        val widths = rows.first().indices.map { c -> rows.maxOf { it[c].length } }
        rows.forEach { r -> out.append(r.indices.joinToString(" | ") { r[it].padEnd(widths[it]) }).append('\n') }
        out.append("control ids differ from the newest in ${control.count { (k, v) -> v != reference[k] }} of ${control.size} cases\n")
        results.filter { it.profile == Profile.SLACK_LIKE }.forEach { m ->
            out.append("\n-- ${m.scenario.label} / ${m.design} / ${m.query} / ${m.user}\n")
            m.ops.forEach { out.append("  ".repeat(it.depth + 1)).append("${it.name} rows=${it.rows} dbHits=${it.dbHits} ${it.details.take(300)}\n") }
        }
        out.append("==== END PERF ====\n")
        println(out)
    }

    init {
        timeout = 3_600_000
        invocationTimeout = 3_600_000

        "chat bridge lookups under the index designs, thread-id formats and adversarial distributions: same ids, numbers printed" {
            val image = System.getenv("AGENTOS_PERF_NEO4J_IMAGE")
            val container = image?.let { Neo4jContainer(DockerImageName.parse(it)).withoutAuthentication().also { c -> c.start() } }
            try {
                db = container?.let { GraphDatabase.driver(it.boltUrl, AuthTokens.none()) } ?: embeddedDriver
                runAll(container?.let { Neo4jClient.create(db) } ?: embeddedClient)
            } finally {
                container?.let {
                    db.close()
                    it.stop()
                }
            }
        }
    }

    companion object {
        private const val CASES = 20_000
        private const val NAMESPACES = 20
        private const val USERS_PER_NAMESPACE = 200
        private const val WHALE_USER = 0
        private const val HEAVY_USER = 1
        private const val TYPICAL_USER = 2
        private const val WHALE_CASES = 5_000
        private const val HEAVY_CASES = 1_000
        private const val TYPICAL_CASES = 100
        private const val FIRST_CREATED = 1_735_689_600_000L
        private const val LIMIT = 5
        private const val BATCH = 1_000
        private const val WARMUP = 10
        private const val RUNS = 31
        private const val THREAD_ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_.:~/=+"

        private const val PROD_NAME = "case_creator_external_thread"
        private const val T0_NAME = "case_external_thread_creator"
        private const val A_NAME = "perf_a_creator_thread"
        private const val A3_NAME = "perf_a3_creator_created"
        private const val A3B_NAME = "perf_a3b_creator_created_thread"
        private const val B_NAME = "perf_b_creator_channel_created"
        private const val T0 = "CREATE INDEX $T0_NAME FOR (c:Case) ON (c.externalThreadId, c.createdBy)"
        private const val A = "CREATE INDEX $A_NAME FOR (c:Case) ON (c.createdBy, c.externalThreadId)"
        private const val A3 = "CREATE INDEX $A3_NAME FOR (c:Case) ON (c.createdBy, c.created)"
        private const val A3B = "CREATE INDEX $A3B_NAME FOR (c:Case) ON (c.createdBy, c.created, c.externalThreadId)"
        private const val BI = "CREATE INDEX $B_NAME FOR (c:Case) ON (c.createdBy, c.channel, c.created)"

        /**
         * `created IS NOT NULL` and the equality column in the ORDER BY are what let the planner read the index order instead of sorting;
         * `c.id DESC` is the production tie-break, which costs a PartialTop of about LIMIT rows.
         */
        private fun q3(hint: String = "") =
            $$"""MATCH (c:Case)-[r:BELONGS_TO]->(ns:Namespace {id: $namespaceId})
            $$hint
            WHERE c.createdBy = $creatorId AND c.created IS NOT NULL AND c.externalThreadId STARTS WITH $keyPrefix
              AND c.externalReplyThreadId IS NULL
              AND (c.removed IS NULL OR c.removed = false)
              AND EXISTS { MATCH (:User {id: $creatorId})-[:ADMIN]->(c) }
            RETURN c, r, ns ORDER BY c.createdBy DESC, c.created DESC, c.id DESC LIMIT $limit"""

        private fun qB() =
            $$"""MATCH (c:Case)-[r:BELONGS_TO]->(ns:Namespace {id: $namespaceId})
            WHERE c.createdBy = $creatorId AND c.channel = $channel AND c.created IS NOT NULL
              AND c.externalReplyThreadId IS NULL
              AND (c.removed IS NULL OR c.removed = false)
              AND EXISTS { MATCH (:User {id: $creatorId})-[:ADMIN]->(c) }
            RETURN c, r, ns ORDER BY c.createdBy DESC, c.channel DESC, c.created DESC, c.id DESC LIMIT $limit"""

        private fun qKey() =
            $$"""MATCH (c:Case)-[r:BELONGS_TO]->(ns:Namespace {id: $namespaceId})
            WHERE c.createdBy = $creatorId AND c.externalThreadId STARTS WITH $keyPrefix
              AND c.externalReplyThreadId IS NULL
              AND (c.removed IS NULL OR c.removed = false)
              AND EXISTS { MATCH (:User {id: $creatorId})-[:ADMIN]->(c) }
            RETURN c, r, ns ORDER BY c.createdBy DESC, c.externalThreadId DESC LIMIT $limit"""
    }
}
