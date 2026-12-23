package io.whozoss.environments

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.net.http.HttpTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.io.InputStream

internal class TransferGuard(private val worker: Thread) {
    private var done = false
    private var cancelled = false
    private var stream: InputStream? = null

    @Synchronized fun attach(input: InputStream) {
        check(!cancelled)
        stream = input
    }

    fun cancel() {
        val input = synchronized(this) {
            if (done) return
            cancelled = true
            worker.interrupt()
            stream
        }
        input?.close()
    }

    @Synchronized fun finish() { done = true }
}

@RestController
internal class HttpGateway(
    private val control: EnvironmentControl,
) {
    private val client = HttpTransfer()

    @RequestMapping("/services/{profile}/**")
    fun forward(@PathVariable("profile") profile: String, request: HttpServletRequest, response: HttpServletResponse) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store")
        val auth = request.getHeaders(HttpHeaders.AUTHORIZATION).toList().singleOrNull()
        if (auth.isNullOrBlank()) return response.sendError(401)
        if (!profile.matches(Regex("[a-z][a-z0-9-]{0,40}"))) return response.sendError(400)
        val method = request.method
        if (method !in setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE")) {
            return response.sendError(405)
        }
        val prefix = "${request.contextPath}/services/$profile/"
        val raw = request.requestURI
        if (!raw.startsWith(prefix)) return response.sendError(400)
        val suffix = raw.removePrefix(prefix)
        // Deliberately narrow first API: reject ambiguous separators, path parameters and nested encodings.
        if (!suffix.matches(Regex("(?:[a-zA-Z0-9._~/-]|%20)*")) || "//" in suffix ||
            suffix.split('/').any { it == "." || it == ".." }) return response.sendError(400)
        val target = suffix + (request.queryString?.let { "?$it" } ?: "")
        if (runCatching { URI("/$target").rawFragment == null }.getOrDefault(false).not()) return response.sendError(400)
        if (request.contentLengthLong > HttpTransfer.MAX_UPLOAD) return response.sendError(413)
        if (request.getHeader("Transfer-Encoding") != null) return response.sendError(411)
        if (method in setOf("GET", "HEAD") && request.contentLengthLong > 0) return response.sendError(400)
        try {
            val lease = control.acquire(auth, profile, method)
            val guard = TransferGuard(Thread.currentThread())
            val renewals = Executors.newSingleThreadScheduledExecutor()
            try {
                val period = lease.ttlSeconds / 3
                renewals.scheduleWithFixedDelay({
                    try {
                        control.renew(auth, profile, lease.id)
                    } catch (_: Exception) {
                        guard.cancel()
                        renewals.shutdown()
                    }
                }, period, period, TimeUnit.SECONDS)
                client.exchange(lease.origin, lease.basePath + target, request, response, guard)
            } finally {
                guard.finish()
                renewals.shutdownNow()
                try {
                    control.release(auth, profile, lease.id)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (_: Exception) {
                    // An unreachable manager expires the lease independently.
                }
            }
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            if (response.isCommitted) throw java.io.IOException("Environment transfer interrupted")
            response.reset()
            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store")
            response.sendError(when (e) {
                is ControlFailure -> e.status
                is InterruptedException -> 503
                is HttpTimeoutException -> 504
                else -> 502
            })
        }
    }
}
