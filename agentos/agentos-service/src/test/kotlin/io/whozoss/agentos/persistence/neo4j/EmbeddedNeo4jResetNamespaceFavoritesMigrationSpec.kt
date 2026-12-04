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

    private fun execute(cypher: String) {
        driver.session().use { it.run(cypher).consume() }
    }

    private fun count(cypher: String): Long = driver.session().use { it.run(cypher).single()[0].asLong() }

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "migration clears legacy namespace favorites once and never clears case favorites" {
            execute(
                """
                CREATE (u:User {id: 'user'}), (a:Namespace {id: 'a'}), (b:Namespace {id: 'b'}), (c:Case {id: 'case'}),
                       (u)-[:WATCHES {favorite: true}]->(a), (u)-[:WATCHES {favorite: true}]->(b),
                       (u)-[:WATCHES {favorite: true}]->(c)
                """.trimIndent(),
            )
            val namespaces = "MATCH (:User)-[w:WATCHES {favorite: true}]->(:Namespace) RETURN count(w)"
            val cases = "MATCH (:User)-[w:WATCHES {favorite: true}]->(:Case) RETURN count(w)"
            val flags = "MATCH (f:CompletedMigration {id: 'singleNamespaceFavorite20261204'}) RETURN count(f)"

            resetNamespaceFavorites.run()
            count(namespaces) shouldBe 0L
            count(cases) shouldBe 1L
            count(flags) shouldBe 1L

            execute("MATCH (:User)-[w:WATCHES]->(:Namespace {id: 'b'}) SET w.favorite = true")
            resetNamespaceFavorites.run()
            count(namespaces) shouldBe 1L
            count(cases) shouldBe 1L
            count(flags) shouldBe 1L
        }
    }
}
