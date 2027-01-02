package io.whozoss.agentos.caseFlow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.authSetting.AuthSettingService
import io.whozoss.agentos.logging.LogRuleAssertions
import java.util.UUID

/**
 * [PersonalIntegrationUseRecorder]: a case is marked once, and only when the credential a run gets comes, at least in
 * part, from a setting of the user.
 */
class PersonalIntegrationUseRecorderUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val userId = UUID.randomUUID()

        fun recorderOver(
            stored: InMemoryCaseRepository,
            personal: Boolean,
            settings: AuthSettingService = mockk { every { hasUserScopedLayer(namespaceId, userId, "GITHUB") } returns personal },
        ) = PersonalIntegrationUseRecorder(settings, stored)

        "a personal setting marks the case" {
            val cases = InMemoryCaseRepository()
            val case = cases.save(Case(namespaceId = namespaceId))

            recorderOver(cases, personal = true).record(case.id, namespaceId, userId, "GITHUB")

            cases.findByIds(listOf(case.id)).single().usedPersonalIntegration shouldBe true
        }

        "a shared setting leaves the case unmarked" {
            val cases = InMemoryCaseRepository()
            val case = cases.save(Case(namespaceId = namespaceId))

            recorderOver(cases, personal = false).record(case.id, namespaceId, userId, "GITHUB")

            cases.findByIds(listOf(case.id)).single().usedPersonalIntegration shouldBe false
        }

        "a case already marked costs no lookup of the settings" {
            val cases = InMemoryCaseRepository()
            val case = cases.save(Case(namespaceId = namespaceId, usedPersonalIntegration = true))
            val settings = mockk<AuthSettingService>()

            recorderOver(cases, personal = true, settings = settings).record(case.id, namespaceId, userId, "GITHUB")

            verify(exactly = 0) { settings.hasUserScopedLayer(any(), any(), any()) }
            cases.findByIds(listOf(case.id)).single().usedPersonalIntegration shouldBe true
        }

        "an unknown case is ignored" {
            val cases = InMemoryCaseRepository()

            recorderOver(cases, personal = true).record(UUID.randomUUID(), namespaceId, userId, "GITHUB")
        }

        "a failing lookup never reaches the run, and the log names the case only" {
            val cases = InMemoryCaseRepository()
            val case = cases.save(Case(namespaceId = namespaceId))
            val settings = mockk<AuthSettingService> { every { hasUserScopedLayer(any(), any(), any()) } throws IllegalStateException("SECRET-MARKER") }

            val logged =
                LogRuleAssertions.capture(PersonalIntegrationUseRecorder::class.java) {
                    recorderOver(cases, personal = true, settings = settings).record(case.id, namespaceId, userId, "GITHUB")
                }

            cases.findByIds(listOf(case.id)).single().usedPersonalIntegration shouldBe false
            with(LogRuleAssertions) { logged.assertMarkerOnlyAtDebug("SECRET-MARKER") }
        }
    })
