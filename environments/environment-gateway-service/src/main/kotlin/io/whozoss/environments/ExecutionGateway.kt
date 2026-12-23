package io.whozoss.environments

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.bind.annotation.*

@RestController
internal class ExecutionGateway(private val control: ControlClient) {
    @PostMapping("/executions/{profile}", consumes = ["application/json"])
    fun execute(@PathVariable("profile") profile: String, request: HttpServletRequest, response: HttpServletResponse) {
        response.setHeader("Cache-Control", "no-store")
        val auth = request.getHeaders("Authorization").toList().singleOrNull() ?: return response.sendError(401)
        if (!profile.matches(Regex("[a-z][a-z0-9-]{0,40}")) || request.queryString != null) return response.sendError(400)
        val body = request.inputStream.readNBytes(ControlApi.MAX_COMMAND_BYTES + 1)
        if (body.size > ControlApi.MAX_COMMAND_BYTES) return response.sendError(413)
        val result = try {
            control.execute(auth, profile, body)
        } catch (e: ControlFailure) {
            return response.sendError(if (e.status in setOf(400, 401, 403, 413, 429)) e.status else 503)
        } catch (_: Exception) { return response.sendError(503) }
        response.contentType = "application/json"
        response.outputStream.write(result)
    }
}
