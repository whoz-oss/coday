package io.whozoss.agentos.user

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.sdk.api.common.GetByIdsRequest
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import io.whozoss.agentos.sdk.api.user.UserDto
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.DEFAULT_CUSTOM_TRANSCRIPTION_WORDS
import io.whozoss.agentos.userGroup.UserGroupService
import org.springframework.security.core.Authentication
import org.springframework.security.core.context.SecurityContextHolder
import java.util.UUID

/**
 * Run [block] with [auth] installed in the SecurityContextHolder, then clear.
 * Mirrors what AgentOsAuthenticationFilter does at runtime so unit tests of
 * UserController.update can exercise the self-rule branch.
 */
private inline fun <T> withAuthContext(auth: Authentication, block: () -> T): T {
    val previous = SecurityContextHolder.getContext().authentication
    SecurityContextHolder.getContext().authentication = auth
    try {
        return block()
    } finally {
        SecurityContextHolder.getContext().authentication = previous
    }
}

/**
 * Unit tests for [UserController].
 *
 * The controller is instantiated directly with MockK stubs — no Spring context.
 * Tests cover:
 * - `User.toDto()` file-level mapping
 * - [UserController.listAll] — delegates to [UserService.findAll] and maps results
 * - [UserController.getMe] — delegates to [UserService.getCurrentUser] and maps result
 * - getById (found / not-found), getByIds, create, update (found / not-found), delete (found / not-found)
 */
