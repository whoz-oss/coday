package io.whozoss.agentos.skill

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.mockk.every
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.plugin.filesystem.FilesystemEntityKind
import io.whozoss.agentos.plugin.filesystem.filesystemEntityId
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserRepository
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID
import kotlin.io.path.writeText

/**
 * Permission-integration test for [SkillController].
 *
 * Exercises the real [PermissionService] backed by the embedded Neo4j harness:
 *   HTTP request → [AgentOsAuthenticationFilter] → [AgentOsPermissionEvaluator]
 *   → [PermissionServiceImpl] → [Neo4jPermissionRepository] → Neo4j
 *
 * Verifies:
 * - EntityType.SKILL is wired into isNamespaceChildEntity and PLATFORM_SCOPABLE_ENTITY_TYPES.
 * - Non-superadmin namespace admin can create, list by parent, get by ID, and update skills.
 * - Non-superadmin namespace member can list and get by ID, but cannot create, update, or delete.
 * - Any authenticated user can list and get platform-level skills.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class SkillControllerPermissionIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var skillService: SkillService
    @Autowired lateinit var namespaceService: NamespaceService
    @Autowired lateinit var permissionService: PermissionService
    @Autowired lateinit var userRepository: UserRepository

    @MockkBean(relaxed = true) lateinit var userService: UserService

    private lateinit var alice: User
    private lateinit var bob: User
    private lateinit var admin: User
    private lateinit var namespace: Namespace

    init {
        beforeEach {
            val aliceId = UUID.randomUUID()
            alice = User(
                metadata = EntityMetadata(id = aliceId),
                externalId = "alice-${aliceId}@example.com",
                email = "alice-${aliceId}@example.com",
                isAdmin = false,
            )

            val bobId = UUID.randomUUID()
            bob = User(
                metadata = EntityMetadata(id = bobId),
                externalId = "bob-${bobId}@example.com",
                email = "bob-${bobId}@example.com",
                isAdmin = false,
            )

            val adminId = UUID.randomUUID()
            admin = User(
                metadata = EntityMetadata(id = adminId),
                externalId = "admin-${adminId}@example.com",
                email = "admin-${adminId}@example.com",
                isAdmin = true,
            )

            userRepository.save(alice)
            userRepository.save(bob)
            userRepository.save(admin)

            every { userService.getCurrentUser() } returns alice
            every { userService.findById(aliceId) } returns alice
            every { userService.findById(bobId) } returns bob
            every { userService.findById(adminId) } returns admin

            namespace = namespaceService.create(
                Namespace(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    externalId = "test-ns-${UUID.randomUUID()}",
                    name = "Test Namespace",
                ),
            )
        }

        // -------------------------------------------------------------------------
        // POST /api/skills — create
        // -------------------------------------------------------------------------

        "POST returns 201 for namespace ADMIN (WRITE on namespace)" {
            permissionService.grantPermission(
                alice.id.toString(),
                EntityType.NAMESPACE,
                namespace.id.toString(),
                PermissionRelation.ADMIN,
            )

            val name = "skill-admin-${UUID.randomUUID()}"
            mockMvc.perform(
                post("/api/skills")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        """
                        {
                            "namespaceId": "${namespace.id}",
                            "name": "$name",
                            "description": "desc",
                            "body": "body"
                        }
                        """.trimIndent(),
                    ),
            ).andExpect(status().isCreated)
                .andExpect(jsonPath("$.name").value(name))
                .andExpect(jsonPath("$.namespaceId").value(namespace.id.toString()))
        }

        "POST returns 403 for namespace MEMBER (READ only, WRITE required for namespace-scoped create)" {
            permissionService.grantPermission(
                alice.id.toString(),
                EntityType.NAMESPACE,
                namespace.id.toString(),
                PermissionRelation.MEMBER,
            )

            mockMvc.perform(
                post("/api/skills")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        """
                        {
                            "namespaceId": "${namespace.id}",
                            "name": "blocked-${UUID.randomUUID()}",
                            "description": "desc",
                            "body": "body"
                        }
                        """.trimIndent(),
                    ),
            ).andExpect(status().isForbidden)
        }

        // -------------------------------------------------------------------------
        // GET /api/skills/by-parentId/{parentId} — list
        // -------------------------------------------------------------------------

        "GET /by-parentId returns 200 with skills for namespace ADMIN" {
            permissionService.grantPermission(
                alice.id.toString(),
                EntityType.NAMESPACE,
                namespace.id.toString(),
                PermissionRelation.ADMIN,
            )

            val skill = skillService.create(
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespace.id,
                    name = "ns-skill-${UUID.randomUUID()}",
                    description = "desc",
                    body = "body",
                ),
            )

            mockMvc.perform(get("/api/skills/by-parentId/${namespace.id}"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$[?(@.name == '${skill.name}')]").exists())
        }

        "GET /by-parentId returns 200 with skills for namespace MEMBER" {
            permissionService.grantPermission(
                alice.id.toString(),
                EntityType.NAMESPACE,
                namespace.id.toString(),
                PermissionRelation.MEMBER,
            )

            val skill = skillService.create(
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespace.id,
                    name = "member-skill-${UUID.randomUUID()}",
                    description = "desc",
                    body = "body",
                ),
            )

            mockMvc.perform(get("/api/skills/by-parentId/${namespace.id}"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$[?(@.name == '${skill.name}')]").exists())
        }

        // -------------------------------------------------------------------------
        // GET /api/skills/{id} — get by ID
        // -------------------------------------------------------------------------

        "GET /{id} returns 200 for namespace ADMIN (transitive READ via Namespace.ADMIN)" {
            permissionService.grantPermission(
                alice.id.toString(),
                EntityType.NAMESPACE,
                namespace.id.toString(),
                PermissionRelation.ADMIN,
            )

            val skill = skillService.create(
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespace.id,
                    name = "admin-get-${UUID.randomUUID()}",
                    description = "desc",
                    body = "body",
                ),
            )

            mockMvc.perform(get("/api/skills/${skill.id}"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.id").value(skill.id.toString()))
                .andExpect(jsonPath("$.name").value(skill.name))
        }

        "GET /{id} returns 200 for namespace MEMBER (transitive READ via Namespace.MEMBER)" {
            permissionService.grantPermission(
                alice.id.toString(),
                EntityType.NAMESPACE,
                namespace.id.toString(),
                PermissionRelation.MEMBER,
            )

            val skill = skillService.create(
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespace.id,
                    name = "member-get-${UUID.randomUUID()}",
                    description = "desc",
                    body = "body",
                ),
            )

            mockMvc.perform(get("/api/skills/${skill.id}"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.id").value(skill.id.toString()))
                .andExpect(jsonPath("$.name").value(skill.name))
        }

        "GET /{id} returns 404 for user with no namespace permission (hidden via @HideOnAccessDenied)" {
            val skill = skillService.create(
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespace.id,
                    name = "hidden-${UUID.randomUUID()}",
                    description = "desc",
                    body = "body",
                ),
            )

            mockMvc.perform(get("/api/skills/${skill.id}"))
                .andExpect(status().isNotFound)
        }

        // -------------------------------------------------------------------------
        // PUT /api/skills/{id} — update
        // -------------------------------------------------------------------------

        "PUT /{id} returns 200 for namespace ADMIN (transitive WRITE via Namespace.ADMIN)" {
            permissionService.grantPermission(
                alice.id.toString(),
                EntityType.NAMESPACE,
                namespace.id.toString(),
                PermissionRelation.ADMIN,
            )

            val skill = skillService.create(
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespace.id,
                    name = "admin-put-${UUID.randomUUID()}",
                    description = "desc",
                    body = "body",
                ),
            )

            val updatedName = "updated-${UUID.randomUUID()}"
            mockMvc.perform(
                put("/api/skills/${skill.id}")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        """
                        {
                            "id": "${skill.id}",
                            "namespaceId": "${namespace.id}",
                            "name": "$updatedName",
                            "description": "updated desc",
                            "body": "updated body"
                        }
                        """.trimIndent(),
                    ),
            ).andExpect(status().isOk)
                .andExpect(jsonPath("$.name").value(updatedName))
                .andExpect(jsonPath("$.description").value("updated desc"))
        }

        "PUT /{id} returns 404 for namespace MEMBER (READ only, WRITE denied — hidden via @HideOnAccessDenied)" {
            permissionService.grantPermission(
                alice.id.toString(),
                EntityType.NAMESPACE,
                namespace.id.toString(),
                PermissionRelation.MEMBER,
            )

            val skill = skillService.create(
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespace.id,
                    name = "member-put-${UUID.randomUUID()}",
                    description = "desc",
                    body = "body",
                ),
            )

            mockMvc.perform(
                put("/api/skills/${skill.id}")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        """
                        {
                            "id": "${skill.id}",
                            "namespaceId": "${namespace.id}",
                            "name": "blocked-update",
                            "description": "desc",
                            "body": "body"
                        }
                        """.trimIndent(),
                    ),
            ).andExpect(status().isNotFound)
        }

        // -------------------------------------------------------------------------
        // Platform skill endpoints — list and GET by ID for authenticated non-admin
        // -------------------------------------------------------------------------

        "GET /platform returns 200 for authenticated non-admin" {
            every { userService.getCurrentUser() } returns admin
            val platformSkill = skillService.create(
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = null,
                    name = "platform-${UUID.randomUUID()}",
                    description = "platform desc",
                    body = "platform body",
                ),
            )

            every { userService.getCurrentUser() } returns alice

            mockMvc.perform(get("/api/skills/platform"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$[?(@.name == '${platformSkill.name}')]").exists())
        }

        "GET /{id} returns 200 for platform skill for authenticated non-admin" {
            every { userService.getCurrentUser() } returns admin
            val platformSkill = skillService.create(
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = null,
                    name = "platform-get-${UUID.randomUUID()}",
                    description = "platform desc",
                    body = "platform body",
                ),
            )

            every { userService.getCurrentUser() } returns alice

            mockMvc.perform(get("/api/skills/${platformSkill.id}"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.id").value(platformSkill.id.toString()))
                .andExpect(jsonPath("$.name").value(platformSkill.name))
        }

        // -------------------------------------------------------------------------
        // Filesystem-backed skills — permission check must not 404 for valid namespace members
        // (regression: filesystem skills have no Neo4j node, so a naive Skill-entity
        // permission lookup always fails for them).
        // -------------------------------------------------------------------------

        "GET /{id} returns 200 for a REAL filesystem-backed skill for non-superadmin namespace admin" {
            val configRoot = java.nio.file.Files.createTempDirectory("skill-fs-permission-test")
            val skillDir = configRoot.resolve("skills").resolve("fs-review").also { java.nio.file.Files.createDirectories(it) }
            skillDir.resolve("SKILL.md").writeText(
                """
                ---
                name: fs-review
                description: Filesystem-backed review skill
                ---
                Body content
                """.trimIndent(),
            )

            val fsNamespace = namespaceService.create(
                Namespace(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    externalId = "test-fs-ns-${UUID.randomUUID()}",
                    name = "FS Namespace",
                    configPath = configRoot.toString(),
                ),
            )

            permissionService.grantPermission(
                alice.id.toString(),
                EntityType.NAMESPACE,
                fsNamespace.id.toString(),
                PermissionRelation.ADMIN,
            )

            val fsSkillId = filesystemEntityId(FilesystemEntityKind.SKILL, fsNamespace.id, "fs-review")

            mockMvc.perform(get("/api/skills/$fsSkillId"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.id").value(fsSkillId.toString()))
                .andExpect(jsonPath("$.name").value("fs-review"))
        }

        "POST /by-ids contains a REAL filesystem-backed skill for non-superadmin namespace admin" {
            val configRoot = java.nio.file.Files.createTempDirectory("skill-fs-permission-test-byids")
            val skillDir = configRoot.resolve("skills").resolve("fs-byids").also { java.nio.file.Files.createDirectories(it) }
            skillDir.resolve("SKILL.md").writeText(
                """
                ---
                name: fs-byids
                description: Filesystem-backed by-ids skill
                ---
                Body content
                """.trimIndent(),
            )

            val fsNamespace = namespaceService.create(
                Namespace(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    externalId = "test-fs-ns-byids-${UUID.randomUUID()}",
                    name = "FS Namespace ByIds",
                    configPath = configRoot.toString(),
                ),
            )

            permissionService.grantPermission(
                alice.id.toString(),
                EntityType.NAMESPACE,
                fsNamespace.id.toString(),
                PermissionRelation.ADMIN,
            )

            val fsSkillId = filesystemEntityId(FilesystemEntityKind.SKILL, fsNamespace.id, "fs-byids")

            mockMvc.perform(
                post("/api/skills/by-ids")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"ids": ["$fsSkillId"], "withRemoved": false}"""),
            ).andExpect(status().isOk)
                .andExpect(jsonPath("$[?(@.id == '$fsSkillId')]").exists())
        }

        "GET /{id} returns 404 for a REAL filesystem-backed skill for a foreign-namespace user" {
            val configRoot = java.nio.file.Files.createTempDirectory("skill-fs-permission-test-foreign")
            val skillDir = configRoot.resolve("skills").resolve("fs-foreign").also { java.nio.file.Files.createDirectories(it) }
            skillDir.resolve("SKILL.md").writeText(
                """
                ---
                name: fs-foreign
                description: Filesystem-backed skill in a foreign namespace
                ---
                Body content
                """.trimIndent(),
            )

            val fsNamespace = namespaceService.create(
                Namespace(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    externalId = "test-fs-ns-foreign-${UUID.randomUUID()}",
                    name = "FS Namespace Foreign",
                    configPath = configRoot.toString(),
                ),
            )
            // No permission granted to alice on fsNamespace — alice is a foreign user here.

            val fsSkillId = filesystemEntityId(FilesystemEntityKind.SKILL, fsNamespace.id, "fs-foreign")

            mockMvc.perform(get("/api/skills/$fsSkillId"))
                .andExpect(status().isNotFound)
        }

        // -------------------------------------------------------------------------
        // Writes on filesystem-backed skills — the canMutateFilesystemBacked SpEL fallback must let the
        // request through to SkillService's informative 400 instead of being masked as a 404 by
        // @HideOnAccessDenied, while staying non-widening for persisted skills.
        // -------------------------------------------------------------------------

        "PUT /{id} returns 400 read-only for a REAL filesystem-backed skill for namespace ADMIN" {
            val fsSkillId = createFilesystemSkill("fs-put", grantTo = alice, relation = PermissionRelation.ADMIN)

            mockMvc.perform(
                put("/api/skills/$fsSkillId")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        """
                        {
                            "id": "$fsSkillId",
                            "name": "fs-put",
                            "description": "attempted update",
                            "body": "attempted body"
                        }
                        """.trimIndent(),
                    ),
            ).andExpect(status().isBadRequest)
        }

        "DELETE /{id} returns 400 read-only for a REAL filesystem-backed skill for namespace ADMIN" {
            val fsSkillId = createFilesystemSkill("fs-delete", grantTo = alice, relation = PermissionRelation.ADMIN)

            mockMvc.perform(delete("/api/skills/$fsSkillId"))
                .andExpect(status().isBadRequest)
        }

        "PUT /{id} returns 404 for a REAL filesystem-backed skill for namespace MEMBER (WRITE required)" {
            val fsSkillId = createFilesystemSkill("fs-put-member", grantTo = alice, relation = PermissionRelation.MEMBER)

            mockMvc.perform(
                put("/api/skills/$fsSkillId")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        """
                        {
                            "id": "$fsSkillId",
                            "name": "fs-put-member",
                            "description": "attempted update",
                            "body": "attempted body"
                        }
                        """.trimIndent(),
                    ),
            ).andExpect(status().isNotFound)
        }

        "PUT /{id} returns 404 for a REAL filesystem-backed skill for a foreign-namespace user" {
            val fsSkillId = createFilesystemSkill("fs-put-foreign", grantTo = null, relation = null)

            mockMvc.perform(
                put("/api/skills/$fsSkillId")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        """
                        {
                            "id": "$fsSkillId",
                            "name": "fs-put-foreign",
                            "description": "attempted update",
                            "body": "attempted body"
                        }
                        """.trimIndent(),
                    ),
            ).andExpect(status().isNotFound)
        }

        // -------------------------------------------------------------------------
        // GET /api/skills/{id}/export — requires READ on the skill (same gate as GET /{id}), so a namespace
        // MEMBER can export, filesystem-backed and platform skills included.
        // -------------------------------------------------------------------------

        "GET /{id}/export returns 200 for namespace ADMIN on a persisted namespace skill" {
            permissionService.grantPermission(
                alice.id.toString(),
                EntityType.NAMESPACE,
                namespace.id.toString(),
                PermissionRelation.ADMIN,
            )

            val skill = skillService.create(
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespace.id,
                    name = "admin-export-${UUID.randomUUID()}",
                    description = "desc",
                    body = "body",
                ),
            )

            mockMvc.perform(get("/api/skills/${skill.id}/export").accept(MediaType.APPLICATION_YAML))
                .andExpect(status().isOk)
        }

        "GET /{id}/export returns 200 for namespace MEMBER on a persisted namespace skill (transitive READ via Namespace.MEMBER)" {
            permissionService.grantPermission(
                alice.id.toString(),
                EntityType.NAMESPACE,
                namespace.id.toString(),
                PermissionRelation.MEMBER,
            )

            val skill = skillService.create(
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespace.id,
                    name = "member-export-${UUID.randomUUID()}",
                    description = "desc",
                    body = "body",
                ),
            )

            mockMvc.perform(get("/api/skills/${skill.id}/export").accept(MediaType.APPLICATION_YAML))
                .andExpect(status().isOk)
        }

        "GET /{id}/export returns 200 for namespace MEMBER on a REAL filesystem-backed skill" {
            val fsSkillId = createFilesystemSkill("fs-export", grantTo = alice, relation = PermissionRelation.MEMBER)

            mockMvc.perform(get("/api/skills/$fsSkillId/export").accept(MediaType.APPLICATION_YAML))
                .andExpect(status().isOk)
        }

        "GET /{id}/export returns 200 for authenticated non-admin on a platform skill" {
            every { userService.getCurrentUser() } returns admin
            val platformSkill = skillService.create(
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = null,
                    name = "platform-export-${UUID.randomUUID()}",
                    description = "platform desc",
                    body = "platform body",
                ),
            )

            every { userService.getCurrentUser() } returns alice

            mockMvc.perform(get("/api/skills/${platformSkill.id}/export").accept(MediaType.APPLICATION_YAML))
                .andExpect(status().isOk)
        }

        "GET /{id}/export returns 404 for a user with no namespace permission (hidden via @HideOnAccessDenied)" {
            val skill = skillService.create(
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespace.id,
                    name = "hidden-export-${UUID.randomUUID()}",
                    description = "desc",
                    body = "body",
                ),
            )

            mockMvc.perform(get("/api/skills/${skill.id}/export").accept(MediaType.APPLICATION_YAML))
                .andExpect(status().isNotFound)

            val fsSkillId = createFilesystemSkill("fs-export-hidden", grantTo = null, relation = null)

            mockMvc.perform(get("/api/skills/$fsSkillId/export").accept(MediaType.APPLICATION_YAML))
                .andExpect(status().isNotFound)
        }

        // -------------------------------------------------------------------------
        // GET /api/skills/effective
        // -------------------------------------------------------------------------

        "GET /effective returns 200 for namespace MEMBER" {
            permissionService.grantPermission(
                alice.id.toString(),
                EntityType.NAMESPACE,
                namespace.id.toString(),
                PermissionRelation.MEMBER,
            )

            val name = "effective-member-${UUID.randomUUID()}"
            skillService.create(
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespace.id,
                    name = name,
                    description = "desc",
                    body = "body",
                ),
            )

            performEffective(namespace.id)
                .andExpect(status().isOk)
                .andExpect(jsonPath("$[?(@.name == '$name')]", org.hamcrest.Matchers.hasSize<Any>(1)))
        }

        "GET /effective returns 403 for a user with no namespace permission" {
            performEffective(namespace.id)
                .andExpect(status().isForbidden)
        }
    }

    /**
     * `GET /api/skills/effective` is a `suspend` handler: Spring MVC starts it on the initial
     * dispatch and completes it on the async one, so both the status and the body must be asserted
     * on the dispatched result — including an `AccessDeniedException` raised by `@PreAuthorize`.
     */
    private fun performEffective(namespaceId: UUID): ResultActions {
        val started =
            mockMvc
                .perform(get("/api/skills/effective").param("namespaceId", namespaceId.toString()))
                .andExpect(request().asyncStarted())
                .andReturn()
        return mockMvc.perform(asyncDispatch(started))
    }

    /**
     * Writes a real `SKILL.md` in a fresh namespace's configPath and returns the deterministic id
     * the filesystem decorator will assign it, optionally granting [grantTo] a [relation] on that
     * namespace.
     */
    private fun createFilesystemSkill(
        skillName: String,
        grantTo: User?,
        relation: PermissionRelation?,
    ): UUID {
        val configRoot = java.nio.file.Files.createTempDirectory("skill-fs-write-test")
        val skillDir = configRoot.resolve("skills").resolve(skillName)
        java.nio.file.Files.createDirectories(skillDir)
        skillDir.resolve("SKILL.md").writeText(
            """
            ---
            name: $skillName
            description: Filesystem-backed skill for write-path tests
            ---
            Body content
            """.trimIndent(),
        )

        val fsNamespace = namespaceService.create(
            Namespace(
                metadata = EntityMetadata(id = UUID.randomUUID()),
                externalId = "test-fs-ns-$skillName-${UUID.randomUUID()}",
                name = "FS Namespace $skillName",
                configPath = configRoot.toString(),
            ),
        )

        if (grantTo != null && relation != null) {
            permissionService.grantPermission(
                grantTo.id.toString(),
                EntityType.NAMESPACE,
                fsNamespace.id.toString(),
                relation,
            )
        }

        return filesystemEntityId(FilesystemEntityKind.SKILL, fsNamespace.id, skillName)
    }
}
