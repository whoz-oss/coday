package io.whozoss.agentos.util

import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

/** What was written to an emitter no client is attached to yet: Spring buffers it, in order. */
fun SseEmitter.bufferedFrames(): String {
    val field = ResponseBodyEmitter::class.java.getDeclaredField("earlySendAttempts").apply { isAccessible = true }
    return (field.get(this) as Collection<*>)
        .joinToString("") { (it as ResponseBodyEmitter.DataWithMediaType).data.toString() }
}
