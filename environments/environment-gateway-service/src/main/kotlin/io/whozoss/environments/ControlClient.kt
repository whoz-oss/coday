package io.whozoss.environments

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

@SpringBootApplication
@RestController
class GatewayApplication {
    @GetMapping("/health") fun health() = mapOf("status" to "up")
}
fun main(args: Array<String>) { runApplication<GatewayApplication>(*args) }

internal class ControlFailure(val status: Int) : RuntimeException()
internal interface EnvironmentControl {
    fun acquire(auth: String, profile: String, method: String): Lease
    fun renew(auth: String, profile: String, id: UUID)
    fun release(auth: String, profile: String, id: UUID)
}

@Component
internal class ControlClient(private val mapper: ObjectMapper) : EnvironmentControl {
    private val secret = requireNotNull(System.getenv("ENV_CONTROL_SECRET")).also { require(it.length >= 32) }
    private val manager = requireNotNull(System.getenv("ENV_CONTROL_URL")).trimEnd('/')
    private val client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
        .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build()

    private fun send(auth: String, profile: String, path: String, method: String, operation: String? = null): String {
        require(profile.matches(Regex("[a-z][a-z0-9-]{0,40}")))
        val url = manager + ControlApi.PATH + path + "?profile=$profile" + (operation?.let { "&method=$it" } ?: "")
        val request = HttpRequest.newBuilder(URI(url)).method(method, HttpRequest.BodyPublishers.noBody())
            .header("Authorization", auth).header(ControlApi.SERVICE_HEADER, secret)
            .timeout(Duration.ofSeconds(if (operation == null) 5L else 90L)).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        val status = response.statusCode()
        if (status !in 200..299) throw ControlFailure(if (status in setOf(401, 403, 404, 405, 429)) status else 503)
        return response.body()
    }

    fun execute(auth: String, profile: String, body: ByteArray): ByteArray {
        require(profile.matches(Regex("[a-z][a-z0-9-]{0,40}")))
        val request = HttpRequest.newBuilder(URI(manager + ControlApi.EXECUTIONS + "/$profile"))
            .POST(HttpRequest.BodyPublishers.ofByteArray(body)).header("Content-Type", "application/json")
            .header("Authorization", auth).header(ControlApi.SERVICE_HEADER, secret)
            .timeout(Duration.ofSeconds(115)).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
        if (response.statusCode() != 200) throw ControlFailure(response.statusCode())
        check(response.body().size <= ControlApi.MAX_RESULT_BYTES)
        return response.body()
    }

    override fun acquire(auth: String, profile: String, method: String): Lease {
        val json = mapper.readTree(send(auth, profile, "", "POST", method))
        val base = json.path("basePath").asText()
        require(base.matches(Regex("/(?:[A-Za-z0-9_-]+/)*")))
        val ttl = json.path("ttlSeconds").asLong()
        require(ttl == ControlApi.TTL_SECONDS)
        return Lease(UUID.fromString(json.path("id").asText()), URI(json.path("origin").asText()), base, ttl)
    }
    override fun renew(auth: String, profile: String, id: UUID) { send(auth, profile, "/$id/renew", "POST") }
    override fun release(auth: String, profile: String, id: UUID) { send(auth, profile, "/$id", "DELETE") }
}
