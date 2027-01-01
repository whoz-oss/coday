package io.whozoss.agentos.caseFlow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.FavoriteService
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.case.AddMessageRequest
import io.whozoss.agentos.sdk.api.case.CaseMessageMode
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextProvider
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextResult
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

/**
 * The session context of a message typed in the web client: the client posts only the keys the instance lists, and the
 * server writes the identity of the sender ([MessageSessionContext]). Two levels are covered:
 *
 * - the pure functions and the builder, with and without a provider of the user context;
 * - `POST /api/cases/{id}/messages` ([CaseController.addMessage]), which is the only path that uses them, against a
 *   mocked service that captures what the runtime would receive.
 */
class MessageSessionContextUnitSpec :
    StringSpec({

        val namespaceId: UUID = UUID.randomUUID()
        val caseId: UUID = UUID.randomUUID()
        val userId: UUID = UUID.randomUUID()
        val user =
            User(
                metadata = EntityMetadata(id = userId),
                externalId = "member@example.com",
                email = "member@example.com",
                firstname = "Mia",
                lastname = "Member",
                preferredLanguage = "fr",
            )

        fun builder(
            keys: List<String> = SessionContextKeys.DEFAULT_CLIENT_KEYS,
            provider: UserContextProvider? = null,
        ) = MessageSessionContext(CaseConfigProperties(clientSessionContextKeys = keys), UserSessionContextResolver(provider))

        fun providerAnswering(result: UserContextResult) =
            mockk<UserContextProvider> { every { provideUserContext(any(), any()) } returns result }

        /** A client that posts everything it can think of. */
        val spoofed: Map<String, Any?> =
            mapOf(
                SessionContextKeys.USER_CONTEXT to mapOf(SessionContextKeys.FIRST_NAME to "Mallory", SessionContextKeys.LAST_NAME to "Forged", "role" to "boss"),
                SessionContextKeys.PREFERRED_LANGUAGE to "xx",
                SessionContextKeys.HAND_RAISE to mapOf("agentName" to "qa"),
                SessionContextKeys.FLOW_CONFIGURATION to mapOf("search" to "s"),
                "page" to "home",
            )

        // -------------------------------------------------------------------------
        // acceptClientContext
        // -------------------------------------------------------------------------

        "acceptClientContext keeps the listed keys and drops every other one" {
            val accepted = acceptClientContext(spoofed, listOf(SessionContextKeys.FLOW_CONFIGURATION))

            accepted shouldBe mapOf(SessionContextKeys.FLOW_CONFIGURATION to mapOf("search" to "s"))
        }

        "acceptClientContext lets an unlisted key through once the instance lists it" {
            val accepted = acceptClientContext(spoofed, listOf(SessionContextKeys.FLOW_CONFIGURATION, "page"))

            accepted.keys shouldBe setOf(SessionContextKeys.FLOW_CONFIGURATION, "page")
        }

        "acceptClientContext never lets a reserved key through, even if a list contained it" {
            val accepted = acceptClientContext(spoofed, SessionContextKeys.RESERVED_FOR_SERVER.toList() + "page")

            accepted shouldBe mapOf("page" to "home")
        }

        "acceptClientContext of nothing, or with an empty list, is empty" {
            acceptClientContext(null, listOf("page")) shouldBe emptyMap()
            acceptClientContext(emptyMap(), listOf("page")) shouldBe emptyMap()
            acceptClientContext(spoofed, emptyList()) shouldBe emptyMap()
        }

        "acceptClientContext ignores blanks and spaces around the listed keys" {
            acceptClientContext(mapOf("page" to 1, "other" to 2), listOf(" page ", "", "  ")) shouldBe mapOf("page" to 1)
        }

        // -------------------------------------------------------------------------
        // The properties
        // -------------------------------------------------------------------------

        "the instance accepts flowConfiguration from a client by default, and nothing else" {
            CaseConfigProperties().clientSessionContextKeys shouldBe listOf(SessionContextKeys.FLOW_CONFIGURATION)
        }

        "listing a key the server writes itself stops the startup" {
            listOf(SessionContextKeys.HAND_RAISE, SessionContextKeys.USER_CONTEXT, SessionContextKeys.PREFERRED_LANGUAGE).forEach { key ->
                shouldThrow<IllegalArgumentException> { CaseConfigProperties(clientSessionContextKeys = listOf("page", key)) }
            }
            shouldThrow<IllegalArgumentException> { CaseConfigProperties(clientSessionContextKeys = listOf(" userContext ")) }
        }

        "an empty list of keys is valid: no key is accepted" {
            CaseConfigProperties(clientSessionContextKeys = emptyList()).clientSessionContextKeys shouldBe emptyList()
        }

        // -------------------------------------------------------------------------
        // withServerIdentity
        // -------------------------------------------------------------------------

        "the server's identity replaces what the client sent, and the allowed keys stay" {
            val result = builder().forUserMessage(spoofed, user, namespaceId).shouldBeNotNull()

            result[SessionContextKeys.USER_CONTEXT] shouldBe
                mapOf(SessionContextKeys.FIRST_NAME to "Mia", SessionContextKeys.LAST_NAME to "Member")
            result[SessionContextKeys.PREFERRED_LANGUAGE] shouldBe "fr"
            result[SessionContextKeys.FLOW_CONFIGURATION] shouldBe mapOf("search" to "s")
            result shouldNotContainKey SessionContextKeys.HAND_RAISE
            result shouldNotContainKey "page"
        }

        "names come from the user record when no provider is configured" {
            val result = builder().forUserMessage(null, user, namespaceId).shouldBeNotNull()

            result shouldBe
                mapOf(
                    SessionContextKeys.USER_CONTEXT to mapOf(SessionContextKeys.FIRST_NAME to "Mia", SessionContextKeys.LAST_NAME to "Member"),
                    SessionContextKeys.PREFERRED_LANGUAGE to "fr",
                )
        }

        "a user with no name and no language gives no identity at all" {
            val anonymous = User(metadata = EntityMetadata(id = userId), externalId = "x")

            builder().forUserMessage(null, anonymous, namespaceId).shouldBeNull()
            builder().forUserMessage(mapOf("page" to "home"), anonymous, namespaceId).shouldBeNull()
        }

        "a provider adds its business context, and the user record wins for the language" {
            val provider =
                providerAnswering(
                    UserContextResult.Success(
                        mapOf(
                            "talentProfile" to "p",
                            SessionContextKeys.PREFERRED_LANGUAGE to "de",
                            SessionContextKeys.USER_CONTEXT to mapOf(SessionContextKeys.FIRST_NAME to "Mia", "team" to "blue"),
                        ),
                    ),
                )

            val result = builder(provider = provider).forUserMessage(spoofed, user, namespaceId).shouldBeNotNull()

            result["talentProfile"] shouldBe "p"
            result[SessionContextKeys.PREFERRED_LANGUAGE] shouldBe "fr"
            result[SessionContextKeys.USER_CONTEXT] shouldBe
                mapOf(SessionContextKeys.FIRST_NAME to "Mia", "team" to "blue", SessionContextKeys.LAST_NAME to "Member")
        }

        "the names of the provider are kept, those of the record fill only what it left out" {
            val provider =
                providerAnswering(
                    UserContextResult.Success(mapOf(SessionContextKeys.USER_CONTEXT to mapOf(SessionContextKeys.FIRST_NAME to "Amelia"))),
                )

            val result = builder(provider = provider).forUserMessage(null, user, namespaceId).shouldBeNotNull()

            result[SessionContextKeys.USER_CONTEXT] shouldBe
                mapOf(SessionContextKeys.FIRST_NAME to "Amelia", SessionContextKeys.LAST_NAME to "Member")
        }

        "a provider that fails leaves the identity to the user record, and the message still goes through" {
            listOf<UserContextResult>(UserContextResult.PermanentFailure("no"), UserContextResult.TransientFailure("later")).forEach { failure ->
                val result = builder(provider = providerAnswering(failure)).forUserMessage(spoofed, user, namespaceId).shouldBeNotNull()

                result[SessionContextKeys.USER_CONTEXT] shouldBe
                    mapOf(SessionContextKeys.FIRST_NAME to "Mia", SessionContextKeys.LAST_NAME to "Member")
                result shouldContainKey SessionContextKeys.FLOW_CONFIGURATION
            }
        }

        "a provider that throws is a failure too" {
            val provider = mockk<UserContextProvider> { every { provideUserContext(any(), any()) } throws IllegalStateException("boom") }

            builder(provider = provider).forUserMessage(null, user, namespaceId).shouldBeNotNull()[SessionContextKeys.PREFERRED_LANGUAGE] shouldBe "fr"
        }

        "the provider is asked for the user of the record, in the namespace of the case" {
            val provider = providerAnswering(UserContextResult.Success(null))

            builder(provider = provider).forUserMessage(null, user, namespaceId)

            verify(exactly = 1) { provider.provideUserContext("member@example.com", namespaceId) }
        }

        // -------------------------------------------------------------------------
        // POST /api/cases/{id}/messages
        // -------------------------------------------------------------------------

        class Endpoint(
            keys: List<String> = SessionContextKeys.DEFAULT_CLIENT_KEYS,
            provider: UserContextProvider? = null,
            withBuilder: Boolean = true,
        ) {
            /** What the service received as session context of the last message. */
            var received: Map<String, Any?>? = null
            val caseService =
                mockk<CaseService> {
                    every { findById(caseId, any()) } returns Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
                    every { addMessage(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                        received = arg(4)
                    }
                }
            val controller =
                CaseController(
                    caseService,
                    mockk<CaseEventService>(relaxed = true),
                    mockk(relaxed = true),
                    mockk<UserService> { every { getCurrentUser() } returns user },
                    mockk<PermissionService> { every { hasPermission(any(), EntityType.CASE, any(), any<Action>()) } returns true },
                    mockk<FavoriteService>(relaxed = true),
                    mockk<CaseReadService>(relaxed = true),
                    mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
                    mockk(relaxed = true),
                    mockk(relaxed = true),
                    if (withBuilder) builder(keys, provider) else null,
                )

            fun post(
                sessionContext: Map<String, Any?>?,
                mode: CaseMessageMode? = null,
                agentName: String? = null,
            ): Map<String, Any?>? {
                controller.addMessage(
                    caseId,
                    AddMessageRequest(content = "hello", sessionContext = sessionContext, mode = mode, agentName = agentName),
                )
                return received
            }
        }

        "a client that posts a forged identity gets the server's, whatever the mode of the message" {
            listOf(null, CaseMessageMode.HUMAN, CaseMessageMode.AGENT).forEach { mode ->
                val stored =
                    Endpoint()
                        .post(spoofed, mode, agentName = "qa".takeIf { mode == CaseMessageMode.AGENT })
                        .shouldBeNotNull()

                stored[SessionContextKeys.USER_CONTEXT] shouldBe
                    mapOf(SessionContextKeys.FIRST_NAME to "Mia", SessionContextKeys.LAST_NAME to "Member")
                stored[SessionContextKeys.PREFERRED_LANGUAGE] shouldBe "fr"
                stored shouldNotContainKey SessionContextKeys.HAND_RAISE
                stored shouldNotContainKey "page"
            }
        }

        "the recipe of a LOOP launch reaches the runtime unchanged, next to the identity" {
            val payload = mapOf("search" to mapOf("tool" to "FILES__list"), "act" to mapOf("agentName" to "worker"))
            val endpoint = Endpoint()

            val stored = endpoint.post(mapOf(SessionContextKeys.FLOW_CONFIGURATION to payload)).shouldBeNotNull()

            stored[SessionContextKeys.FLOW_CONFIGURATION] shouldBe payload
            stored shouldContainKey SessionContextKeys.USER_CONTEXT
        }

        "an unlisted key is dropped, and reaches the runtime once the instance lists it" {
            Endpoint().post(mapOf("page" to "home")).shouldBeNotNull() shouldNotContainKey "page"
            Endpoint(keys = listOf(SessionContextKeys.FLOW_CONFIGURATION, "page")).post(mapOf("page" to "home")).shouldBeNotNull()["page"] shouldBe "home"
        }

        "a message without any context gets the server's identity, and nothing else" {
            val stored = Endpoint().post(null).shouldBeNotNull()

            stored.keys shouldBe setOf(SessionContextKeys.USER_CONTEXT, SessionContextKeys.PREFERRED_LANGUAGE)
        }

        "names fall back to the user record when no provider is configured" {
            val stored = Endpoint(provider = null).post(mapOf(SessionContextKeys.USER_CONTEXT to mapOf(SessionContextKeys.FIRST_NAME to "Mallory"))).shouldBeNotNull()

            stored[SessionContextKeys.USER_CONTEXT] shouldBe
                mapOf(SessionContextKeys.FIRST_NAME to "Mia", SessionContextKeys.LAST_NAME to "Member")
        }

        "a controller built without the builder still drops everything but the default keys, and writes no identity" {
            val stored = Endpoint(withBuilder = false).post(spoofed).shouldBeNotNull()

            stored shouldBe mapOf(SessionContextKeys.FLOW_CONFIGURATION to mapOf("search" to "s"))
        }
    })

private fun <T : Any> T?.shouldBeNotNull(): T = this ?: throw AssertionError("expected a value, got null")
