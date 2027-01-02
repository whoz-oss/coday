package io.whozoss.agentos.confirmation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseConfigProperties
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegation
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegationMode
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegationMode.ALLOW
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegationMode.DISALLOW
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegationMode.PER_CASE
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.util.UUID

/**
 * The truth table of [ConfirmationAuthority]: who may answer a tool confirmation, by mode, by who answers, by tool
 * and by kind of credential, with the platform default standing in for a namespace that sets nothing.
 */
class ConfirmationAuthorityUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val principal = UUID.randomUUID()
        val admin = UUID.randomUUID()
        val member = UUID.randomUUID()
        val caseId = UUID.randomUUID()

        val permissions =
            mockk<PermissionService> {
                every { hasPermission(any(), EntityType.CASE, caseId.toString(), Action.WRITE) } answers {
                    firstArg<String>() == admin.toString() || firstArg<String>() == principal.toString()
                }
            }

        fun authority(platformDefault: ConfirmationDelegationMode = DISALLOW) =
            ConfirmationAuthority(CaseConfigProperties(confirmationDelegationDefault = platformDefault), permissions)

        fun namespace(delegation: ConfirmationDelegation?) =
            Namespace(metadata = EntityMetadata(id = namespaceId), name = "ns", confirmationDelegation = delegation)

        fun case(delegation: ConfirmationDelegation? = null) =
            Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId, confirmationDelegation = delegation)

        fun pending(
            tool: String,
            personal: Boolean = false,
        ) = PendingConfirmationEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            toolRequestId = "r",
            toolName = tool,
            inputJson = "{}",
            principalUserId = principal,
            personalCredential = personal,
        )

        fun allowed(decision: ConfirmationAuthority.Decision) = decision == ConfirmationAuthority.Decision.Allowed

        "the principal always answers, whatever the mode" {
            listOf(DISALLOW, ALLOW, PER_CASE).forEach { mode ->
                allowed(
                    authority().mayAnswer(principal, pending("GITHUB__push"), case(), namespace(ConfirmationDelegation(mode))),
                ) shouldBe true
            }
        }

        "DISALLOW: a case admin is refused, and the refusal names the setting" {
            val decision = authority().mayAnswer(admin, pending("GITHUB__push"), case(), namespace(ConfirmationDelegation(DISALLOW)))
            decision.shouldBeInstanceOf<ConfirmationAuthority.Decision.Refused>().reason shouldContain "confirmationDelegation"
        }

        "a member who is not a case admin is refused even when the namespace allows delegation" {
            allowed(authority().mayAnswer(member, pending("GITHUB__push"), case(), namespace(ConfirmationDelegation(ALLOW)))) shouldBe false
        }

        "ALLOW with no tool list: a case admin answers for any shared-credential tool" {
            allowed(authority().mayAnswer(admin, pending("FILES__writeFile"), case(), namespace(ConfirmationDelegation(ALLOW)))) shouldBe true
        }

        "ALLOW: a wildcard covers the tools of its integration, an exact name covers one tool, others are refused" {
            val ns = namespace(ConfirmationDelegation(ALLOW, listOf("GITHUB__*", "FILES__writeFile")))
            allowed(authority().mayAnswer(admin, pending("GITHUB__push"), case(), ns)) shouldBe true
            allowed(authority().mayAnswer(admin, pending("FILES__writeFile"), case(), ns)) shouldBe true
            allowed(authority().mayAnswer(admin, pending("FILES__remove"), case(), ns)) shouldBe false
            allowed(authority().mayAnswer(admin, pending("JIRA__create"), case(), ns)) shouldBe false
        }

        "a wildcard does not cover a tool of another integration that merely shares a prefix" {
            val ns = namespace(ConfirmationDelegation(ALLOW, listOf("GIT__*")))
            allowed(authority().mayAnswer(admin, pending("GITHUB__push"), case(), ns)) shouldBe false
        }

        "personal account: a wildcard does not cover the tool, and neither does an empty list" {
            val wildcard = namespace(ConfirmationDelegation(ALLOW, listOf("GOOGLE__*")))
            val empty = namespace(ConfirmationDelegation(ALLOW))
            val tool = "GOOGLE__gmail_draft_create"
            allowed(authority().mayAnswer(admin, pending(tool, personal = true), case(), wildcard)) shouldBe false
            allowed(authority().mayAnswer(admin, pending(tool, personal = true), case(), empty)) shouldBe false
        }

        "personal account: an exact name covers the tool" {
            val ns = namespace(ConfirmationDelegation(ALLOW, listOf("GOOGLE__gmail_draft_create")))
            allowed(authority().mayAnswer(admin, pending("GOOGLE__gmail_draft_create", personal = true), case(), ns)) shouldBe true
        }

        "personal account: the exact name covers that tool only" {
            val ns = namespace(ConfirmationDelegation(ALLOW, listOf("GOOGLE__gmail_draft_create")))
            allowed(authority().mayAnswer(admin, pending("GOOGLE__gmail_send", personal = true), case(), ns)) shouldBe false
        }

        "the same wildcard covers a shared-credential tool but not a personal one" {
            val ns = namespace(ConfirmationDelegation(ALLOW, listOf("GOOGLE__*")))
            allowed(authority().mayAnswer(admin, pending("GOOGLE__sheet_read", personal = false), case(), ns)) shouldBe true
            allowed(authority().mayAnswer(admin, pending("GOOGLE__sheet_read", personal = true), case(), ns)) shouldBe false
        }

        "PER_CASE: a case with no setting reads as DISALLOW" {
            val decision = authority().mayAnswer(admin, pending("GITHUB__push"), case(null), namespace(ConfirmationDelegation(PER_CASE)))
            decision.shouldBeInstanceOf<ConfirmationAuthority.Decision.Refused>()
        }

        "PER_CASE: a case that allows lets an admin answer" {
            val ns = namespace(ConfirmationDelegation(PER_CASE))
            allowed(authority().mayAnswer(admin, pending("GITHUB__push"), case(ConfirmationDelegation(ALLOW)), ns)) shouldBe true
        }

        "PER_CASE: a case that disallows refuses the admin" {
            val ns = namespace(ConfirmationDelegation(PER_CASE))
            allowed(authority().mayAnswer(admin, pending("GITHUB__push"), case(ConfirmationDelegation(DISALLOW)), ns)) shouldBe false
        }

        "PER_CASE: the case list narrows the namespace list, and a tool must be covered by both" {
            val ns = namespace(ConfirmationDelegation(PER_CASE, listOf("GITHUB__*", "FILES__*")))
            val narrowed = case(ConfirmationDelegation(ALLOW, listOf("GITHUB__push")))
            allowed(authority().mayAnswer(admin, pending("GITHUB__push"), narrowed, ns)) shouldBe true
            allowed(authority().mayAnswer(admin, pending("GITHUB__merge"), narrowed, ns)) shouldBe false
            allowed(authority().mayAnswer(admin, pending("FILES__remove"), narrowed, ns)) shouldBe false
        }

        "PER_CASE: a tool the case lists but the namespace does not is refused" {
            val ns = namespace(ConfirmationDelegation(PER_CASE, listOf("GITHUB__*")))
            val stale = case(ConfirmationDelegation(ALLOW, listOf("FILES__remove")))
            allowed(authority().mayAnswer(admin, pending("FILES__remove"), stale, ns)) shouldBe false
        }

        "a namespace with no setting inherits the platform default" {
            val none = namespace(null)
            allowed(authority(DISALLOW).mayAnswer(admin, pending("GITHUB__push"), case(), none)) shouldBe false
            allowed(authority(ALLOW).mayAnswer(admin, pending("GITHUB__push"), case(), none)) shouldBe true
            allowed(authority(PER_CASE).mayAnswer(admin, pending("GITHUB__push"), case(), none)) shouldBe false
            allowed(authority(PER_CASE).mayAnswer(admin, pending("GITHUB__push"), case(ConfirmationDelegation(ALLOW)), none)) shouldBe true
        }

        "a namespace setting wins over the platform default" {
            allowed(authority(ALLOW).mayAnswer(admin, pending("GITHUB__push"), case(), namespace(ConfirmationDelegation(DISALLOW)))) shouldBe false
        }

        "the settings are read at answer time: the same pending confirmation follows a change" {
            val confirmation = pending("GITHUB__push")
            val before = authority().mayAnswer(admin, confirmation, case(), namespace(ConfirmationDelegation(DISALLOW)))
            val after = authority().mayAnswer(admin, confirmation, case(), namespace(ConfirmationDelegation(ALLOW)))
            allowed(before) shouldBe false
            allowed(after) shouldBe true
        }

        "case validation: a case cannot widen the namespace list" {
            val ceiling = ConfirmationDelegation(PER_CASE, listOf("GITHUB__*"))
            shouldThrow<BadRequestException> {
                ConfirmationDelegations.requireValidForCase(ConfirmationDelegation(ALLOW, listOf("FILES__remove")), ceiling)
            }
            shouldThrow<BadRequestException> {
                ConfirmationDelegations.requireValidForCase(ConfirmationDelegation(ALLOW), ceiling)
            }
            shouldThrow<BadRequestException> {
                ConfirmationDelegations.requireValidForCase(ConfirmationDelegation(ALLOW, listOf("GITHUB__*", "FILES__*")), ceiling)
            }
        }

        "case validation: a case can narrow the namespace list" {
            val ceiling = ConfirmationDelegation(PER_CASE, listOf("GITHUB__*", "FILES__writeFile"))
            ConfirmationDelegations.requireValidForCase(ConfirmationDelegation(ALLOW, listOf("GITHUB__push")), ceiling)
            ConfirmationDelegations.requireValidForCase(ConfirmationDelegation(ALLOW, listOf("GITHUB__*")), ceiling)
            ConfirmationDelegations.requireValidForCase(ConfirmationDelegation(ALLOW, listOf("FILES__writeFile")), ceiling)
            ConfirmationDelegations.requireValidForCase(ConfirmationDelegation(DISALLOW), ceiling)
        }

        "case validation: an empty namespace list leaves a case free to list tools or none" {
            val ceiling = ConfirmationDelegation(PER_CASE)
            ConfirmationDelegations.requireValidForCase(ConfirmationDelegation(ALLOW), ceiling)
            ConfirmationDelegations.requireValidForCase(ConfirmationDelegation(ALLOW, listOf("GITHUB__push")), ceiling)
        }

        "case validation: a case cannot use PER_CASE, nor allow what the namespace disallows" {
            shouldThrow<BadRequestException> {
                ConfirmationDelegations.requireValidForCase(ConfirmationDelegation(PER_CASE), ConfirmationDelegation(PER_CASE))
            }
            shouldThrow<BadRequestException> {
                ConfirmationDelegations.requireValidForCase(ConfirmationDelegation(ALLOW), ConfirmationDelegation(DISALLOW))
            }
        }

        "tool patterns: malformed ones are refused" {
            listOf("", "GITHUB", "GITHUB__", "__push", "GIT*__push", "GITHUB__pu*", " GITHUB__*", "GITHUB__ push").forEach {
                shouldThrow<BadRequestException> { ConfirmationDelegations.requireValidPatterns(listOf(it)) }
            }
            ConfirmationDelegations.requireValidPatterns(listOf("GITHUB__*", "FILES__writeFile"))
        }
    })
