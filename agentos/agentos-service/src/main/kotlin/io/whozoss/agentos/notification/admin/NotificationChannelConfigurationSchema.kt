package io.whozoss.agentos.notification.admin

import io.whozoss.agentos.sdk.notification.channel.NotificationChannelDescriptor
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

/** One invalid field of a channel configuration. [message] is built from the schema, never from the value. */
data class NotificationFieldError(
    val field: String,
    val code: String,
    val message: String,
)

/** Whether a secret field of a channel holds a stored value. The value itself is never exposed. */
data class NotificationSecretState(
    val field: String,
    val configured: Boolean,
)

/**
 * The subset of JSON Schema a notification channel may use to describe its configuration, and what the service does
 * with it.
 *
 * Supported: a flat `type: object` with `properties` and `required`; per property `type` (`string`, `number`,
 * `integer`, `boolean`), `title`, `description`, `enum`, `format`, `minLength`, `maxLength`, `pattern` (strings),
 * `minimum`, `maximum` (numbers), `default`, and `writeOnly: true`, which marks a secret (strings only, no default).
 * Nothing else is accepted: a nested object, an array or a secret that is not a string fails the startup, naming the
 * channel and the property.
 *
 * The validation is done here rather than by a library so that no message can echo a submitted value: every message
 * is a function of the schema only.
 */
object NotificationChannelConfigurationSchema {
    private val SCALAR_TYPES = setOf("string", "number", "integer", "boolean")
    private val SCHEMA_KEYS =
        setOf("type", "properties", "required", "title", "description", "\$schema", "additionalProperties")
    private val PROPERTY_KEYS =
        setOf(
            "type",
            "title",
            "description",
            "enum",
            "format",
            "minLength",
            "maxLength",
            "pattern",
            "minimum",
            "maximum",
            "default",
            "writeOnly",
        )
    private val mapper = ObjectMapper()

    /** @throws IllegalStateException when the schema of [descriptor] uses more than the supported subset. */
    fun check(descriptor: NotificationChannelDescriptor) {
        val schema = descriptor.configurationSchema ?: return
        val channel = descriptor.id.value

        fun fail(
            property: String?,
            reason: String,
        ): Nothing =
            error(
                "Notification channel '$channel' has an unsupported configuration schema" +
                    (property?.let { " (property '$it')" } ?: "") + ": $reason",
            )

        if (!schema.isObject || schema.path("type").asText() != "object") fail(null, "the root must be of type object")
        schema.propertyNames().forEach { if (it !in SCHEMA_KEYS) fail(null, "unsupported keyword '$it'") }
        val properties = schema.path("properties")
        if (!schema.has("properties") || !properties.isObject) fail(null, "properties must be an object")
        schema.path("required").takeIf { schema.has("required") }?.let { required ->
            if (!required.isArray || required.any { !it.isTextual || !properties.has(it.asText()) }) {
                fail(null, "required must list declared properties")
            }
        }
        properties.properties().forEach { (name, property) ->
            if (!property.isObject) fail(name, "must be an object")
            property.propertyNames().forEach { if (it !in PROPERTY_KEYS) fail(name, "unsupported keyword '$it'") }
            val type = property.path("type").asText()
            if (type !in SCALAR_TYPES) fail(name, "type must be one of ${SCALAR_TYPES.joinToString()}")
            if (property.path("writeOnly").asBoolean(false)) {
                if (type != "string") fail(name, "a writeOnly property must be a string")
                if (property.has("default")) fail(name, "a writeOnly property cannot have a default")
            }
            if (property.has("enum") && !property.path("enum").isArray) fail(name, "enum must be an array")
            property.path("pattern").takeIf { property.has("pattern") }?.let { pattern ->
                if (type != "string" || runCatching { Regex(pattern.asText()) }.isFailure) {
                    fail(name, "pattern must be a valid expression on a string")
                }
            }
        }
    }

    fun secretFields(schema: JsonNode?): Set<String> = properties(schema).filter { it.value.path("writeOnly").asBoolean(false) }.keys

    fun requiredFields(schema: JsonNode?): Set<String> =
        schema
            ?.path("required")
            ?.takeIf { it.isArray }
            ?.toList()
            ?.map { it.asString() }
            ?.toSet()
            .orEmpty()