class UserControllerSpec : StringSpec({
    timeout = 5000

    val userService = mockk<UserService>()
    val permissionService = mockk<io.whozoss.agentos.permissions.PermissionService>(relaxed = true)
    val userGroupService = mockk<UserGroupService>(relaxed = true)
    val userOffboardingService = mockk<UserOffboardingService>(relaxed = true)
    val controller = UserController(userService, permissionService, userGroupService, userOffboardingService)

    fun user(
        id: UUID = UUID.randomUUID(),
        email: String = "alice@example.com",
        externalId: String = email,
        firstname: String? = "Alice",
        lastname: String? = "Smith",
        bio: String? = null,
        isAdmin: Boolean = false,
        preferredLanguage: String? = null,
        promptCacheTtl: PromptCacheTtl = PromptCacheTtl.STANDARD,
        customTranscriptionWords: List<String>? = null,
    ) = User(
        metadata = EntityMetadata(id = id),
        externalId = externalId,
        email = email,
        firstname = firstname,
        lastname = lastname,
        bio = bio,
        isAdmin = isAdmin,
        preferredLanguage = preferredLanguage,
        promptCacheTtl = promptCacheTtl,
        customTranscriptionWords = customTranscriptionWords,
    )

    fun resource(
        id: UUID? = UUID.randomUUID(),
        email: String? = "alice@example.com",
        firstname: String? = "Alice",
        lastname: String? = "Smith",
        bio: String? = null,
        isAdmin: Boolean = false,
        preferredLanguage: String? = null,
        promptCacheTtl: PromptCacheTtl? = null,
        customTranscriptionWords: List<String>? = null,
    ) = UserDto(
        id = id,
        email = email,
        firstname = firstname,
        lastname = lastname,
        bio = bio,
        isAdmin = isAdmin,
        preferredLanguage = preferredLanguage,
        promptCacheTtl = promptCacheTtl,
        customTranscriptionWords = customTranscriptionWords,
    )

    // -------------------------------------------------------------------------
    // toDto mapping (file-level extension User.toDto())
    // -------------------------------------------------------------------------

    "toDto maps all fields from User to UserDto" {
        val id = UUID.randomUUID()
        val u = user(id = id, email = "bob@example.com", externalId = "ext-key", firstname = "Bob", lastname = "Jones", bio = "dev")
        val result = toDto(u)
        result shouldBe UserDto(id = id, email = "bob@example.com", externalId = "ext-key", firstname = "Bob", lastname = "Jones", bio = "dev", isAdmin = false, preferredLanguage = null, promptCacheTtl = PromptCacheTtl.STANDARD, customTranscriptionWords = DEFAULT_CUSTOM_TRANSCRIPTION_WORDS)
    }

    "toDto carries the default words while the user never saved a list, the saved list otherwise" {
        toDto(user()).customTranscriptionWords shouldBe DEFAULT_CUSTOM_TRANSCRIPTION_WORDS
        toDto(user(customTranscriptionWords = listOf("Acme"))).customTranscriptionWords shouldBe listOf("Acme")
    }

    "toDto maps promptCacheTtl from User to UserDto" {
        toDto(user(promptCacheTtl = PromptCacheTtl.EXTENDED)).promptCacheTtl shouldBe PromptCacheTtl.EXTENDED
    }

    "toDto maps preferredLanguage from User to UserDto" {
        val id = UUID.randomUUID()
        val u = user(id = id, preferredLanguage = "fr")
        toDto(u).preferredLanguage shouldBe "fr"
    }

    "toDto returns null email when user has no email (local mode)" {
        toDto(user(email = "", externalId = "local-username")).email shouldBe null
    }

    // -------------------------------------------------------------------------
    // listAll
    // -------------------------------------------------------------------------

    "listAll returns all users mapped to UserDto" {
        val adminUser = user(email = "admin@example.com", isAdmin = true)
        val u1 = user(email = "alice@example.com")
        val u2 = user(email = "bob@example.com")
        every { userService.getCurrentUser() } returns adminUser
        every { userService.findAll() } returns listOf(u1, u2)

        val result = controller.listAll()

        result shouldBe listOf(toDto(u1), toDto(u2))
        verify(exactly = 1) { userService.findAll() }
    }

    "listAll returns empty list when no users exist" {
        val adminUser = user(email = "admin@example.com", isAdmin = true)
        every { userService.getCurrentUser() } returns adminUser
        every { userService.findAll() } returns emptyList()

        controller.listAll() shouldBe emptyList()
    }

    // -------------------------------------------------------------------------
    // getMe
    // -------------------------------------------------------------------------

    "getMe delegates to UserService.getCurrentUser and returns a UserDto" {
        val u = user(email = "me@example.com")
        every { userService.getCurrentUser() } returns u

        val result = controller.getMe()

        result shouldBe toDto(u)
        verify(exactly = 1) { userService.getCurrentUser() }
    }

    // -------------------------------------------------------------------------
    // getById
    // -------------------------------------------------------------------------

    "getById returns a UserDto when user is found" {
        val u = user()
        every { userService.getCurrentUser() } returns u
        every { userService.findByIds(listOf(u.id)) } returns listOf(u)
        every { userService.findById(u.id, withRemoved = true) } returns u

        val result = controller.getById(u.id)

        result shouldBe toDto(u)
    }

    "getById throws 404 when user not found" {
        val currentUser = user()
        val id = UUID.randomUUID()
        every { userService.getCurrentUser() } returns currentUser
        every { userService.findByIds(listOf(id)) } returns emptyList()
        every { userService.findById(id, withRemoved = true) } returns null

        val ex = runCatching { controller.getById(id) }.exceptionOrNull()

        (ex is ResourceNotFoundException) shouldBe true
    }

    // -------------------------------------------------------------------------
    // getByIds (inherited from EntityController)
    // -------------------------------------------------------------------------

    "getByIds returns matching users mapped to UserDto (admin)" {
        val adminUser = user(isAdmin = true)
        val u1 = user(email = "a@x.com")
        val u2 = user(email = "b@x.com")
        every { userService.getCurrentUser() } returns adminUser
        every { userService.findByIds(setOf(u1.id, u2.id), false) } returns listOf(u1, u2)

        val result = controller.getByIds(GetByIdsRequest(ids = listOf(u1.id, u2.id)))

        result shouldBe listOf(toDto(u1), toDto(u2))
    }

    // -------------------------------------------------------------------------
    // create
    // -------------------------------------------------------------------------

    "create converts resource to domain, delegates to service, and returns mapped dto (admin)" {
        val adminUser = user(isAdmin = true)
        val r = resource(id = null, email = "new@example.com")
        every { userService.getCurrentUser() } returns adminUser
        every { userService.create(any()) } answers { firstArg() }

        val result = controller.create(r)

        result.email shouldBe r.email
        verify(exactly = 1) { userService.create(any()) }
    }

    // -------------------------------------------------------------------------
    // update (inherited from EntityController)
    // -------------------------------------------------------------------------

    "update delegates to service and preserves isAdmin via self-rule" {
        // u.isAdmin = true and the body sends isAdmin = false (attempt self-demote).
        // The self-rule MUST keep isAdmin = true on the persisted entity.
        val u = user(isAdmin = true)
        val updatedResource = resource(id = u.id, email = u.email, firstname = "Updated", isAdmin = false)
        val captured = slot<User>()
        val auth = mockk<Authentication> { every { name } returns u.id.toString() }
        every { userService.getCurrentUser() } returns u
        every { userService.findByIds(listOf(u.id), false) } returns listOf(u)
        every { userService.update(capture(captured)) } answers { firstArg() }

        val result = withAuthContext(auth) { controller.update(u.id, updatedResource) }

        captured.captured.isAdmin shouldBe true        // PRESERVED — self-rule active
        captured.captured.externalId shouldBe u.externalId  // server-managed, never from body
        result.isAdmin shouldBe true
        verify(exactly = 1) { userService.update(any()) }
    }

    "update throws 404 when user not found" {
        val id = UUID.randomUUID()
        val currentUser = user(id = id)  // Current user is updating their own profile
        val r = resource(id = id)
        val auth = mockk<Authentication> { every { name } returns id.toString() }
        every { userService.getCurrentUser() } returns currentUser
        every { userService.findByIds(listOf(id), false) } returns emptyList()

        val ex = runCatching { withAuthContext(auth) { controller.update(id, r) } }.exceptionOrNull()

        (ex is ResourceNotFoundException) shouldBe true
    }

    // -------------------------------------------------------------------------
    // create — isAdmin promotion (relaxed in this story)
    // -------------------------------------------------------------------------

    "create with isAdmin=true persists isAdmin=true (super-admin can promote)" {
        val adminUser = user(isAdmin = true)
        val r = resource(id = null, email = "promoted@example.com", isAdmin = true)
        val captured = slot<User>()
        every { userService.getCurrentUser() } returns adminUser
        every { userService.create(capture(captured)) } answers { firstArg() }

        val result = controller.create(r)

        captured.captured.isAdmin shouldBe true
        result.isAdmin shouldBe true
    }

    "create with isAdmin=false persists isAdmin=false (default)" {
        val adminUser = user(isAdmin = true)
        val r = resource(id = null, email = "regular@example.com", isAdmin = false)
        val captured = slot<User>()
        every { userService.getCurrentUser() } returns adminUser
        every { userService.create(capture(captured)) } answers { firstArg() }

        controller.create(r)

        captured.captured.isAdmin shouldBe false
    }

    // -------------------------------------------------------------------------
    // update — self-rule (isAdmin preservation when caller == target)
    // -------------------------------------------------------------------------

    "update super-admin on OTHER user with isAdmin=true persists isAdmin=true (promote)" {
        val adminId = UUID.randomUUID()
        val targetId = UUID.randomUUID()
        val target = user(id = targetId, isAdmin = false)
        val r = resource(id = targetId, email = target.email, isAdmin = true)
        val auth = mockk<Authentication> { every { name } returns adminId.toString() }
        val captured = slot<User>()
        every { userService.findByIds(listOf(targetId), false) } returns listOf(target)
        every { userService.update(capture(captured)) } answers { firstArg() }

        val result = withAuthContext(auth) { controller.update(targetId, r) }

        captured.captured.isAdmin shouldBe true
        result.isAdmin shouldBe true
    }

    "update super-admin on OTHER user with isAdmin=false persists isAdmin=false (demote)" {
        val adminId = UUID.randomUUID()
        val targetId = UUID.randomUUID()
        val target = user(id = targetId, isAdmin = true)
        val r = resource(id = targetId, email = target.email, isAdmin = false)
        val auth = mockk<Authentication> { every { name } returns adminId.toString() }
        val captured = slot<User>()
        every { userService.findByIds(listOf(targetId), false) } returns listOf(target)
        every { userService.update(capture(captured)) } answers { firstArg() }

        withAuthContext(auth) { controller.update(targetId, r) }

        captured.captured.isAdmin shouldBe false
    }

    "update self with isAdmin=false on existing super-admin preserves isAdmin=true (self-rule blocks demote)" {
        val selfId = UUID.randomUUID()
        val self = user(id = selfId, isAdmin = true)
        val r = resource(id = selfId, email = self.email, isAdmin = false)  // attempt self-demote
        val auth = mockk<Authentication> { every { name } returns selfId.toString() }
        val captured = slot<User>()
        every { userService.findByIds(listOf(selfId), false) } returns listOf(self)
        every { userService.update(capture(captured)) } answers { firstArg() }

        val result = withAuthContext(auth) { controller.update(selfId, r) }

        captured.captured.isAdmin shouldBe true   // PRESERVED
        result.isAdmin shouldBe true
    }

    "update self with isAdmin=true on existing non-admin preserves isAdmin=false (self-rule blocks promote)" {
        val selfId = UUID.randomUUID()
        val self = user(id = selfId, isAdmin = false)
        val r = resource(id = selfId, email = self.email, isAdmin = true)  // attempt self-promote
        val auth = mockk<Authentication> { every { name } returns selfId.toString() }
        val captured = slot<User>()
        every { userService.findByIds(listOf(selfId), false) } returns listOf(self)
        every { userService.update(capture(captured)) } answers { firstArg() }

        val result = withAuthContext(auth) { controller.update(selfId, r) }

        captured.captured.isAdmin shouldBe false  // PRESERVED
        result.isAdmin shouldBe false
    }

    // -------------------------------------------------------------------------
    // promptCacheTtl — create / update / me round-trip
    // -------------------------------------------------------------------------

    "create persists the requested promptCacheTtl and returns it" {
        val captured = slot<User>()
        every { userService.create(capture(captured)) } answers { firstArg() }

        val result = controller.create(resource(id = null, promptCacheTtl = PromptCacheTtl.EXTENDED))

        captured.captured.promptCacheTtl shouldBe PromptCacheTtl.EXTENDED
        result.promptCacheTtl shouldBe PromptCacheTtl.EXTENDED
    }

    "create without promptCacheTtl defaults to STANDARD" {
        val captured = slot<User>()
        every { userService.create(capture(captured)) } answers { firstArg() }

        val result = controller.create(resource(id = null, promptCacheTtl = null))

        captured.captured.promptCacheTtl shouldBe PromptCacheTtl.STANDARD
        result.promptCacheTtl shouldBe PromptCacheTtl.STANDARD
    }

    "update self sets promptCacheTtl, and getMe returns it" {
        val selfId = UUID.randomUUID()
        val self = user(id = selfId)
        val auth = mockk<Authentication> { every { name } returns selfId.toString() }
        val captured = slot<User>()
        every { userService.findByIds(listOf(selfId), false) } returns listOf(self)
        every { userService.update(capture(captured)) } answers { firstArg() }

        val result =
            withAuthContext(auth) {
                controller.update(selfId, resource(id = selfId, email = self.email, promptCacheTtl = PromptCacheTtl.EXTENDED))
            }

        captured.captured.promptCacheTtl shouldBe PromptCacheTtl.EXTENDED
        result.promptCacheTtl shouldBe PromptCacheTtl.EXTENDED
        every { userService.getCurrentUser() } returns captured.captured
        controller.getMe().promptCacheTtl shouldBe PromptCacheTtl.EXTENDED
    }

    "update self can switch promptCacheTtl back to STANDARD" {
        val selfId = UUID.randomUUID()
        val self = user(id = selfId, promptCacheTtl = PromptCacheTtl.EXTENDED)
        val auth = mockk<Authentication> { every { name } returns selfId.toString() }
        val captured = slot<User>()
        every { userService.findByIds(listOf(selfId), false) } returns listOf(self)
        every { userService.update(capture(captured)) } answers { firstArg() }

        withAuthContext(auth) {
            controller.update(selfId, resource(id = selfId, email = self.email, promptCacheTtl = PromptCacheTtl.STANDARD))
        }

        captured.captured.promptCacheTtl shouldBe PromptCacheTtl.STANDARD
    }

    "update without promptCacheTtl keeps the stored value" {
        val selfId = UUID.randomUUID()
        val self = user(id = selfId, promptCacheTtl = PromptCacheTtl.EXTENDED)
        val auth = mockk<Authentication> { every { name } returns selfId.toString() }
        val captured = slot<User>()
        every { userService.findByIds(listOf(selfId), false) } returns listOf(self)
        every { userService.update(capture(captured)) } answers { firstArg() }

        val result =
            withAuthContext(auth) {
                controller.update(selfId, resource(id = selfId, email = self.email, firstname = "Renamed", promptCacheTtl = null))
            }

        captured.captured.promptCacheTtl shouldBe PromptCacheTtl.EXTENDED
        result.promptCacheTtl shouldBe PromptCacheTtl.EXTENDED
    }

    "update saves the custom words trimmed, without blanks or repeats" {
        val selfId = UUID.randomUUID()
        val self = user(id = selfId)
        val auth = mockk<Authentication> { every { name } returns selfId.toString() }
        val captured = slot<User>()
        every { userService.findByIds(listOf(selfId), false) } returns listOf(self)
        every { userService.update(capture(captured)) } answers { firstArg() }

        withAuthContext(auth) {
            controller.update(
                selfId,
                resource(id = selfId, email = self.email, customTranscriptionWords = listOf(" Acme ", "", "Acme", "  ")),
            )
        }

        captured.captured.customTranscriptionWords shouldBe listOf("Acme")
    }

    "update with an empty custom words list clears the saved list" {
        val selfId = UUID.randomUUID()
        val self = user(id = selfId, customTranscriptionWords = listOf("Acme"))
        val auth = mockk<Authentication> { every { name } returns selfId.toString() }
        val captured = slot<User>()
        every { userService.findByIds(listOf(selfId), false) } returns listOf(self)
        every { userService.update(capture(captured)) } answers { firstArg() }

        withAuthContext(auth) {
            controller.update(selfId, resource(id = selfId, email = self.email, customTranscriptionWords = emptyList()))
        }

        captured.captured.customTranscriptionWords shouldBe emptyList()
    }

    "update without custom words keeps the stored list" {
        val selfId = UUID.randomUUID()
        val self = user(id = selfId, customTranscriptionWords = listOf("Acme"))
        val auth = mockk<Authentication> { every { name } returns selfId.toString() }
        val captured = slot<User>()
        every { userService.findByIds(listOf(selfId), false) } returns listOf(self)
        every { userService.update(capture(captured)) } answers { firstArg() }

        withAuthContext(auth) {
            controller.update(selfId, resource(id = selfId, email = self.email, customTranscriptionWords = null))
        }

        captured.captured.customTranscriptionWords shouldBe listOf("Acme")
    }

    // -------------------------------------------------------------------------
    // listByExternalIds
    // -------------------------------------------------------------------------

    "listByExternalIds returns empty list immediately when input is empty" {
        controller.listByExternalIds(emptyList()) shouldBe emptyList()
    }

    "listByExternalIds returns all matching users mapped to UserDto" {
        val u1 = user(email = "alice@example.com", externalId = "alice@example.com")
        val u2 = user(email = "bob@example.com", externalId = "bob@example.com")
        every { userService.findByExternalIds(setOf("alice@example.com", "bob@example.com")) } returns listOf(u1, u2)

        val result = controller.listByExternalIds(listOf("alice@example.com", "bob@example.com"))

        result shouldBe listOf(toDto(u1), toDto(u2))
        verify(exactly = 1) { userService.findByExternalIds(setOf("alice@example.com", "bob@example.com")) }
    }

    "listByExternalIds silently omits external ids that match no user" {
        every { userService.findByExternalIds(setOf("ghost@example.com")) } returns emptyList()
        controller.listByExternalIds(listOf("ghost@example.com")) shouldBe emptyList()
    }

    "listByExternalIds deduplicates repeated external ids before querying" {
        val u = user(email = "alice@example.com", externalId = "alice@example.com")
        every { userService.findByExternalIds(setOf("alice@example.com")) } returns listOf(u)

        val result = controller.listByExternalIds(listOf("alice@example.com", "alice@example.com"))

        result shouldBe listOf(toDto(u))
        verify(exactly = 1) { userService.findByExternalIds(setOf("alice@example.com")) }
    }

    // -------------------------------------------------------------------------
    // delete (inherited from EntityController)
    // -------------------------------------------------------------------------

    "delete succeeds when user exists (admin)" {
        val adminUser = user(isAdmin = true)
        val id = UUID.randomUUID()
        every { userService.getCurrentUser() } returns adminUser
        every { userService.findById(id) } returns user(id = id)
        every { userService.delete(id) } returns true

        controller.delete(id)

        verify(exactly = 1) { userService.delete(id) }
    }

    "delete throws 404 when service returns false" {
        val adminUser = user(isAdmin = true)
        val id = UUID.randomUUID()
        every { userService.getCurrentUser() } returns adminUser
        every { userService.findById(id) } returns null
        every { userService.delete(id) } returns false

        val ex = runCatching { controller.delete(id) }.exceptionOrNull()

        (ex is ResourceNotFoundException) shouldBe true
    }
})
