package io.whozoss.agentos.authSetting

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.audit.AuditCapture
import io.whozoss.agentos.auth.ConnectionPolicy
import io.whozoss.agentos.auth.ConnectionPolicyProperties
import io.whozoss.agentos.auth.ConnectionPolicyRegistry
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

/** The audit trail of changes to the Auth Settings that a connection policy governs. */
class AuthSettingAuditUnitSpec : StringSpec({
    val admin = UUID.randomUUID()
    val policy = ConnectionPolicy(allowedAuthTypes = setOf(AuthType.OAUTH_REGISTERED),
        authorizationUrls = setOf("https://auth.example.test/auth"), tokenUrls = setOf("https://auth.example.test/token"), allowedScopes = setOf("read"))
    val governed = OAuthRegisteredAuthSetting(name = "GOOGLE", clientId = "synthetic", clientSecret = "SECRET-CLIENT",
        authorizationUrl = "https://auth.example.test/auth", tokenUrl = "https://auth.example.test/token", scopes = "read")
    val free = OAuthRegisteredAuthSetting(name = "OTHER", clientSecret = "SECRET-OTHER", tokenUrl = "https://free.example.test/token", scopes = "anything")

    fun service(repo: AuthSettingRepository): AuthSettingServiceImpl {
        val users = mockk<UserService>()
        every { users.getCurrentUser() } returns User(metadata = EntityMetadata(id = admin), externalId = "admin", email = "admin@example.test")
        val registry = ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("read" to policy)))
        return AuthSettingServiceImpl(repo, AuthSettingMergeStrategy(registry), mockk<PermissionService>(relaxed = true), users, registry)
    }

    fun repo(existing: AuthSetting? = null): AuthSettingRepository {
        val repo = mockk<AuthSettingRepository>()
        every { repo.findByNamespaceIdAndUserIdAndName(any(), any(), any()) } returns null
        every { repo.findByUserId(any()) } returns emptyList()
        every { repo.save(any()) } answers { firstArg() }
        every { repo.findByIds(any<Collection<UUID>>(), any()) } returns listOfNotNull(existing)
        every { repo.delete(any()) } returns true
        return repo
    }

    "creating, updating and deleting a governed setting are each audited, and never with a secret" {
        AuditCapture().use { capture ->
            val s = service(repo(existing = governed))
            s.create(governed)
            s.update(governed.copy(scopes = "read"))
            s.delete(governed.metadata.id)

            capture.events.filter { it.event?.startsWith("connection.authsetting.") == true }.map { it.event to it.outcome } shouldBe listOf(
                "connection.authsetting.create" to "SUCCESS", "connection.authsetting.update" to "SUCCESS", "connection.authsetting.delete" to "SUCCESS",
            )
            capture.named("connection.authsetting.create").single().fields.let {
                it["userId"] shouldBe admin.toString()
                it["authSettingName"] shouldBe "GOOGLE"
                it["authSettingId"] shouldBe governed.metadata.id.toString()
                it["policyId"] shouldBe "read"
            }
            capture.everything() shouldNotContain "SECRET"
        }
    }
    "a failed change is audited as an error and still fails" {
        AuditCapture().use { capture ->
            val failing = repo()
            every { failing.save(any()) } throws IllegalStateException("SECRET-DB")

            shouldThrow<IllegalStateException> { service(failing).create(governed) }

            capture.named("connection.authsetting.create").single().outcome shouldBe "ERROR"
            capture.everything() shouldNotContain "SECRET"
        }
    }
    "moving a setting out of its policy is audited, because it opens the perimeter" {
        AuditCapture().use { capture ->
            val moved = governed.copy(authorizationUrl = "https://free.example.test/auth", tokenUrl = "https://free.example.test/token")

            service(repo(existing = governed)).update(moved)

            capture.named("connection.authsetting.update").single().outcome shouldBe "SUCCESS"
        }
    }
    "a setting no policy governs is not audited" {
        AuditCapture().use { capture ->
            val s = service(repo(existing = free))
            s.create(free)
            s.delete(free.metadata.id)

            capture.events.filter { it.event?.startsWith("connection.authsetting.") == true }.size shouldBe 0
        }
    }
    "a conflict is refused before anything is audited" {
        AuditCapture().use { capture ->
            val conflicting = repo()
            every { conflicting.findByNamespaceIdAndUserIdAndName(any(), any(), any()) } returns governed.copy(metadata = EntityMetadata())

            shouldThrow<ConflictException> { service(conflicting).create(governed) }

            capture.named("connection.authsetting.create").size shouldBe 0
        }
    }
})
