package io.whozoss.agentos.plugins.kotlin

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.eclipse.lsp4j.Position
import java.nio.file.Files
import java.nio.file.Path

class ProjectPathsUnitSpec :
    StringSpec({
        val paths = ProjectPaths(root = Path.of("/project"))

        "relative file path is resolved against the project root" {
            paths.absolute(filePath = "engine/src/A.kt") shouldBe "/project/engine/src/A.kt"
        }

        "absolute file path is kept as is" {
            paths.absolute(filePath = "/other/B.kt") shouldBe "/other/B.kt"
        }

        "relativeOf returns the project relative path for a file inside the project" {
            paths.relativeOf(uri = "file:///project/engine/src/A.kt") shouldBe "engine/src/A.kt"
        }

        "relativeOf accepts the single slash file uri form" {
            paths.relativeOf(uri = "file:/project/engine/src/A.kt") shouldBe "engine/src/A.kt"
        }

        "relativeOf decodes percent encoded characters" {
            paths.relativeOf(uri = "file:///project/my%20dir/A.kt") shouldBe "my dir/A.kt"
        }

        "relativeOf is null for a file outside the project" {
            paths.relativeOf(uri = "file:///other/B.kt") shouldBe null
        }

        "relativeOf is null for a jar uri" {
            paths.relativeOf(uri = "jar:file:///libs/x.jar!/Foo.class") shouldBe null
        }

        "place reports the project relative path with a 1-based line" {
            paths.place(uri = "file:///project/engine/src/A.kt", position = Position(41, 3)) shouldBe "engine/src/A.kt:42"
        }

        "place flags library locations" {
            paths.place(uri = "jar:file:///libs/x.jar!/Foo.class", position = Position(0, 0)) shouldBe
                "[library] jar:file:///libs/x.jar!/Foo.class"
        }

        "checked accepts a file of the project, existing or not" {
            paths.checked(filePath = "engine/src/New.kt") shouldBe "/project/engine/src/New.kt"
        }

        "checked refuses a path that climbs out of the project" {
            shouldThrow<IllegalArgumentException> { paths.checked(filePath = "../etc/passwd") }.message shouldContain "outside the project"
        }

        "checked refuses an absolute path outside the project" {
            shouldThrow<IllegalArgumentException> { paths.checked(filePath = "/etc/passwd") }.message shouldContain "outside the project"
        }

        "checked refuses a sensitive file" {
            shouldThrow<IllegalArgumentException> { paths.checked(filePath = ".env") }.message shouldContain "sensitive"
        }

        "checked refuses a sensitive file below a directory" {
            shouldThrow<IllegalArgumentException> { paths.checked(filePath = "config/server.pem") }.message shouldContain "sensitive"
        }

        "checked refuses the git directory, whose configuration decides what Git runs" {
            shouldThrow<IllegalArgumentException> { paths.checked(filePath = ".git/config") }.message shouldContain "sensitive"
        }

        "checked refuses a symbolic link that leads out of the project" {
            val root = Files.createTempDirectory("kotlin-plugin-root")
            val outside = Files.createTempDirectory("kotlin-plugin-outside")
            Files.createSymbolicLink(root.resolve("escape"), outside)

            val error = shouldThrow<IllegalArgumentException> { ProjectPaths(root = root).checked(filePath = "escape/Secret.kt") }

            error.message shouldContain "resolves outside the project"
        }

        "checked refuses a link named like a source file that leads to a sensitive file" {
            // given
            val root = Files.createTempDirectory("kotlin-plugin-root").toRealPath()
            Files.writeString(root.resolve(".env"), "KEY=1")
            Files.createSymbolicLink(root.resolve("notes.kt"), root.resolve(".env"))

            // when
            val error = shouldThrow<IllegalArgumentException> { ProjectPaths(root = root).checked(filePath = "notes.kt") }

            // then
            error.message shouldContain "sensitive"
        }

        "checked refuses a link that leads to a file under the git directory" {
            // given
            val root = Files.createTempDirectory("kotlin-plugin-root").toRealPath()
            Files.createDirectories(root.resolve(".git"))
            Files.writeString(root.resolve(".git/config"), "[core]")
            Files.createSymbolicLink(root.resolve("settings.kt"), root.resolve(".git/config"))

            // when
            val error = shouldThrow<IllegalArgumentException> { ProjectPaths(root = root).checked(filePath = "settings.kt") }

            // then
            error.message shouldContain "sensitive"
        }

        "checked refuses a not yet existing file below a link that leads into the git directory" {
            // given
            val root = Files.createTempDirectory("kotlin-plugin-root").toRealPath()
            Files.createDirectories(root.resolve(".git/hooks"))
            Files.createSymbolicLink(root.resolve("hooks"), root.resolve(".git/hooks"))

            // when / then
            shouldThrow<IllegalArgumentException> { ProjectPaths(root = root).checked(filePath = "hooks/pre-commit.kt") }
        }

        "checked refuses a link to a sensitive file even when the project root is itself reached through a link" {
            // given
            val real = Files.createTempDirectory("kotlin-plugin-real").toRealPath()
            val parent = Files.createTempDirectory("kotlin-plugin-parent")
            val viaLink = Files.createSymbolicLink(parent.resolve("project"), real)
            Files.writeString(real.resolve(".env"), "KEY=1")
            Files.createSymbolicLink(real.resolve("notes.kt"), real.resolve(".env"))

            // when / then
            shouldThrow<IllegalArgumentException> { ProjectPaths(root = viaLink).checked(filePath = "notes.kt") }
        }

        "checked accepts a link to an ordinary file of the project" {
            // given
            val root = Files.createTempDirectory("kotlin-plugin-root").toRealPath()
            Files.createDirectories(root.resolve("src"))
            Files.writeString(root.resolve("src/Real.kt"), "class Real")
            Files.createSymbolicLink(root.resolve("Alias.kt"), root.resolve("src/Real.kt"))

            // when / then
            ProjectPaths(root = root).checked(filePath = "Alias.kt") shouldBe root.resolve("Alias.kt").toString()
        }

        "displayUri names the project root as a dot, a project file by its relative path and anything else as given" {
            paths.displayUri(uri = "file:///project") shouldBe "."
            paths.displayUri(uri = "file:///project/engine/A.kt") shouldBe "engine/A.kt"
            paths.displayUri(uri = "file:///other/B.kt") shouldBe "file:///other/B.kt"
        }

        "checked accepts a symbolic link that stays in the project" {
            val root = Files.createTempDirectory("kotlin-plugin-root")
            val target = Files.createDirectory(root.resolve("real"))
            Files.createSymbolicLink(root.resolve("alias"), target)

            ProjectPaths(root = root).checked(filePath = "alias/A.kt") shouldBe
                root
                    .resolve("alias/A.kt")
                    .toAbsolutePath()
                    .normalize()
                    .toString()
        }
    })
