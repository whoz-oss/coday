package io.whozoss.agentos.plugins.file.tools

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.sdk.tool.ToolContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

class EmbedImagesToolSpec : StringSpec() {
    private lateinit var tempDir: Path
    private val ctx = ToolContext(UUID.randomUUID(), null, null, emptyList())

    private val png =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0xFF.toByte(), 0xC3.toByte(), 0x28)

    init {
        beforeEach {
            tempDir = Files.createTempDirectory("test")
        }

        afterEach {
            tempDir.toFile().deleteRecursively()
        }

        "a relative image is embedded as a data URI that decodes to the original bytes" {
            Files.createDirectories(tempDir.resolve("img"))
            tempDir.resolve("img/logo.png").toFile().writeBytes(png)
            tempDir.resolve("page.html").writeText("""<html><body><img src="img/logo.png" alt="x"></body></html>""")

            val result = EmbedImagesTool(tempDir).execute(EmbedImagesTool.Input("page.html"), ctx)

            result.success shouldBe true
            result.output shouldContain "embedded: img/logo.png"
            result.output shouldContain "Wrote page.html"
            val html = tempDir.resolve("page.html").readText()
            val prefix = "data:image/png;base64,"
            html shouldContain """<img src="$prefix"""
            val encoded = html.substringAfter(prefix).substringBefore('"')
            Base64.getDecoder().decode(encoded).contentEquals(png) shouldBe true
            html shouldContain """alt="x""""
        }

        "references that are not local images are left unchanged and reported" {
            tempDir.resolve("logo.png").toFile().writeBytes(png)
            tempDir.resolve("outside.png").toFile().writeBytes(png)
            val nested = Files.createDirectories(tempDir.resolve("nested"))
            val source =
                """<img src="../logo.png"><img src='https://x/y.png'><img src="missing.png"><img src="../../outside.png">"""
            nested.resolve("page.html").writeText(source)

            val result = EmbedImagesTool(tempDir).execute(EmbedImagesTool.Input("nested/page.html"), ctx)

            result.success shouldBe true
            // References resolve against the directory of the HTML file.
            result.output shouldContain "embedded: ../logo.png"
            result.output shouldContain "skipped: https://x/y.png (not a local file)"
            result.output shouldContain "skipped: missing.png"
            result.output shouldContain "skipped: ../../outside.png"
            val html = nested.resolve("page.html").readText()
            html shouldContain """src='https://x/y.png'"""
            html shouldContain """src="missing.png""""
            html shouldContain """src="../../outside.png""""
        }

        "output writes elsewhere and leaves the source html intact" {
            tempDir.resolve("logo.png").toFile().writeBytes(png)
            val original = """<img src="logo.png">"""
            tempDir.resolve("page.html").writeText(original)

            val result =
                EmbedImagesTool(tempDir).execute(EmbedImagesTool.Input("page.html", "out/standalone.html"), ctx)

            result.success shouldBe true
            result.output shouldContain "Wrote out/standalone.html"
            tempDir.resolve("page.html").readText() shouldBe original
            tempDir.resolve("out/standalone.html").readText() shouldContain "data:image/png;base64,"
        }

        "an existing output file is refused" {
            tempDir.resolve("logo.png").toFile().writeBytes(png)
            tempDir.resolve("page.html").writeText("""<img src="logo.png">""")
            tempDir.resolve("out.html").writeText("keep")

            val result = EmbedImagesTool(tempDir).execute(EmbedImagesTool.Input("page.html", "out.html"), ctx)

            result.success shouldBe false
            result.errorType shouldBe "DESTINATION_EXISTS"
            tempDir.resolve("out.html").readText() shouldBe "keep"
        }

        "nothing embeddable is an error and the file is untouched" {
            val original = """<img src="https://x/y.png"><img src="missing.png">"""
            tempDir.resolve("page.html").writeText(original)

            val result = EmbedImagesTool(tempDir).execute(EmbedImagesTool.Input("page.html"), ctx)

            result.success shouldBe false
            result.errorType shouldBe "NOTHING_TO_EMBED"
            result.output shouldContain "skipped: https://x/y.png"
            tempDir.resolve("page.html").readText() shouldBe original
        }

        "a non html path is an error" {
            tempDir.resolve("notes.txt").writeText("""<img src="logo.png">""")

            val result = EmbedImagesTool(tempDir).execute(EmbedImagesTool.Input("notes.txt"), ctx)

            result.success shouldBe false
            result.errorType shouldBe "INVALID_INPUT"
            result.output shouldContain "Only .html or .htm files"
        }

        "an image over the per-image cap is skipped" {
            tempDir.resolve("big.png").toFile().writeBytes(ByteArray(5 * 1024 * 1024 + 1))
            tempDir.resolve("logo.png").toFile().writeBytes(png)
            tempDir.resolve("page.html").writeText("""<img src="big.png"><img src="logo.png">""")

            val result = EmbedImagesTool(tempDir).execute(EmbedImagesTool.Input("page.html"), ctx)

            result.success shouldBe true
            result.output shouldContain "skipped: big.png (over 5 MB)"
            tempDir.resolve("page.html").readText() shouldContain """src="big.png""""
        }

        "a protected image is skipped, not embedded" {
            tempDir.resolve("logo.png").toFile().writeBytes(png)
            tempDir.resolve("secret.key").writeText("secret")
            tempDir.resolve("page.html").writeText("""<img src="logo.png"><img src="secret.key">""")

            val result =
                EmbedImagesTool(tempDir, denyPatterns = listOf("logo.png")).execute(EmbedImagesTool.Input("page.html"), ctx)

            result.success shouldBe false
            result.output shouldNotContain "data:"
            tempDir.resolve("page.html").readText() shouldNotContain "data:"
        }

        "a missing html file is an error" {
            val result = EmbedImagesTool(tempDir).execute(EmbedImagesTool.Input("missing.html"), ctx)

            result.success shouldBe false
            tempDir.resolve("missing.html").exists() shouldBe false
        }
    }
}
