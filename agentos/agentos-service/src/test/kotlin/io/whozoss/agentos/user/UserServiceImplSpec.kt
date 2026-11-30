package io.whozoss.agentos.user

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.security.SecurityService
import org.springframework.context.ApplicationEventPublisher
import java.util.UUID

/**
 * Unit tests for [UserServiceImpl].
 *
 * Covers:
 * - [UserServiceImpl.getCurrentUser] — delegates to SecurityService then resolveOrCreateByExternalId
 * - [UserServiceImpl.resolveOrCreateByExternalId] — returns existing user or auto-creates
 */
class UserServiceImplSpec : StringSpec({
    timeout = 5000

    fun makeUser(externalId: String) = User(
        metadata = EntityMetadata(id = UUID.randomUUID()),
        externalId = externalId,
        isAdmin = false,
    )

    val publisher = mockk<ApplicationEventPublisher>(relaxed = true)

    // -------------------------------------------------------------------------
    // UserCreatedEvent
    // -------------------------------------------------------------------------

    "create publishes a UserCreatedEvent carrying the saved user's ids" {
        val saved = makeUser("event@example.com")
        val userRepository = mockk<UserRepository>()
        every { userRepository.save(any()) } returns saved
        val events = mockk<ApplicationEventPublisher>(relaxed = true)

        UserServiceImpl(userRepository, mockk(), events).create(saved)

        verify(exactly = 1) { events.publishEvent(UserCreatedEvent(saved.id, "event@example.com")) }
    }

    "update does not publish a UserCreatedEvent" {
        val saved = makeUser("quiet@example.com")
        val userRepository = mockk<UserRepository>()
        every { userRepository.save(any()) } returns saved
        val events = mockk<ApplicationEventPublisher>(relaxed = true)

        UserServiceImpl(userRepository, mockk(), events).update(saved)

        verify(exactly = 0) { events.publishEvent(any<Any>()) }
    }

    // -------------------------------------------------------------------------
    // getCurrentUser
    // -------------------------------------------------------------------------

    "getCurrentUser resolves identity from SecurityService and returns the matching user" {
        val identity = "alice@example.com"
        val user = makeUser(identity)
        val securityService = mockk<SecurityService>()
        val userRepository = mockk<UserRepository>()
        every { securityService.resolveCurrentIdentity() } returns identity
        every { userRepository.findByExternalId(identity) } returns user

        val service = UserServiceImpl(userRepository, securityService, publisher)
        val result = service.getCurrentUser()

        result shouldBe user
        verify(exactly = 1) { securityService.resolveCurrentIdentity() }
        verify(exactly = 1) { userRepository.findByExternalId(identity) }
    }

    "getCurrentUser auto-creates user when identity is not yet registered" {
        val identity = "new@example.com"
        val createdUser = makeUser(identity)
        val securityService = mockk<SecurityService>()
        val userRepository = mockk<UserRepository>()
        every { securityService.resolveCurrentIdentity() } returns identity
        every { userRepository.findByExternalId(identity) } returns null
        every { userRepository.count() } returns 1L // Not the first user
        every { userRepository.save(any()) } returns createdUser

        val service = UserServiceImpl(userRepository, securityService, publisher)
        val result = service.getCurrentUser()

        result shouldBe createdUser
        verify(exactly = 1) { userRepository.save(any()) }
    }

    // -------------------------------------------------------------------------
    // search
    // -------------------------------------------------------------------------

    "search delegates the query and the limit to the repository" {
        val found = listOf(makeUser("jane@example.com"))
        val userRepository = mockk<UserRepository>()
        every { userRepository.search("jan", 50) } returns found

        UserServiceImpl(userRepository, mockk(), publisher).search("jan", 50) shouldBe found
    }

    // -------------------------------------------------------------------------
    // createByExternalIds
    // -------------------------------------------------------------------------

    "createByExternalIds creates a user for each given externalId" {
        val ids = setOf("dave@example.com", "eve@example.com")
        val userRepository = mockk<UserRepository>()
        every { userRepository.save(match { it.externalId == "dave@example.com" }) } returns makeUser("dave@example.com")
        every { userRepository.save(match { it.externalId == "eve@example.com" }) } returns makeUser("eve@example.com")

        val service = UserServiceImpl(userRepository, mockk(), publisher)
        val result = service.createByExternalIds(ids)

        result.map { it.externalId }.toSet() shouldBe ids
        verify(exactly = 2) { userRepository.save(any()) }
    }

    // -------------------------------------------------------------------------
    // resolveOrCreateByExternalId
    // -------------------------------------------------------------------------

    "resolveOrCreateByExternalId returns existing user when found" {
        val externalId = "bob@example.com"
        val user = makeUser(externalId)
        val userRepository = mockk<UserRepository>()
        every { userRepository.findByExternalId(externalId) } returns user

        val service = UserServiceImpl(userRepository, mockk(), publisher)
        val result = service.resolveOrCreateByExternalId(externalId)

        result shouldBe user
        verify(exactly = 0) { userRepository.save(any()) }
    }

    "resolveOrCreateByExternalId auto-creates user when not found" {
        val externalId = "carol@example.com"
        val createdUser = makeUser(externalId)
        val userRepository = mockk<UserRepository>()
        every { userRepository.findByExternalId(externalId) } returns null
        every { userRepository.count() } returns 1L // Not the first user
        every { userRepository.save(any()) } returns createdUser

        val service = UserServiceImpl(userRepository, mockk(), publisher)
        val result = service.resolveOrCreateByExternalId(externalId)

        result shouldBe createdUser
        // email is extracted from externalId if it contains @
        verify(exactly = 1) { userRepository.save(match { it.externalId == externalId && it.email == externalId && it.isAdmin == false }) }
    }
})
