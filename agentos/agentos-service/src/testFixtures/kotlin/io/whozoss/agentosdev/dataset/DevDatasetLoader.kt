package io.whozoss.agentosdev.dataset

import io.whozoss.agentos.sdk.logging.errorSafe
import io.whozoss.agentos.sdk.logging.safeDescription
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener

/** What became of the dev dataset at startup. */
sealed interface DevDatasetOutcome {
    /** Not applied (yet). */
    data object NotRun : DevDatasetOutcome

    data object Applied : DevDatasetOutcome

    /** [reason] is the description of the failure (exception classes and the first line of our own code, never a message). */
    data class Failed(
        val reason: String,
    ) : DevDatasetOutcome
}

/**
 * Applies the [DevDataset] once the application is ready, on the thread that publishes the event: synchronously, so that
 * a readiness check can rely on [outcome] (step 3 of #2292).
 *
 * A failure never stops the application. It is logged without the exception message (the description of an exception
 * of a provider or of the store can echo what was written, an API key included; the message is on the DEBUG line) and
 * kept in [outcome].
 */
class DevDatasetLoader(
    private val dataset: DevDataset,
) {
    @Volatile
    var outcome: DevDatasetOutcome = DevDatasetOutcome.NotRun
        private set

    @EventListener(ApplicationReadyEvent::class)
    fun onReady() {
        outcome =
            try {
                dataset.apply()
                DevDatasetOutcome.Applied
            } catch (e: Exception) {
                log.errorSafe(e) { "[DevDataset] could not be applied" }
                // The pieces that failed are our own names; any other failure is described by its classes only.
                DevDatasetOutcome.Failed(
                    (e as? DevDatasetException)?.let { "failed: ${it.pieces.joinToString(", ")}" } ?: e.safeDescription(),
                )
            }
    }

    private companion object {
        val log = LoggerFactory.getLogger(DevDatasetLoader::class.java)
    }
}
