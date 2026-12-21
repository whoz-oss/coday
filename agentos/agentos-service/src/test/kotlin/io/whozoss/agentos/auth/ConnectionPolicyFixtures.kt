package io.whozoss.agentos.auth

import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.authSetting.AuthSetting
import io.whozoss.agentos.authSetting.AuthSettingService

/**
 * Test doubles for the connection guardrails, now that no component has a permissive default.
 *
 * [none] is a registry with no policy at all: nothing is governed. A test uses it to say so, rather than inheriting it
 * from a default constructor.
 */
object ConnectionPolicyFixtures {
    fun none(): ConnectionPolicyRegistry = ConnectionPolicyRegistry(ConnectionPolicyProperties())

    /** An [AuthSettingService] that knows no setting: for tests whose integrations bind no Auth Setting. */
    fun noAuthSettings(): AuthSettingService = mockk {
        every { resolveAuthSetting(any(), any(), any()) } answers { error("no Auth Setting in this test") }
        every { findById(any(), any()) } returns null
    }

    /**
     * An [AuthSettingService] that serves [settings] unchanged, by name in any scope and by ID: what the guardrails
     * re-read before each step of a governed flow finds the setting the test started with.
     */
    fun authSettings(vararg settings: AuthSetting): AuthSettingService = mockk {
        every { resolveAuthSetting(any(), any(), any()) } answers {
            settings.firstOrNull { it.name == thirdArg<String>() } ?: error("unknown Auth Setting in this test")
        }
        every { findById(any(), any()) } answers { settings.firstOrNull { it.metadata.id == firstArg() } }
    }
}
