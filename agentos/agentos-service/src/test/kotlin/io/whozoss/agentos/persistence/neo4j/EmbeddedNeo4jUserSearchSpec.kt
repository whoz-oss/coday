package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserRepository
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles

/**
 * [UserRepository.search] against the embedded Neo4j harness: matching fields, case-insensitivity,
 * soft-deleted users and the limit.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class EmbeddedNeo4jUserSearchSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired
    lateinit var userRepository: UserRepository

    @Autowired
    lateinit var driver: Driver

    private fun createUser(
        externalId: String,
        email: String = externalId,
        firstname: String? = null,
        lastname: String? = null,
    ): User =
        userRepository.save(
            User(metadata = EntityMetadata(), externalId = externalId, email = email, firstname = firstname, lastname = lastname),
        )

    private fun search(
        query: String,
        limit: Int = 50,
    ): List<String> = userRepository.search(query, limit).map { it.externalId }

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "search matches the external id, the email, the first name and the last name" {
            createUser("zed-login", email = "other@acme.com", firstname = "Zed", lastname = "Nobody")
            createUser("jane@acme.com")
            createUser("login-2", email = "mail-only@acme.com")
            createUser("login-3", email = "x@acme.com", firstname = "Firstonly")
            createUser("login-4", email = "y@acme.com", lastname = "Lastonly")

            search("zed-lo") shouldBe listOf("zed-login")
            search("jane@") shouldBe listOf("jane@acme.com")
            search("mail-only") shouldBe listOf("login-2")
            search("firstonly") shouldBe listOf("login-3")
            search("lastonly") shouldBe listOf("login-4")
        }

        "search is a case-insensitive contains" {
            createUser("jane@acme.com", firstname = "Jane", lastname = "DOE")
            createUser("bob@acme.com")

            search("AN") shouldContainExactlyInAnyOrder listOf("jane@acme.com")
            search("  doe ") shouldContainExactlyInAnyOrder listOf("jane@acme.com")
            search("ACME") shouldContainExactlyInAnyOrder listOf("jane@acme.com", "bob@acme.com")
        }

        "search leaves out removed users" {
            val removed = createUser("gone@acme.com")
            createUser("here@acme.com")
            userRepository.delete(removed.id)

            search("acme") shouldBe listOf("here@acme.com")
        }

        "search honours the limit and orders by email" {
            createUser("c@acme.com")
            createUser("a@acme.com")
            createUser("b@acme.com")

            search("acme", limit = 2) shouldBe listOf("a@acme.com", "b@acme.com")
        }
    }
}
