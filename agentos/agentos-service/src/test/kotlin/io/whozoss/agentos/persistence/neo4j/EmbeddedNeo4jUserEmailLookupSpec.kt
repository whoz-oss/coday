package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserRepository
import io.whozoss.agentos.user.UserService
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles

/**
 * [UserRepository.findActiveByEmail] against the embedded Neo4j harness: the lookup of the Lumisdata bridge, which finds
 * a person by their email and nothing else.
 *
 * It must be case-insensitive, ignore removed users, tell a unique match from an ambiguous one (at most two results),
 * match the whole email and not a part of it, and never match a user without an email.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class EmbeddedNeo4jUserEmailLookupSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var userRepository: UserRepository

    @Autowired lateinit var userService: UserService

    @Autowired lateinit var driver: Driver

    private fun createUser(
        externalId: String,
        email: String,
    ): User = userRepository.save(User(metadata = EntityMetadata(), externalId = externalId, email = email))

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
