package io.whozoss.agentos.tool

import io.whozoss.agentos.sdk.tool.WorkspaceExecutor
import io.whozoss.agentos.sdk.tool.WorkspaceResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** No caller-supplied destination, redirects, host variables or cross-run credential cache. */
internal class GatewayWorkspaceExecutor(private val endpoint: URI, private val proof: (ByteArray) -> String) : WorkspaceExecutor {
    override suspend fun execute(command: String, directory: String, timeoutSeconds: Long): WorkspaceResult = runInterruptible(Dispatchers.IO) {
        require(timeoutSeconds in 1L..60L && command.isNotBlank() && command.length <= 16384)
        val body = mapper.writeValueAsBytes(mapOf("command" to command, "directory" to directory, "timeoutSeconds" to timeoutSeconds))
        require(body.size <= 32768)
        val request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(timeoutSeconds + 60))
            .header("Authorization", "Bearer ${proof(body)}").header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
        check(response.statusCode() == 200 && response.body().size <= 524288)
        mapper.readValue(response.body(), WorkspaceResult::class.java)
    }

    private companion object {
        val mapper = jacksonObjectMapper()
        val client: HttpClient = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build()
    }
}
