package io.whozoss.agentos.caseEvent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import java.nio.file.Files
import java.nio.file.Path

/** Guards the producer-side source packages against dependencies on channel implementation SPI. */
class NotificationProducerBoundarySpec : StringSpec({
    "case and case-event producers do not import notification channel contracts" {
        val projectRoot = Path.of("").toAbsolutePath().normalize()
        val producerRoots =
            listOf(
                projectRoot.resolve("src/main/kotlin/io/whozoss/agentos/caseFlow"),
                projectRoot.resolve("src/main/kotlin/io/whozoss/agentos/caseEvent"),
                projectRoot.resolve("src/main/kotlin/io/whozoss/agentos/casePlugin"),
            )
        val channelPackage = "io.whozoss.agentos.sdk.notification.channel"
        val violations =
            producerRoots.flatMap { root ->
                Files.walk(root).use { paths ->
                    paths
                        .filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }
                        .toList()
                        .flatMap { file ->
                            Files.readAllLines(file)
                                .mapIndexedNotNull { index, line ->
                                    if (channelPackage in line) "${root.relativize(file)}:${index + 1}: $line" else null
                                }
                        }
                }
            }

        violations.shouldBeEmpty()
    }
})
