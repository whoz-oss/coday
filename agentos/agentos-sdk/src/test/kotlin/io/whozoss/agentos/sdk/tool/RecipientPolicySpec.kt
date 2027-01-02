package io.whozoss.agentos.sdk.tool

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

class RecipientPolicySpec :
    StringSpec({
        "by default nothing is allowed until a domain is listed" {
            val policy = RecipientPolicy()
            policy.restricts shouldBe true
            policy.check(listOf("a@corp.com")) shouldBe RecipientCheck.Denied(listOf("a@corp.com"))
        }

        "a listed domain matches exactly, ignoring case" {
            val policy = RecipientPolicy(listOf("Corp.com"))
            policy.check(listOf("a@corp.com", "B@CORP.COM")) shouldBe RecipientCheck.Allowed
        }

        "a subdomain and a parent domain do not match" {
            val policy = RecipientPolicy(listOf("corp.com"))
            policy.check(listOf("a@mail.corp.com", "a@com", "a@evilcorp.com", "a@corp.com.evil.io")) shouldBe
                RecipientCheck.Denied(listOf("a@mail.corp.com", "a@com", "a@evilcorp.com", "a@corp.com.evil.io"))
        }

        "only the addresses outside the list are reported" {
            RecipientPolicy(listOf("corp.com")).check(listOf("a@corp.com", "b@other.org")) shouldBe
                RecipientCheck.Denied(listOf("b@other.org"))
        }

        "an address that is not local@domain is denied while a restriction applies" {
            val policy = RecipientPolicy(listOf("corp.com"))
            listOf("corp.com", "@corp.com", "a@", "a@b@corp.com", "a b@corp.com", "").forEach {
                policy.check(listOf(it)) shouldBe RecipientCheck.Denied(listOf(it))
            }
        }

        "a leading @ and blank entries of the list are ignored" {
            val policy = RecipientPolicy(listOf("@corp.com", " ", ""))
            policy.allowedDomains shouldBe setOf("corp.com")
        }

        "without a required allowlist an empty list means no restriction" {
            val policy = RecipientPolicy(requireAllowlist = false)
            policy.restricts shouldBe false
            policy.check(listOf("anyone@anywhere.org", "not an address")) shouldBe RecipientCheck.Allowed
        }

        "a non-empty list is enforced even when the allowlist is not required" {
            RecipientPolicy(listOf("corp.com"), requireAllowlist = false).check(listOf("a@other.org")) shouldBe
                RecipientCheck.Denied(listOf("a@other.org"))
        }

        "no recipient is always allowed" {
            RecipientPolicy().check(emptyList()) shouldBe RecipientCheck.Allowed
        }

        "attendees are notified only when the call asks, unless the default says otherwise" {
            RecipientPolicy().resolveNotifyAttendees(null) shouldBe false
            RecipientPolicy().resolveNotifyAttendees(true) shouldBe true
            RecipientPolicy(notifyAttendeesByDefault = true).resolveNotifyAttendees(null) shouldBe true
            RecipientPolicy(notifyAttendeesByDefault = true).resolveNotifyAttendees(false) shouldBe false
        }
    })
