package io.whozoss.agentos.audit

import org.slf4j.LoggerFactory
import org.slf4j.MDC

/**
 * The audit trail of governed connections: one structured event per tool call that goes through a governed
 * connection, and one per change to the configuration that opens or widens such a connection.
 *
 * It is written by the host, in one place, so that every governed connector is covered and plugins carry no audit
 * code. Each field is put in the logging context for the duration of the event: the Logstash encoder of the
 * `docker` profile writes the whole context as JSON fields, next to the case, namespace, agent and user keys
 * already there, and the plain console shows the same fields as `key=value` in the message.
 *
 * What is recorded is who, what, on which integration and which objects, and the outcome. Never the content a tool
 * returned, a free-text query, a token or a secret. The IDs of the objects a list returned are not known to the
 * host, so only the IDs the caller asked for (`fileId`, `calendarId`...) are recorded.
 *
 * Tamper-proof storage is a property of the deployment (an append-only store fed by the log shipper), not of this
 * class: see docs/connection-policies.md.
 */
object AuditLog {
    const val LOGGER_NAME = "AUDIT"
    private const val MAX_VALUE_LENGTH = 254
    private val logger = LoggerFactory.getLogger(LOGGER_NAME)

    /**
     * Writes one event. A null field is left out. Control characters are replaced and values are bounded, so a
     * value chosen by a caller cannot forge a line or flood the log.
     */
    fun record(
        event: String,
        outcome: String,
        fields: Map<String, Any?> = emptyMap(),
    ) {
        val values = linkedMapOf("event" to clean(event), "outcome" to clean(outcome))
        fields.forEach { (key, value) -> value?.let { values[key] = clean(it.toString()) } }
        val previous = values.keys.associateWith { MDC.get(it) }
        try {
            values.forEach { (key, value) -> MDC.put(key, value) }
            logger.info("AUDIT " + values.entries.joinToString(" ") { "${it.key}=${it.value}" })
        } finally {
            previous.forEach { (key, old) -> if (old == null) MDC.remove(key) else MDC.put(key, old) }
        }
    }

    private fun clean(value: String): String =
        value.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().take(MAX_VALUE_LENGTH)
}
