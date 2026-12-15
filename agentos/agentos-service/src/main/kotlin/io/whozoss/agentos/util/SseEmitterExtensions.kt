package io.whozoss.agentos.util

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

/** The comment of the frame [sendOpenFrame] writes, `:open`: EventSource ignores comments. */
const val SSE_OPEN_COMMENT = "open"

/**
 * Writes an SSE comment at once, so that the status and headers of the response leave with it.
 *
 * Spring sends them with the first frame of an [SseEmitter]. A stream with nothing to say when it opens would stay
 * silent until its first heartbeat, 30 s by default, and a proxy that waits as long for response headers gives up
 * first: oauth2-proxy does by default, answering the browser 502, which reconnects. The Coday proxy behind it does
 * not close its own connection to AgentOS when its client leaves before those headers, so every such attempt left one
 * more stream open here, its heartbeats written successfully to a proxy that discards them.
 *
 * Call it before the handler returns the emitter: Spring buffers the frame and flushes it as soon as it binds the
 * emitter to the response.
 */
fun SseEmitter.sendOpenFrame() {
    send(SseEmitter.event().comment(SSE_OPEN_COMMENT))
}
