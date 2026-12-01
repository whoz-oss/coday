package io.whozoss.factory.workflow.domain

import java.math.BigInteger

/**
 * Launch inputs a workflow definition may declare (optional top-level `inputs` array).
 *
 * The declaration is part of the canonical definition (and of its hash), so it is immutable per version like the
 * steps. A definition without an `inputs` key keeps the historical contract: one implicit, optional, free-text
 * `ticket` parameter (see [WorkflowLaunchInputs.validate]). `"inputs": []` explicitly accepts no parameter.
 */
enum class WorkflowInputType(val wire: String) {
    TEXT("text"),
    INTEGER("integer"),
    TICKET("ticket"),
    ;

    companion object {
        fun fromWire(value: Any?): WorkflowInputType? = entries.firstOrNull { it.wire == value }
    }
}

/** One declared launch input. [name] `ticket` keeps its special meaning (the run ticket). */
data class WorkflowInputDefinition(
    val name: String,
    val label: String,
    val type: WorkflowInputType,
    val required: Boolean = false,
    val help: String? = null,
) {
    /** Normalized definition fragment: `required` is always explicit, `help` only when present. */
    fun toJson(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "name" to name,
        "label" to label,
        "type" to type.wire,
        "required" to required,
    ).apply { help?.let { put("help", it) } }
}

/** Declaration and validation of the create-run `parameters` against the pinned definition. */
object WorkflowLaunchInputs {

    /** Name of the input carrying the run ticket (instance `ticket`, branch name, brief, title prefix). */
    const val TICKET = "ticket"

    private const val TEXT_MAX = 256
    private const val LEGACY_TICKET_MAX = 64
    private const val INTEGER_MAX = 999_999_999_999L
    private val DIGITS = Regex("^[1-9][0-9]{0,11}$")

    /** Pattern of a declared input name. */
    val NAME_PATTERN = Regex("^[a-z][A-Za-z0-9_]{0,63}$")

    /**
     * Inputs declared by a normalized definition, or `null` when it has no `inputs` key (legacy contract).
     */
    fun declaredInputs(definition: Map<String, Any?>): List<WorkflowInputDefinition>? {
        if (!definition.containsKey("inputs")) return null
        val raw = definition["inputs"] as? List<*> ?: return null
        return raw.mapNotNull { entry ->
            val item = (entry as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value } ?: return@mapNotNull null
            WorkflowInputDefinition(
                name = item["name"] as? String ?: return@mapNotNull null,
                label = item["label"] as? String ?: return@mapNotNull null,
                type = WorkflowInputType.fromWire(item["type"]) ?: return@mapNotNull null,
                required = item["required"] as? Boolean ?: false,
                help = item["help"] as? String,
            )
        }
    }

    /**
     * Validates the raw create-run [values] against the [declared] inputs (`null` = legacy contract) and returns the
     * normalized, non-blank values: text trimmed, integers as [Long], tickets trimmed. Throws an
     * `INVALID_START_REQUEST` [WorkflowException] on an unknown parameter, a missing required input or a badly typed value.
     */
    fun validate(declared: List<WorkflowInputDefinition>?, values: Map<String, Any?>): Map<String, Any?> {
        val inputs = declared ?: listOf(LEGACY_TICKET)
        val unsupported = values.keys - inputs.map { it.name }.toSet()
        if (unsupported.isNotEmpty()) {
            throw invalid("Unsupported workflow parameters: ${unsupported.sorted().joinToString()}.")
        }
        val normalized = linkedMapOf<String, Any?>()
        for (input in inputs) {
            val value = normalize(input, values[input.name], legacy = declared == null)
            when {
                value != null -> normalized[input.name] = value
                input.required -> throw invalid("Input '${input.name}' is required.")
            }
        }
        return normalized
    }

    /** The run ticket carried by [values]: a trimmed string, or an integral number as its decimal string. */
    fun ticketOf(values: Map<String, Any?>): String? = when (val raw = values[TICKET]) {
        is String -> raw.trim().takeIf { it.isNotEmpty() }
        else -> integralOf(raw)?.toString()
    }

    private val LEGACY_TICKET = WorkflowInputDefinition(TICKET, "Ticket", WorkflowInputType.TEXT, required = false)

    private fun normalize(input: WorkflowInputDefinition, raw: Any?, legacy: Boolean): Any? {
        if (raw == null) return null
        return when (input.type) {
            WorkflowInputType.TEXT -> {
                val maximum = if (legacy) LEGACY_TICKET_MAX else TEXT_MAX
                val text = (raw as? String)?.trim()
                    ?: throw invalid("Input '${input.name}' must be a text of at most $maximum characters.")
                if (text.length > maximum) {
                    throw invalid("Input '${input.name}' must be a text of at most $maximum characters.")
                }
                text.takeIf { it.isNotEmpty() }
            }
            WorkflowInputType.INTEGER -> {
                if (raw is String && raw.isBlank()) return null
                val number = (raw as? String)?.trim()?.takeIf { DIGITS.matches(it) }?.toLong() ?: integralOf(raw)
                number?.takeIf { it in 1..INTEGER_MAX }
                    ?: throw invalid("Input '${input.name}' must be a positive integer.")
            }
            WorkflowInputType.TICKET -> {
                val text = (raw as? String)?.trim()
                    ?: throw invalid("Input '${input.name}' must be a ticket reference.")
                if (text.isEmpty()) return null
                text.takeIf { WorkflowTicket.PATTERN.matches(it) }
                    ?: throw invalid("Input '${input.name}' must be a ticket reference.")
            }
        }
    }

    private fun integralOf(raw: Any?): Long? = when (raw) {
        is Int, is Long, is Short, is Byte -> (raw as Number).toLong()
        is BigInteger -> raw.takeIf { it.bitLength() < 63 }?.toLong()
        is Double -> raw.takeIf { it == Math.floor(it) && !it.isInfinite() }?.toLong()
        is Float -> raw.takeIf { it == Math.floor(it.toDouble()).toFloat() && !it.isInfinite() }?.toLong()
        else -> null
    }

    private fun invalid(message: String) = workflowException(WorkflowErrorCodes.INVALID_START_REQUEST, message)
}
