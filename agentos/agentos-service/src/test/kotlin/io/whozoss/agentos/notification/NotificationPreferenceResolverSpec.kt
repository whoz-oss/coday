package io.whozoss.agentos.notification

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.notification.NotificationCategoryId
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import io.whozoss.agentos.sdk.notification.catalog.NotificationCategoryDescriptor
import io.whozoss.agentos.sdk.notification.catalog.NotificationDefaultPolicy
import io.whozoss.agentos.sdk.notification.catalog.NotificationTypeDescriptor
import io.whozoss.agentos.sdk.notification.catalog.NotificationVisibility
import io.whozoss.agentos.user.User
import java.util.UUID

class NotificationPreferenceResolverSpec :
    StringSpec({
        val resolver = NotificationPreferenceResolver()
        val inApp = NotificationChannelId("in-app")
        val sms = NotificationChannelId("sms")

        fun category(vararg policies: Pair<NotificationChannelId, NotificationDefaultPolicy>) =
            NotificationCategoryDescriptor(NotificationCategoryId("c"), "c", "d", policies.toMap())

        fun type(visibility: NotificationVisibility? = null) =
            NotificationTypeDescriptor(
                NotificationTypeId("t"),
                NotificationCategoryId("c"),
                "t",
                "d",
                setOf(inApp),
                visibility,
            )

        fun user(isAdmin: Boolean = false) =
            User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "u", email = "u", isAdmin = isAdmin)

        "an opt-out category is on by default, an opt-in one is off" {
            val category = category(inApp to NotificationDefaultPolicy.OPT_OUT, sms to NotificationDefaultPolicy.OPT_IN)

            resolver.effective(category, inApp, null) shouldBe true
            resolver.effective(category, sms, null) shouldBe false
        }

        "a channel the category does not mention is off" {
            resolver.effective(category(inApp to NotificationDefaultPolicy.OPT_OUT), sms, null) shouldBe false
        }

        "the choice of the user wins over the default, in both directions" {
            val category = category(inApp to NotificationDefaultPolicy.OPT_OUT, sms to NotificationDefaultPolicy.OPT_IN)

            resolver.effective(category, inApp, false) shouldBe false
            resolver.effective(category, sms, true) shouldBe true
        }

        "the default of a category is what defaultEnabled reports" {
            val category = category(inApp to NotificationDefaultPolicy.OPT_OUT, sms to NotificationDefaultPolicy.OPT_IN)

            resolver.defaultEnabled(category, inApp) shouldBe true
            resolver.defaultEnabled(category, sms) shouldBe false
        }

        "the default of the instance wins over the default of the category, in both directions" {
            val category = category(inApp to NotificationDefaultPolicy.OPT_OUT, sms to NotificationDefaultPolicy.OPT_IN)

            resolver.defaultEnabled(category, inApp, instanceDefault = false) shouldBe false
            resolver.defaultEnabled(category, sms, instanceDefault = true) shouldBe true
            resolver.effective(category, inApp, null, instanceDefault = false) shouldBe false
            resolver.effective(category, sms, null, instanceDefault = true) shouldBe true
        }

        "without a default of the instance the default of the category applies" {
            val category = category(inApp to NotificationDefaultPolicy.OPT_OUT)

            resolver.effective(category, inApp, null, instanceDefault = null) shouldBe true
            resolver.effective(category, sms, null, instanceDefault = null) shouldBe false
        }

        "the choice of the user wins over the default of the instance and the default of the category" {
            val category = category(inApp to NotificationDefaultPolicy.OPT_OUT, sms to NotificationDefaultPolicy.OPT_IN)

            resolver.effective(category, inApp, userOverride = true, instanceDefault = false) shouldBe true
            resolver.effective(category, inApp, userOverride = false, instanceDefault = true) shouldBe false
            resolver.effective(category, sms, userOverride = false, instanceDefault = true) shouldBe false
        }

        "a type without a visibility condition is visible to everybody" {
            resolver.isVisible(type(), user()) shouldBe true
        }

        "a SUPER_ADMIN type is visible to a super-admin only" {
            val type = type(NotificationVisibility(requiredRole = "SUPER_ADMIN"))

            resolver.isVisible(type, user(isAdmin = true)) shouldBe true
            resolver.isVisible(type, user(isAdmin = false)) shouldBe false
        }

        "an unknown required role hides the type from everybody, super-admins included" {
            val type = type(NotificationVisibility(requiredRole = "WIZARD"))

            resolver.isVisible(type, user(isAdmin = true)) shouldBe false
        }

        "an entity permission cannot be evaluated without an entity, so it does not hide the type" {
            resolver.isVisible(type(NotificationVisibility(requiredEntityPermission = "READ")), user()) shouldBe true
        }
    })
