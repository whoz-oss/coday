package io.whozoss.agentos.user

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.datatest.withData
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
        val literal = user("lit-$t", email = "O'Brien.*$t")
        val other = user("oth-$t", email = "plain$t")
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

        "fullText matches an email substring, case-sensitively" {
            val t = token()
            val hit = user("1-a-$t", email = "x.zq$t@mail.io")
            user("2-b-$t", email = "other@mail.io")

            list(body(fullText = "zq$t@")).externalIds() shouldContainExactly listOf(hit.externalId)
            count(fullText = "zq$t@") shouldBe 1
            list(body(fullText = "ZQ$t@")).externalIds() shouldContainExactly emptyList()
            count(fullText = "ZQ$t@") shouldBe 0
        }

        "fullText matches an externalId substring, prefix or the whole externalId, case-sensitively" {
            val t = token()
            val a = user("Ab-$t-1")
            val b = user("Ab-$t-2")

            list(body(fullText = "Ab-$t")).externalIds() shouldContainExactly listOf(a, b).map { it.externalId }
            list(body(fullText = a.externalId)).externalIds() shouldContainExactly listOf(a.externalId)
            list(body(fullText = a.externalId.lowercase())).externalIds() shouldContainExactly emptyList()
            list(body(fullText = "b-$t-")).externalIds() shouldContainExactly listOf(a, b).map { it.externalId }
            count(fullText = "Ab-$t") shouldBe 2
        }

        "fullText does not match first name, last name or full name" {
            val t = token()
            user("1-a-$t", firstname = "Jane$t", lastname = "Smith$t")

            listOf("Jane$t", "Smith$t", "Jane$t Smith$t").forEach { list(body(fullText = it)).externalIds() shouldContainExactly emptyList() }
            count(fullText = "Jane$t") shouldBe 0
        }

        "a user matching both externalId and email is listed once, and results stay in externalId order" {
            val t = token()
            val both = user("m-$t-b", email = "m-$t@mail.io")
            val idOnly = user("m-$t-a")
            val emailOnly = user("a-$t", email = "who-m-$t@mail.io")

            list(body(fullText = "m-$t")).externalIds() shouldContainExactly listOf(emailOnly, idOnly, both).map { it.externalId }
            count(fullText = "m-$t") shouldBe 3
        }

        withData(
            nameFn = { "the TEXT index $it exists" },
            "user_email_text_index", "user_externalId_text_index",
        ) { index ->
            driver.session().use {
                it.run("SHOW INDEXES YIELD name, type WHERE name = '$index' RETURN type").single()["type"].asString() shouldBe "TEXT"
            }
        }

        "fullText is matched literally as a bound parameter: a wildcard-looking text matches only itself" {
            val t = token()
            val (ns, literal, _) = namespaceWithPlainAndLiteralUsers(t)

            list(body(ns, fullText = ".*$t")).externalIds() shouldContainExactly listOf(literal.externalId)
        }

        withData(
            nameFn = { "fullText $it matches nothing and changes nothing" },
            "pla.n%t", "^plain%t$", "plain%t|lit-%t", "x' OR true OR u.externalId CONTAINS '", "\"}) DETACH DELETE u //", "\$fullText", "\$namespaceId",
        ) { template ->
            val t = token()
            val (ns, literal, other) = namespaceWithPlainAndLiteralUsers(t)

            list(body(ns, fullText = template.replace("%t", t))).externalIds() shouldContainExactly emptyList()
            list(body(ns)).externalIds() shouldContainExactly listOf(literal.externalId, other.externalId)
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

        "a namespace walk with fullText lists each matching member once in externalId order, a dual-link user included" {
            val t = token()
            val ns = namespace()
            val matching = listOf("fx-$t-a", "fx-$t-b", "fx-$t-c", "fx-$t-d").map { user(it) }
            matching.forEach { link(it, ns, PermissionRelation.MEMBER) }
            link(matching[1], ns, PermissionRelation.ADMIN)
            link(user("zz-$t"), ns, PermissionRelation.MEMBER)
            link(user("fx-$t-e"), namespace(), PermissionRelation.MEMBER)

            count(ns, "fx-$t") shouldBe 4
            list(body(ns, "fx-$t")).externalIds() shouldContainExactly matching.map { it.externalId }
            walk(ns, "fx-$t", limit = 2) shouldContainExactly matching.map { it.externalId }
        }

        withData(
            nameFn = { "POST /list rejects $it with 400" },
            """{ "limit": 0 }""", """{ "limit": 501 }""", """{ "next": "not-a-cursor!" }""", """{ "next": "${oldFormatCursor()}" }""",
        ) { request ->
            mockMvc.perform(post("/api/users/list").contentType(MediaType.APPLICATION_JSON).content(request)).andExpect(status().isBadRequest)
        }
    }
}
