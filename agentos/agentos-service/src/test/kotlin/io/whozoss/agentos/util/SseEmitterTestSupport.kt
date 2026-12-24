package io.whozoss.agentos.util

import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

/**
 * What was written to an emitter no client is attached to yet: Spring buffers it, in order.
 *
 * The buffer is Spring's own list, read by reflection while the background jobs of a stream may still be writing
 * to it: a read that collides with a write throws [ConcurrentModificationException] and is simply retried.
 */
fun SseEmitter.bufferedFrames(): String {
    val field = ResponseBodyEmitter::class.java.getDeclaredField("earlySendAttempts").apply { isAccessible = true }
    var attempts = 0
    while (true) {
        try {
            return (field.get(this) as Collection<*>)
                .joinToString("") { (it as ResponseBodyEmitter.DataWithMediaType).data.toString() }
        } catch (e: ConcurrentModificationException) {
            if (++attempts >= MAX_READ_ATTEMPTS) throw e
            Thread.sleep(1)
        }
    }
}

/** Whether the emitter was completed (normally or with an error): Spring's own flag, read by reflection. */
fun SseEmitter.isCompleted(): Boolean {
    val field = ResponseBodyEmitter::class.java.getDeclaredField("complete").apply { isAccessible = true }
    return field.getBoolean(this)
}

private const val MAX_READ_ATTEMPTS = 100
