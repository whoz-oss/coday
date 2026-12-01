package io.whozoss.agentos.user

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.security.SuperAdminCallerSpec
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.neo4j.driver.Driver
import org.neo4j.driver.Values
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.Base64
import java.util.UUID

/**
 * `POST /api/users/list` and `POST /api/users/count` against the embedded Neo4j harness, as a super-admin (the 403 is in
 * [UserControllerSelfRuleIntegrationSpec]).
 *
 * The database is shared by every spec, so each test scopes its listing to its own namespace or its own random token.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class UsersListIntegrationSpec : SuperAdminCallerSpec() {
    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var userService: UserService

    @Autowired lateinit var namespaceService: NamespaceService

    @Autowired lateinit var permissionService: PermissionService

    @Autowired lateinit var driver: Driver

    @Autowired lateinit var objectMapper: ObjectMapper

    private fun oldFormatCursor() = Base64.getUrlEncoder().withoutPadding().encodeToString("after:5:u-1".toByteArray())

    private fun token() = UUID.randomUUID().toString().take(8)

    private fun namespace() =
        namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "ns", externalId = "ns-${UUID.randomUUID()}"))

    private fun user(
        externalId: String,
        email: String = "",
        firstname: String? = null,
        lastname: String? = null,
    ) = userService.create(User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = externalId, email = email, firstname = firstname, lastname = lastname))

    private fun link(
        user: User,
        namespace: Namespace,
        relation: PermissionRelation,
    ) = permissionService.grantPermission(user.id.toString(), EntityType.NAMESPACE, namespace.id.toString(), relation)

    private fun list(body: String): JsonNode =
        objectMapper.readTree(
            mockMvc
                .perform(post("/api/users/list").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk)
                .andReturn()
                .response.contentAsString,
        )

    private fun JsonNode.externalIds() = this["data"].map { it["externalId"].asText() }

    private fun JsonNode.next() = this["metadata"]["next"].takeUnless { it.isNull }?.asText()

    private fun filters(
        namespace: Namespace? = null,
        fullText: String? = null,
    ) = listOfNotNull(
        namespace?.let { "\"namespaceId\": \"${it.id}\"" },
        fullText?.let { "\"fullText\": ${objectMapper.writeValueAsString(it)}" },
    ).joinToString(prefix = "{ ", postfix = " }")

    private fun body(
        namespace: Namespace? = null,
        fullText: String? = null,
        limit: Int? = null,
        next: String? = null,
    ) = listOfNotNull(
        limit?.let { "\"limit\": $it" },
        next?.let { "\"next\": \"$it\"" },
        "\"filters\": ${filters(namespace, fullText)}",
    ).joinToString(prefix = "{ ", postfix = " }")

    private fun count(
        namespace: Namespace? = null,
        fullText: String? = null,
    ): Int =
        objectMapper
            .readTree(
                mockMvc
                    .perform(post("/api/users/count").contentType(MediaType.APPLICATION_JSON).content(filters(namespace, fullText)))
                    .andExpect(status().isOk)
                    .andReturn()
                    .response.contentAsString,
            )["totalCount"]
            .asInt()

    private fun walk(
        namespace: Namespace? = null,
        fullText: String? = null,
        limit: Int = 3,
    ): List<String> {
        val maxPages = count(namespace, fullText) / limit + 2
        val pages =
            generateSequence(list(body(namespace, fullText, limit))) { page ->
                page.next()?.let { list(body(namespace, fullText, limit, it)) }
            }.take(maxPages).toList()
        pages.last().next() shouldBe null
        return pages.flatMap { it.externalIds() }
    }

    private fun namespaceWithPlainAndLiteralUsers(t: String): Triple<Namespace, User, User> {
        val ns = namespace()
        val literal = user("lit-$t", lastname = "O'Brien.*$t")
        val other = user("oth-$t", lastname = "plain$t")
        link(literal, ns, PermissionRelation.MEMBER)
        link(other, ns, PermissionRelation.MEMBER)
        return Triple(ns, literal, other)
    }

    init {
        "walks a namespace's direct ADMIN and MEMBER users page by page, listing a dual-link user once and skipping removed users" {
            val t = token()
            val ns = namespace()
            val users = (0 until 8).map { user("u$it-$t") }
            users.forEachIndexed { i, u -> link(u, ns, if (i % 3 == 0) PermissionRelation.ADMIN else PermissionRelation.MEMBER) }
            driver.session().use {
                it.run("MATCH (u:User {externalId: \$e}), (n:Namespace {id: \$n}) MERGE (u)-[:ADMIN]->(n) MERGE (u)-[:MEMBER]->(n)", Values.parameters("e", users[1].externalId, "n", ns.id.toString()))
            }
            link(user("outsider-$t"), namespace(), PermissionRelation.MEMBER)
            userService.delete(users[4].id)
            val ids = users.map { it.externalId }

            val first = list(body(ns, limit = 3))
            userService.delete(users[0].id) // behind the cursor: must not shift the next page
            val middle = list(body(ns, limit = 3, next = first.next()))
            val last = list(body(ns, limit = 3, next = middle.next()))

            first.externalIds() shouldContainExactly listOf(ids[0], ids[1], ids[2])
            middle.externalIds() shouldContainExactly listOf(ids[3], ids[5], ids[6])
            last.externalIds() shouldContainExactly listOf(ids[7])
            listOf(last.next() == null, first.next() != null) shouldContainExactly listOf(true, true)
            count(ns) shouldBe 6 // users[0] was removed after the first page, users[4] before it
            walk(ns) shouldContainExactly listOf(ids[1], ids[2], ids[3], ids[5], ids[6], ids[7])
        }

        "the default view, with no filter, walks every page in ascending order, listing each seeded user once in order, and ends" {
            val prefix = "dflt-${token()}-"
            val ids = (0 until 7).map { user("$prefix$it").externalId }

            val seen = walk()

            seen.filter { it.startsWith(prefix) } shouldContainExactly ids
            seen.size shouldBe count()
        }

        "a user holding both an ADMIN and a MEMBER link is counted once, a removed user not at all" {
            val ns = namespace()
            val dual = user("dual-${token()}")
            val removedUser = user("gone-${token()}")
            link(dual, ns, PermissionRelation.ADMIN)
            link(dual, ns, PermissionRelation.MEMBER)
            link(removedUser, ns, PermissionRelation.MEMBER)
            link(user("plain-${token()}"), ns, PermissionRelation.MEMBER)
            userService.delete(removedUser.id)

            count(ns) shouldBe 2
            walk(ns).size shouldBe 2
        }

        "a removed namespace gives an empty page and a zero count" {
            val removedNamespace = namespace()
            link(user("member-${token()}"), removedNamespace, PermissionRelation.MEMBER)
            namespaceService.delete(removedNamespace.id)

            list(body(removedNamespace)).let { listOf(it.externalIds(), it.next()) } shouldContainExactly listOf(emptyList<String>(), null)
            count(removedNamespace) shouldBe 0
        }

        "an unknown namespace gives an empty page and a zero count" {
            val unknown = Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "unknown")

            list(body(unknown)).let { listOf(it.externalIds(), it.next()) } shouldContainExactly listOf(emptyList<String>(), null)
            count(unknown) shouldBe 0
        }

        "fullText matches email, externalId, firstname and lastname case-insensitively, whatever the null name properties" {
            val t = token()
            val a = user("1-a-$t", email = "Zq$t@mail.io") // names stay null: a null must not break the OR chain
            val b = user("2-ZQ$t")
            val c = user("3-c-$t", firstname = "xZq$t")
            val d = user("4-d-$t", lastname = "Zq$t y")
            user("5-f-$t", email = "other@mail.io")

            val page = list(body(fullText = "zQ$t"))

            page.externalIds() shouldContainExactly listOf(a, b, c, d).map { it.externalId }
            count(fullText = "zQ$t") shouldBe 4
        }

        "fullText spanning first and last name matches the full name in both orders, and the single fields still match" {
            val t = token()
            val full = user("1-a-$t", firstname = "Jane$t", lastname = "Smith")
            val firstOnly = user("2-b-$t", firstname = "Jane$t") // a null name must not leave a stray space in the full name
            val otherLast = user("3-c-$t", firstname = "Jane$t", lastname = "Doe")
            user("4-d-$t", lastname = "Smith$t")

            val fullName = list(body(fullText = "jane$t smith"))

            fullName.externalIds() shouldContainExactly listOf(full.externalId)
            count(fullText = "jane$t smith") shouldBe 1
            list(body(fullText = "SMITH JANE$t")).externalIds() shouldContainExactly listOf(full.externalId)
            list(body(fullText = "e$t sm")).externalIds() shouldContainExactly listOf(full.externalId)
            list(body(fullText = "Jane$t")).externalIds() shouldContainExactly listOf(full, firstOnly, otherLast).map { it.externalId }
            list(body(fullText = "jane$t  smith")).externalIds() shouldContainExactly emptyList()
        }

        "fullText is matched literally as a bound parameter: a wildcard-looking text matches only itself" {
            val t = token()
            val (ns, literal, _) = namespaceWithPlainAndLiteralUsers(t)

            list(body(ns, fullText = ".*$t")).externalIds() shouldContainExactly listOf(literal.externalId)
        }

        listOf("pla.n%t", "^plain%t$", "plain%t|lit-%t", "x' OR true OR u.externalId CONTAINS '", "\"}) DETACH DELETE u //", "\$fullText", "\$namespaceId").forEach { template ->
            "fullText $template matches nothing and changes nothing" {
                val t = token()
                val (ns, literal, other) = namespaceWithPlainAndLiteralUsers(t)

                list(body(ns, fullText = template.replace("%t", t))).externalIds() shouldContainExactly emptyList()
                list(body(ns)).externalIds() shouldContainExactly listOf(literal.externalId, other.externalId)
            }
        }

        "a blank fullText applies no filter and namespaceId and fullText apply together, counts included" {
            val t = token()
            val ns = namespace()
            val hit = user("ab-$t")
            val miss = user("zz-$t")
            link(hit, ns, PermissionRelation.ADMIN)
            link(miss, ns, PermissionRelation.MEMBER)
            link(user("ab2-$t"), namespace(), PermissionRelation.MEMBER)

            list(body(ns, fullText = "  ")).externalIds() shouldContainExactly listOf(hit.externalId, miss.externalId)
            val both = list(body(ns, fullText = "ab-$t"))
            both.externalIds() shouldContainExactly listOf(hit.externalId)
            count(ns, "ab-$t") shouldBe 1
            count(ns, "  ") shouldBe 2
        }

        listOf("""{ "limit": 0 }""", """{ "limit": 501 }""", """{ "next": "not-a-cursor!" }""", """{ "next": "${oldFormatCursor()}" }""").forEach { request ->
            "POST /list rejects $request with 400" {
                mockMvc.perform(post("/api/users/list").contentType(MediaType.APPLICATION_JSON).content(request)).andExpect(status().isBadRequest)
            }
        }
    }
}
