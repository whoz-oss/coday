package io.whozoss.agentos.version

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.info.BuildProperties
import org.springframework.http.HttpStatus
import java.util.Properties

class VersionControllerSpec :
    StringSpec({
        fun provider(buildProperties: BuildProperties?) =
            mockk<ObjectProvider<BuildProperties>> { every { getIfAvailable() } returns buildProperties }

        fun buildInfo(version: String) = BuildProperties(Properties().apply { setProperty("version", version) })

        "the version of the build info is returned, never cached" {
            val response = VersionController(provider(buildInfo("1.4.2"))).getVersion()

            response.statusCode shouldBe HttpStatus.OK
            response.body shouldBe AgentosVersion("1.4.2")
            response.headers.cacheControl shouldBe "no-cache"
        }

        "without build info the version is null" {
            val response = VersionController(provider(null)).getVersion()

            response.body shouldBe AgentosVersion(null)
            response.headers.cacheControl shouldBe "no-cache"
        }

        "a blank version is reported as null, not as an empty string" {
            VersionController(provider(buildInfo("  "))).getVersion().body shouldBe AgentosVersion(null)
        }
    })
