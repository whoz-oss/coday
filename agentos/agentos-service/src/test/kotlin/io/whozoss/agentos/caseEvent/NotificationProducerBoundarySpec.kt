package io.whozoss.agentos.caseEvent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path

/**
 * Guards the producer-side source packages: a producer of a notification gives the publisher an event, or asks the
 * resolver to close a key, and touches nothing else of the notification subsystem. It never names a channel, a
 * broadcaster, the recorder, a repository or the dispatcher.
 */
class NotificationProducerBoundarySpec :
    StringSpec({
        val projectRoot = Path.of("").toAbsolutePath().normalize()
        val main = projectRoot.resolve("src/main/kotlin/io/whozoss/agentos")
        val producerRoots =
            listOf("caseFlow", "caseEvent", "casePlugin").map { main.resolve(it) }

        fun kotlinFiles(root: Path): List<Path> =
            Files.walk(root).use { paths ->
                paths.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.toList()
            }

        /** The imports of [file], without their `import ` keyword. */
        fun importsOf(file: Path): List<String> =
            Files.readAllLines(file).filter { it.startsWith("import ") }.map { it.removePrefix("import ").trim() }

        val producerFiles = producerRoots.flatMap(::kotlinFiles)

        "case and case-event producers do not import notification channel contracts" {
            val channelPackage = "io.whozoss.agentos.sdk.notification.channel"
            val violations =
                producerRoots.flatMap { root ->
                    kotlinFiles(root).flatMap { file ->
                        Files
                            .readAllLines(file)
                            .mapIndexedNotNull { index, line ->
                                if (channelPackage in line) "${root.relativize(file)}:${index + 1}: $line" else null
                            }
                    }
                }

            violations.shouldBeEmpty()
        }

        "a producer of a notification imports from the notification subsystem only its ids and the resolver" {
            val allowed = setOf("io.whozoss.agentos.notification.NotificationIds", "io.whozoss.agentos.notification.NotificationResolver")
            val violations =
                producerFiles
                    .filter { file ->
                        val text = Files.readString(file)
                        "NotificationEventPublisher" in text || "NotificationResolver" in text
                    }.flatMap { file ->
                        importsOf(file)
                            .filter { it.startsWith("io.whozoss.agentos.notification.") && it !in allowed }
                            .map { "${main.relativize(file)}: import $it" }
                    }

            violations.shouldBeEmpty()
        }

        "the mention broadcaster and its frame are gone" {
            val violations =
                kotlinFiles(main).filter { file ->
                    val code =
                        Files
                            .readAllLines(file)
                            .filterNot { it.trim().startsWith("*") || it.trim().startsWith("//") || it.trim().startsWith("/*") }
                    code.any { "CaseMentionBroadcaster" in it || "CaseMention(" in it || "CASE_MENTION_CHANNEL" in it }
                }

            violations.map { main.relativize(it).toString() }.shouldBeEmpty()
        }

        "the mention and agent producers publish through the notification publisher" {
            Files.readString(main.resolve("caseEvent/CaseMentionService.kt")).contains("NotificationEventPublisher") shouldBe true
            Files.readString(main.resolve("caseFlow/CaseEventNotifier.kt")).contains("NotificationEventPublisher") shouldBe true
        }
    })
