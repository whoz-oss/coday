package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.whozoss.agentos.config.Neo4jSchemaInitializer
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserRepository
import io.whozoss.agentos.user.UserNodeNeo4jRepository
import io.whozoss.agentos.user.UserService
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.DefaultApplicationArguments
import org.springframework.context.annotation.Import
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.data.neo4j.repository.query.Query
import org.springframework.test.context.ActiveProfiles
import java.util.UUID

/**
 * [UserRepository.findActiveByEmail] against the embedded Neo4j harness: case-insensitive, ignores removed users, at
 * most two results, whole-email match only, and never matches a user without an email.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class EmbeddedNeo4jUserEmailLookupSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var userRepository: UserRepository

    @Autowired lateinit var userService: UserService

    @Autowired lateinit var driver: Driver

    @Autowired lateinit var neo4jClient: Neo4jClient

    private fun createUser(
        externalId: String,
        email: String,
    ): User = userRepository.save(User(metadata = EntityMetadata(), externalId = externalId, email = email))

    /** The email as stored, read through the driver and not through the domain object. */
    private fun storedEmails(): List<String> =
        driver.session().use { session ->
            session.run("MATCH (u:User) RETURN u.email AS email ORDER BY u.email").list { it["email"].asString() }
        }

    private fun find(email: String): List<String> = userRepository.findActiveByEmail(email).map { it.externalId }

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "the lookup finds a user by their exact email" {
            createUser("ext-jane", "jane@acme.com")
            createUser("ext-bob", "bob@acme.com")

            find("jane@acme.com") shouldBe listOf("ext-jane")
        }

        "the lookup ignores case, on the stored email and on the one asked" {
            createUser("ext-jane", "Jane.Doe@Acme.COM")

            find("jane.doe@acme.com") shouldBe listOf("ext-jane")
            find("JANE.DOE@ACME.COM") shouldBe listOf("ext-jane")
        }

        "the email is stored trimmed and lower-cased, after a create and after an update" {
            val jane = userService.create(User(metadata = EntityMetadata(), externalId = "ext-jane", email = "  Jane.Doe@Acme.COM \n"))

            storedEmails() shouldBe listOf("jane.doe@acme.com")

            userService.update(jane.copy(email = "\tJANE.Smith@ACME.com "))

            storedEmails() shouldBe listOf("jane.smith@acme.com")
            find("jane.smith@acme.com") shouldBe listOf("ext-jane")
        }

        "a legacy mixed-case node is not found until it is saved again" {
            driver.session().use {
                it.run(
                    "CREATE (:User {id: '${UUID.randomUUID()}', externalId: 'ext-legacy', email: '  Old.Mixed@Acme.COM ', " +
                        "created: datetime(), modified: datetime()})",
                ).consume()
            }
            find("old.mixed@acme.com").shouldBeEmpty()
            find("  Old.Mixed@Acme.COM ").shouldBeEmpty()

            userService.update(userRepository.findByExternalId("ext-legacy")!!)

            find("old.mixed@acme.com") shouldBe listOf("ext-legacy")
            storedEmails() shouldBe listOf("old.mixed@acme.com")
        }

        "the lookup query is planned on the user_email index" {
            Neo4jSchemaInitializer(neo4jClient).run(DefaultApplicationArguments())

            // Reads the real @Query so that the test and the query cannot drift apart.
            val lookupQuery =
                UserNodeNeo4jRepository::class.java
                    .getMethod("findActiveByEmail", String::class.java)
                    .getAnnotation(Query::class.java)
                    .value
            val plan =
                driver.session().use { session ->
                    session
                        .run(
                            "EXPLAIN $lookupQuery",
                            mapOf("email" to "jane@acme.com"),
                        ).consume()
                        .plan()
                        .toString()
                }

            plan shouldContain "NodeIndexSeek"
        }

        "the lookup ignores the whitespace around the email asked" {
            createUser("ext-jane", "jane@acme.com")

            find("  jane@acme.com \n") shouldBe listOf("ext-jane")
        }

        "the lookup matches the whole email, never a part of it" {
            createUser("ext-jane", "jane@acme.com")

            find("jane").shouldBeEmpty()
            find("acme.com").shouldBeEmpty()
            find("@acme.com").shouldBeEmpty()
            find("jane@acme.co").shouldBeEmpty()
            find("xjane@acme.com").shouldBeEmpty()
        }

        "the lookup is not a pattern: a wildcard or a regex means nothing" {
            createUser("ext-jane", "jane@acme.com")

            find(".*").shouldBeEmpty()
            find("jane@acme.*").shouldBeEmpty()
            find("%").shouldBeEmpty()
        }

        "the lookup leaves out a removed user" {
            val gone = createUser("ext-gone", "gone@acme.com")
            createUser("ext-here", "here@acme.com")
            userRepository.delete(gone.id)

            find("gone@acme.com").shouldBeEmpty()
            find("here@acme.com") shouldBe listOf("ext-here")
        }

        "a duplicated email returns both users, so that the caller can refuse to guess" {
            createUser("ext-1", "shared@acme.com")
            createUser("ext-2", "SHARED@acme.com")

            find("shared@acme.com") shouldContainExactlyInAnyOrder listOf("ext-1", "ext-2")
        }

        "at most two users are returned, however many share the email" {
            (1..5).forEach { createUser("ext-$it", "shared@acme.com") }

            userRepository.findActiveByEmail("shared@acme.com") shouldHaveSize 2
        }

        "a blank email matches nobody, not even the users who have none" {
            createUser("no-email-1", "")
            createUser("no-email-2", "   ")

            find("").shouldBeEmpty()
            find("   ").shouldBeEmpty()
        }

        "the external id is not an email: a user is found by the email field only" {
            createUser("login@acme.com", "someone-else@acme.com")

            find("login@acme.com").shouldBeEmpty()
            find("someone-else@acme.com") shouldBe listOf("login@acme.com")
        }

        "the lookup never creates a user" {
            createUser("ext-jane", "jane@acme.com")

            userService.findActiveByEmail("nobody@acme.com").shouldBeEmpty()
            userService.findActiveByEmail("").shouldBeEmpty()

            userRepository.count() shouldBe 1L
        }
    }
}
