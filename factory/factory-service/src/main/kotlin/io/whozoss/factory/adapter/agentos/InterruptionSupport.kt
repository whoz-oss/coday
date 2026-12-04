package io.whozoss.factory.adapter.agentos

import java.io.InterruptedIOException
import java.nio.channels.ClosedByInterruptException

/**
 * True when [error] is, or wraps, a thread interruption.
 *
 * A user Stop interrupts the observing thread. An HTTP client can surface that interruption as an I/O failure
 * (`RestClientException` around an `InterruptedIOException`), so callers that tolerate a transport failure use this
 * to let the interruption keep propagating instead of swallowing it.
 */
fun isThreadInterruption(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.any {
        it is InterruptedException || it is InterruptedIOException || it is ClosedByInterruptException
    }
