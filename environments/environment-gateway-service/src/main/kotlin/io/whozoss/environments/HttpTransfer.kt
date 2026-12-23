package io.whozoss.environments

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

/** One synchronous transfer inside the manager lease, including the entire response stream. */
internal class HttpTransfer {
    private val client = HttpClient.newBuilder()
        .proxy(HttpClient.Builder.NO_PROXY)
        .followRedirects(HttpClient.Redirect.NEVER)
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    fun exchange(origin: URI, target: String, request: HttpServletRequest, response: HttpServletResponse, guard: TransferGuard) {
        require(origin.scheme in setOf("http", "https") && origin.host != null && origin.rawUserInfo == null &&
            origin.rawQuery == null && origin.rawFragment == null && origin.rawPath in setOf("", "/"))
        val destination = URI("${origin.scheme}://${origin.rawAuthority}$target")
        require(destination.rawAuthority == origin.rawAuthority)
        val builder = HttpRequest.newBuilder(destination).timeout(Duration.ofSeconds(60))
        val excluded = connectionTokens(request.getHeaders("Connection").toList())
        for (name in REQUEST_HEADERS - excluded) {
            request.getHeaders(name).toList().forEach { builder.header(name, it) }
        }
        val length = request.contentLengthLong
        val body = if (length > 0) {
            val sent = AtomicBoolean()
            val stream = HttpRequest.BodyPublishers.ofInputStream {
                check(sent.compareAndSet(false, true)) { "Request body cannot be replayed" }
                request.inputStream
            }
            HttpRequest.BodyPublishers.fromPublisher(stream, length)
        } else HttpRequest.BodyPublishers.noBody()
        val upstream = client.send(builder.method(request.method, body).build(), HttpResponse.BodyHandlers.ofInputStream())
        upstream.body().use { input ->
            guard.attach(input)
            val status = upstream.statusCode()
            if (status in 300..399 && status != 304) {
                response.sendError(502)
                return
            }
            response.status = status
            response.setHeader("X-Content-Type-Options", "nosniff")
            response.setHeader("Content-Security-Policy", "sandbox; default-src 'none'")
            val headers = upstream.headers()
            val blocked = connectionTokens(headers.allValues("Connection"))
            for (name in RESPONSE_HEADERS - blocked) {
                headers.allValues(name).forEach { response.addHeader(name, it) }
            }
            if (request.method == "HEAD" || status == 204 || status == 304) return
            val events = response.contentType?.substringBefore(';')?.trim().equals("text/event-stream", true)
            val buffer = ByteArray(16384)
            val output = response.outputStream
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                if (events) response.flushBuffer()
            }
        }
    }

    private fun connectionTokens(values: List<String>) = values.flatMap { it.split(',') }.map { it.trim().lowercase() }.toSet()

    companion object {
        const val MAX_UPLOAD = 64L * 1024 * 1024
        private val REQUEST_HEADERS = setOf("accept", "content-type", "if-none-match", "if-match", "range", "last-event-id")
        private val RESPONSE_HEADERS = setOf("content-type", "content-disposition", "content-range", "content-encoding", "etag", "retry-after")
    }
}
