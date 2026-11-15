package io.whozoss.durable.web

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.github.GithubApiException
import io.whozoss.durable.pipeline.ForbiddenException
import io.whozoss.durable.pipeline.NotFoundException
import io.whozoss.durable.pipeline.UnauthenticatedException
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

    @ExceptionHandler(UnauthenticatedException::class)
    fun unauthenticated(e: UnauthenticatedException) =
        ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiError("UNAUTHORIZED", e.message))

    @ExceptionHandler(ForbiddenException::class)
    fun forbidden(e: ForbiddenException) = ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiError("FORBIDDEN", e.message))

    @ExceptionHandler(IllegalStateException::class)
    fun unavailable(e: IllegalStateException) =
        ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError("NOT_READY", e.message))

    /** GitHub, through AgentOS, could not be read (integration missing, token refused, answer cut): never an empty success. */
    @ExceptionHandler(GithubApiException::class)
    fun github(e: GithubApiException): ResponseEntity<ApiError> {
        logger.warn { "[Durable] GitHub read failed (${e.errorType}): ${e.message}" }
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(ApiError("GITHUB", e.message))
    }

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
 *
 * This static token is the TRUSTED SERVICE credential: the scheduled Durablay integration (technical sweep / report
 * routes) and the cockpit proxy. A personal steering credential ([AgentCredentials]) is never accepted by this filter, so
 * it opens no technical or cockpit route (those do not enforce per-owner ownership).
 *
 * One exception: the steering routes, which authenticate the personal credential themselves in the controller. They
 * are recognised by a strict match of the raw path ([isSteeringRoute]); anything else under that prefix (dot segments,
 * encoded characters: `/api/durable/steering/../agent/...`, which the servlet container would normalise onto a technical
 * route) is not exempted and needs the static token.
 */
@Component
class ApiTokenFilter(properties: DurableProperties) : OncePerRequestFilter() {
    private val token = properties.security.apiToken

    override fun shouldNotFilter(request: HttpServletRequest): Boolean =
        token.isBlank() || !request.requestURI.startsWith("/api/") || request.requestURI == OPENAPI_PATH ||
            isSteeringRoute(request.requestURI)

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
        const val STEERING_PREFIX = "/api/durable/steering/"

        /** Letters, digits, `/`, `_`, `-` only: no `.`, no `%`, so no dot-segment nor encoded traversal can match. */
        private val STEERING_ROUTE = Regex("^/api/durable/steering/[A-Za-z0-9/_-]*$")

        fun isSteeringRoute(requestUri: String): Boolean = STEERING_ROUTE.matches(requestUri)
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
