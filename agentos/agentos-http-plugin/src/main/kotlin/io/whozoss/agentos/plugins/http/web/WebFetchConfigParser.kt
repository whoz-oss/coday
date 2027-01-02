package io.whozoss.agentos.plugins.http.web

import io.whozoss.agentos.plugins.http.config.HttpApiConfigParser
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.exc.UnrecognizedPropertyException
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinFeature
import tools.jackson.module.kotlin.KotlinModule

/**
 * Parses and validates the parameters of a `WEB_FETCH` integration into a [WebFetchConfig].
 *
 * A missing or empty configuration gives the defaults. Blank text fields sent by the admin form are ignored, a key the
 * config does not declare is refused, and every bound is checked. Throws [IllegalArgumentException] with a message that
 * can be shown to an administrator.
 */
object WebFetchConfigParser {

    private val mapper: ObjectMapper = JsonMapper.builder()
        .addModule(KotlinModule.Builder().enable(KotlinFeature.NullToEmptyCollection).build())
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build()

    fun parse(config: JsonNode?): WebFetchConfig {
        if (config == null || config.isNull || config.isMissingNode) return WebFetchConfig()
        val parsed = try {
            mapper.treeToValue(HttpApiConfigParser.withoutBlankFields(config), WebFetchConfig::class.java)
        } catch (e: UnrecognizedPropertyException) {
            throw IllegalArgumentException("$PREFIX unknown key '${e.propertyName}'", e)
        } catch (e: JacksonException) {
            throw IllegalArgumentException("$PREFIX ${e.originalMessage}", e)
        }
        return validate(parsed)
    }

    private fun validate(config: WebFetchConfig): WebFetchConfig {
        try {
            DomainAllowlist.of(config.allowedDomains)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("$PREFIX 'allowedDomains': ${e.message}", e)
        }
        require(config.maxRedirects in 0..WebFetchConfig.MAX_REDIRECTS_UPPER_BOUND) {
            "$PREFIX 'maxRedirects' must be between 0 and ${WebFetchConfig.MAX_REDIRECTS_UPPER_BOUND}, got ${config.maxRedirects}"
        }
        require(config.maxResponseBytes in WebFetchConfig.MIN_MAX_RESPONSE_BYTES..WebFetchConfig.MAX_RESPONSE_BYTES_UPPER_BOUND) {
            "$PREFIX 'maxResponseBytes' must be between ${WebFetchConfig.MIN_MAX_RESPONSE_BYTES} and " +
                "${WebFetchConfig.MAX_RESPONSE_BYTES_UPPER_BOUND}, got ${config.maxResponseBytes}"
        }
        require(config.timeoutSeconds in 1..WebFetchConfig.TIMEOUT_UPPER_BOUND_SECONDS) {
            "$PREFIX 'timeoutSeconds' must be between 1 and ${WebFetchConfig.TIMEOUT_UPPER_BOUND_SECONDS}, got ${config.timeoutSeconds}"
        }
        require(config.connectTimeoutSeconds in 1..WebFetchConfig.STEP_TIMEOUT_UPPER_BOUND_SECONDS) {
            "$PREFIX 'connectTimeoutSeconds' must be between 1 and ${WebFetchConfig.STEP_TIMEOUT_UPPER_BOUND_SECONDS}, " +
                "got ${config.connectTimeoutSeconds}"
        }
        require(config.readTimeoutSeconds in 1..WebFetchConfig.STEP_TIMEOUT_UPPER_BOUND_SECONDS) {
            "$PREFIX 'readTimeoutSeconds' must be between 1 and ${WebFetchConfig.STEP_TIMEOUT_UPPER_BOUND_SECONDS}, " +
                "got ${config.readTimeoutSeconds}"
        }
        return config
    }

    private const val PREFIX = "Web fetch integration config:"
}
