package io.whozoss.agentos.plugin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.plugin.api.PluginController
import io.whozoss.agentos.service.config.AgentOsPluginsConfigProperties
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockMultipartFile
import java.nio.file.Files
import java.nio.file.Paths

class PluginControllerUnitSpec : StringSpec({

    val pluginService = mockk<PluginService>(relaxed = true)
    val disabledPluginService = mockk<PluginService>(relaxed = true)
    val controller = PluginController(pluginService, AgentOsPluginsConfigProperties(uploadEnabled = true))
    val controllerWithUploadOff = PluginController(disabledPluginService, AgentOsPluginsConfigProperties())

    val testJarFilename = "test-plugin-upload.jar"
    val testNonJarFilename = "test-plugin-upload.txt"

    afterSpec {
        // The controller writes to plugins/ relative to the working directory — clean up only files created by these tests
        Files.deleteIfExists(Paths.get("plugins", testJarFilename))
        Files.deleteIfExists(Paths.get("plugins", testNonJarFilename))
    }

    "uploadPlugin should reject an empty file" {
        val file = MockMultipartFile("file", testJarFilename, "application/java-archive", ByteArray(0))
        controller.uploadPlugin(file).statusCode shouldBe HttpStatus.BAD_REQUEST
    }

    "uploadPlugin should reject a non-JAR file" {
        val file = MockMultipartFile("file", testNonJarFilename, "text/plain", "not a jar".toByteArray())
        controller.uploadPlugin(file).statusCode shouldBe HttpStatus.BAD_REQUEST
    }

    "uploadPlugin should accept a valid JAR file" {
        val file = MockMultipartFile("file", testJarFilename, "application/java-archive", "jar content".toByteArray())
        controller.uploadPlugin(file).statusCode shouldBe HttpStatus.CREATED
    }

    "the upload is off unless configured" {
        AgentOsPluginsConfigProperties().uploadEnabled shouldBe false
    }

    "uploadPlugin answers 404 and loads nothing while the upload is off" {
        val file = MockMultipartFile("file", testJarFilename, "application/java-archive", "jar content".toByteArray())

        controllerWithUploadOff.uploadPlugin(file).statusCode shouldBe HttpStatus.NOT_FOUND
        verify(exactly = 0) { disabledPluginService.loadPlugin(any()) }
    }
})
