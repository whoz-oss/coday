package io.whozoss.agentos.chatbridge

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.persistence.neo4j.Neo4jContainerSupport
import org.neo4j.driver.Driver
import org.neo4j.driver.exceptions.ClientException
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import java.time.Instant
import java.util.UUID

@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class ChatBridgeConversationNodeSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var repository: ChatBridgeConversationRepository

    @Autowired lateinit var driver: Driver

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        fun count(): Long = driver.session().use { it.run("MATCH (c:ChatBridgeConversation) RETURN count(c) AS n").single()["n"].asLong() }

        "a node round-trips, with its modification date set" {
            val case = UUID.randomUUID().toString()

            repository.save(ChatBridgeConversation(id = "k1", caseId = case))

            val found = repository.findById("k1").get()
            found.caseId shouldBe case
            found.modified shouldNotBe null
        }

        "a second save of the same key updates the row, keeps the event id it is given, and moves the modification date" {
            repository.save(ChatBridgeConversation(id = "k2", caseId = "case-a"))
            driver.session().use { it.run("MATCH (c:ChatBridgeConversation {id: 'k2'}) SET c.modified = datetime('2000-01-01T00:00:00Z')").consume() }

            repository.save(ChatBridgeConversation(id = "k2", caseId = "case-b", lastEventId = "event-1"))

            count() shouldBe 1
            val found = repository.findById("k2").get()
            found.caseId shouldBe "case-b"
            found.lastEventId shouldBe "event-1"
            (found.modified > Instant.parse("2000-01-01T00:00:00Z")) shouldBe true
        }

        "a node written before the event id existed is read with none" {
            driver.session().use { it.run("CREATE (:ChatBridgeConversation {id: 'old', caseId: 'case-a', modified: datetime()})").consume() }

            repository.findById("old").get().lastEventId shouldBe null
        }

        "the key is unique in the database" {
            repository.save(ChatBridgeConversation(id = "k3", caseId = "case-a"))

            shouldThrow<ClientException> {
                driver.session().use { it.run("CREATE (:ChatBridgeConversation {id: 'k3', caseId: 'x'})").consume() }
            }
        }
    }
}
