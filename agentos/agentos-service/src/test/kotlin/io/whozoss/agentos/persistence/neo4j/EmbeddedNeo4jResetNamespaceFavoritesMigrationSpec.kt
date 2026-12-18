package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.CommandLineRunner
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import java.util.UUID

/**
 * Verifies that [io.whozoss.agentos.config.Neo4jPersistenceConfiguration.resetNamespaceFavorites] clears the
 * namespace favorites stored under the previous "several stars" rule exactly once, and leaves case favorites alone.
 *
 * Strategy: build the state with raw Cypher (several favorite namespace edges for a user, one case favorite), run the
 * migration, check the edges, then set a favorite again and run the migration a second time to prove it is not
 * reset again.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class EmbeddedNeo4jResetNamespaceFavoritesMigrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired
    @Qualifier("resetNamespaceFavorites")
    lateinit var resetNamespaceFavorites: CommandLineRunner

    @Autowired
    lateinit var driver: Driver

    // ── helpers ──────────────────────────────────────────────────────────────

    private fun createNode(label: String): String {
        val id = UUID.randomUUID().toString()
        driver.session().use { s ->
            s.run("CREATE (n:$label {id: \$id})", mapOf("id" to id))
        }
        return id
    }

    /** Creates a `WATCHES` edge from the user to the target with the given favorite flag. */
    private fun watch(
        userId: String,
        targetId: String,
        favorite: Boolean,
    ) {
        driver.session().use { s ->
            s.run(
                $$"""
                MATCH (u:User {id: $userId}), (t {id: $targetId})
                MERGE (u)-[w:WATCHES]->(t)
                SET w.favorite = $favorite
                """.trimIndent(),
                mapOf("userId" to userId, "targetId" to targetId, "favorite" to favorite),
            )
        }
    }

    private fun favoriteCount(targetLabel: String): Long =
        driver.session().use { s ->
            s
                .run("MATCH (:User)-[w:WATCHES]->(:$targetLabel) WHERE w.favorite = true RETURN count(w) AS cnt")
                .single()["cnt"]
                .asLong()
        }

    private fun countMigrationFlags(): Long =
        driver.session().use { s ->
            s
                .run("MATCH (f:CompletedMigration {id: 'singleNamespaceFavorite20261217'}) RETURN count(f) AS cnt")
                .single()["cnt"]
                .asLong()
        }

    // ── tests ─────────────────────────────────────────────────────────────────

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "first run clears every namespace favorite, keeps case favorites and leaves the flag node" {
            val userA = createNode("User")
            val userB = createNode("User")
            val ns1 = createNode("Namespace")
            val ns2 = createNode("Namespace")
            val case = createNode("Case")
            watch(userA, ns1, favorite = true)
            watch(userA, ns2, favorite = true)
            watch(userB, ns2, favorite = true)
            watch(userA, case, favorite = true)

            resetNamespaceFavorites.run()

            favoriteCount("Namespace") shouldBe 0L
            favoriteCount("Case") shouldBe 1L
            countMigrationFlags() shouldBe 1L
        }

        "a favorite set after the first run survives a second run" {
            val user = createNode("User")
            val ns = createNode("Namespace")
            watch(user, ns, favorite = true)
            resetNamespaceFavorites.run()
            favoriteCount("Namespace") shouldBe 0L

            watch(user, ns, favorite = true)
            resetNamespaceFavorites.run()

            favoriteCount("Namespace") shouldBe 1L
            countMigrationFlags() shouldBe 1L
        }

        "first run on a database without any favorite succeeds and still leaves the flag node" {
            resetNamespaceFavorites.run()

            countMigrationFlags() shouldBe 1L
        }
    }
}
