package io.whozoss.durable.web

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.pipeline.NotFoundException
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import mu.KLogging
import org.springframework.core.io.ClassPathResource
import org.springframework.core.io.Resource
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.bind.MethodArgumentNotValidException
import io.whozoss.durable.agentos.AgentOsRefusal
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import org.springframework.web.servlet.resource.PathResourceResolver
import java.security.MessageDigest

data class ApiError(val error: String, val message: String?)

@RestControllerAdvice
class ApiExceptionHandler {
    @ExceptionHandler(NotFoundException::class)
    fun notFound(e: NotFoundException) = ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiError("NOT_FOUND", e.message))

    @ExceptionHandler(IllegalArgumentException::class, MethodArgumentNotValidException::class)
    fun badRequest(e: Exception) = ResponseEntity.badRequest().body(ApiError("BAD_REQUEST", e.message))

    @ExceptionHandler(IllegalStateException::class)
    fun unavailable(e: IllegalStateException) =
        ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError("NOT_READY", e.message))

    /** A downstream API (Datadog, AgentOS, Factory) refused the call. */
    @ExceptionHandler(AgentOsRefusal::class)
    fun agentOs(e: AgentOsRefusal): ResponseEntity<ApiError> {
        logger.warn { "[Durable] AgentOS refused (${e.status}): ${e.message}" }
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(ApiError("AGENTOS", e.message))
    }

    @ExceptionHandler(RestClientResponseException::class)
    fun downstream(e: RestClientResponseException): ResponseEntity<ApiError> {
        logger.warn { "[Durable] downstream ${e.statusCode}: ${e.responseBodyAsString.take(300)}" }
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
            .body(ApiError("DOWNSTREAM_${e.statusCode.value()}", e.responseBodyAsString.take(300)))
    }

    companion object : KLogging()
}

/**
 * Optional static bearer token on `/api/...` (`DURABLE_API_TOKEN`). Without it the service is meant
 * for loopback / an authenticating proxy, like Factory in `local` mode.
 */
@Component
class ApiTokenFilter(properties: DurableProperties) : OncePerRequestFilter() {
    private val token = properties.security.apiToken

    override fun shouldNotFilter(request: HttpServletRequest): Boolean =
        token.isBlank() || !request.requestURI.startsWith("/api/") || request.requestURI == OPENAPI_PATH

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val presented = request.getHeader("Authorization")?.removePrefix("Bearer ")?.trim().orEmpty()
        if (!MessageDigest.isEqual(presented.toByteArray(), token.toByteArray())) {
            response.status = HttpStatus.UNAUTHORIZED.value()
            response.contentType = "application/json"
            response.writer.write("""{"error":"UNAUTHORIZED","message":"missing or invalid bearer token"}""")
            return
        }
        chain.doFilter(request, response)
    }

    companion object {
        const val OPENAPI_PATH = "/api/durable/openapi/agent.yaml"
    }
}

/** Serves the cockpit SPA (apps/durable-cockpit, embedded under static/durable) with an index.html fallback. */
@Component
class CockpitWebConfiguration : WebMvcConfigurer {
    private companion object {
        val INDEX = ClassPathResource("static/durable/index.html")
    }

    override fun addViewControllers(registry: ViewControllerRegistry) {
        registry.addRedirectViewController("/", "/durable/")
        registry.addRedirectViewController("/durable", "/durable/")
        // The empty path never reaches the resource resolver below.
        registry.addViewController("/durable/").setViewName("forward:/durable/index.html")
    }

    override fun addResourceHandlers(registry: ResourceHandlerRegistry) {
        registry.addResourceHandler("/durable/**")
            .addResourceLocations("classpath:/static/durable/")
            .resourceChain(true)
            .addResolver(
                object : PathResourceResolver() {
                    override fun getResource(resourcePath: String, location: Resource): Resource? =
                        super.getResource(resourcePath, location)
                            ?: if (resourcePath.contains('.')) null else INDEX.takeIf { it.exists() }
                },
            )
    }
}

/** The caller's identity as set by an authenticating proxy, kept as the watch owner. */
fun HttpServletRequest.callerIdentity(): String? =
    listOf("X-External-User-Id", "x-forwarded-email").firstNotNullOfOrNull { getHeader(it)?.takeIf(String::isNotBlank) }