    /**
     * Validates the non-empty submitted [values]. An empty string, or null, on a secret means "keep" and is skipped;
     * a missing required field is not an error here (it makes the channel not configured, see [missingRequired]).
     */
    fun validate(
        schema: JsonNode,
        values: ObjectNode,
    ): List<NotificationFieldError> {
        val properties = properties(schema)
        val secrets = secretFields(schema)
        return values
            .properties()
            .asSequence()
            .flatMap { (name, value) ->
                val property = properties[name]
                when {
                    property == null -> {
                        sequenceOf(NotificationFieldError(name, UNKNOWN_FIELD, "Unknown field"))
                    }

                    name in secrets && (value.isNull || (value.isTextual && value.asText().isEmpty())) -> {
                        emptySequence()
                    }

                    else -> {
                        validateValue(name, property, value).asSequence()
                    }
                }
            }.toList()
    }

    private fun validateValue(
        name: String,
        property: JsonNode,
        value: JsonNode,
    ): List<NotificationFieldError> {
        val type = property.path("type").asText()
        val typeOk =
            when (type) {
                "string" -> value.isTextual
                "integer" -> value.isIntegralNumber
                "number" -> value.isNumber
                "boolean" -> value.isBoolean
                else -> false
            }
        if (!typeOk) return listOf(NotificationFieldError(name, INVALID_TYPE, "Must be of type $type"))

        val errors = mutableListOf<NotificationFieldError>()
        if (property.path("enum").isArray && property.path("enum").none { it == value }) {
            val allowed = property.path("enum").joinToString { it.asText() }
            errors += NotificationFieldError(name, NOT_ALLOWED, "Must be one of: $allowed")
        }
        if (type == "string") {
            val text = value.asText()
            property.path("minLength").takeIf { it.isIntegralNumber }?.let {
                if (text.length < it.asInt()) {
                    errors += NotificationFieldError(name, TOO_SHORT, "Must be at least ${it.asInt()} characters")
                }
            }
            property.path("maxLength").takeIf { it.isIntegralNumber }?.let {
                if (text.length > it.asInt()) {
                    errors += NotificationFieldError(name, TOO_LONG, "Must be at most ${it.asInt()} characters")
                }
            }
            property.path("pattern").takeIf { it.isTextual }?.let {
                if (!Regex(it.asText()).containsMatchIn(text)) {
                    errors += NotificationFieldError(name, PATTERN_MISMATCH, "Does not have the expected format")
                }
            }
        }
        if (value.isNumber) {
            property.path("minimum").takeIf { it.isNumber }?.let {
                if (value.decimalValue() < it.decimalValue()) {
                    errors += NotificationFieldError(name, TOO_SMALL, "Must be at least ${it.asText()}")
                }
            }
            property.path("maximum").takeIf { it.isNumber }?.let {
                if (value.decimalValue() > it.decimalValue()) {
                    errors += NotificationFieldError(name, TOO_LARGE, "Must be at most ${it.asText()}")
                }
            }
        }
        return errors
    }

    /** True when a required field has no value. A secret counts as present when [values] holds it non-empty. */
    fun missingRequired(
        schema: JsonNode?,
        values: ObjectNode,
    ): Boolean = requiredFields(schema).any { isBlank(values.get(it)) }

    /** The configuration without its secret fields: the only part that may be shown. */
    fun publicValues(
        schema: JsonNode?,
        values: ObjectNode,
    ): ObjectNode {
        val secrets = secretFields(schema)
        val result = mapper.createObjectNode()
        values.properties().forEach { (name, value) -> if (name !in secrets) result.set(name, value) }
        return result
    }

    /** For each secret field, whether a value is stored. */
    fun secretStates(
        schema: JsonNode?,
        values: ObjectNode,
    ): List<NotificationSecretState> = secretFields(schema).sorted().map { NotificationSecretState(it, !isBlank(values.get(it))) }

    private fun isBlank(value: JsonNode?): Boolean = value == null || value.isNull || (value.isTextual && value.asText().isEmpty())

    private fun properties(schema: JsonNode?): Map<String, JsonNode> =
        schema
            ?.path("properties")
            ?.takeIf { it.isObject }
            ?.properties()
            ?.associate { it.key to it.value }
            .orEmpty()

    const val UNKNOWN_FIELD = "UNKNOWN_FIELD"
    const val INVALID_TYPE = "INVALID_TYPE"
    const val NOT_ALLOWED = "NOT_ALLOWED"
    const val TOO_SHORT = "TOO_SHORT"
    const val TOO_LONG = "TOO_LONG"
    const val PATTERN_MISMATCH = "PATTERN_MISMATCH"
    const val TOO_SMALL = "TOO_SMALL"
    const val TOO_LARGE = "TOO_LARGE"
    const val NOT_A_SECRET = "NOT_A_SECRET"
}
