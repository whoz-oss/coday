package io.whozoss.durable.pipeline

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper

/**
 * The structured answer of the architect, read and CHECKED by code. The architect is an LLM whose input is untrusted: nothing it says is used as is.
 *
 * - a missing or unparseable object, an unknown classification or an empty summary is [Parsed.Invalid] (the failure is then reported as not analysed,
 *   never guessed);
 * - the evidence references it cites must be ids of the evidence it was shown, the others are dropped;
 * - a TECHNICAL classification without a valid cited reference is downgraded to UNCERTAIN (a Jira ticket must rest on evidence), and so is any
 *   classification when Factory gave no evidence at all;
 * - a cause is ESTABLISHED only when the architect says so, cites evidence for it AND the evidence was complete; otherwise it is a hypothesis;
 * - every text is scrubbed of secrets, flattened to one line, kept free of fences and bounded.
 */
object ArchitectAnswers {
    sealed interface Parsed {
        data class Ok(
            val classification: DiagnosisClass,
            val summary: String,
            val cause: String?,
            val causeEstablished: Boolean,
            val remediation: String?,
            val refs: List<String>,
            val notes: List<String>,
        ) : Parsed

        data class Invalid(val reason: String) : Parsed
    }

    private val mapper = ObjectMapper()

    fun parse(text: String, evidenceIds: List<String>, evidenceComplete: Boolean): Parsed {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return Parsed.Invalid("the answer holds no JSON object")
        val node: JsonNode = try {
            mapper.readTree(text.substring(start, end + 1))
        } catch (e: Exception) {
            return Parsed.Invalid("the answer is not valid JSON")
        }
        if (!node.isObject) return Parsed.Invalid("the answer is not a JSON object")

        val declared = node.path("classification").asText("").trim().uppercase().replace('-', '_').replace(' ', '_')
        var classification = DiagnosisClass.entries.firstOrNull { it.name == declared }
            ?: return Parsed.Invalid("unknown classification '${clean(declared, 40)}' (expected TECHNICAL, NON_TECHNICAL or UNCERTAIN)")
        val summary = clean(node.path("summary").asText(""), SUMMARY_MAX)
        if (summary.isEmpty()) return Parsed.Invalid("the answer has no summary")

        val notes = mutableListOf<String>()
        val allowed = evidenceIds.toSet()
        val cited = node.path("evidenceRefs").takeIf { it.isArray }?.mapNotNull { it.textValue()?.trim()?.uppercase() }.orEmpty().distinct()
        val refs = cited.filter { it in allowed }.take(MAX_REFS)
        if (cited.size > refs.size) notes += "${cited.size - refs.size} cited reference(s) are not in the evidence and were ignored"

        var established = node.path("causeConfidence").asText("").trim().equals("ESTABLISHED", ignoreCase = true)
        if (evidenceIds.isEmpty()) {
            if (classification != DiagnosisClass.UNCERTAIN) notes += "Factory returned no evidence: the classification is UNCERTAIN"
            classification = DiagnosisClass.UNCERTAIN
            established = false
        }
        if (classification == DiagnosisClass.TECHNICAL && refs.isEmpty()) {
            notes += "no valid evidence is cited: not classified as technical"
            classification = DiagnosisClass.UNCERTAIN
        }
        if (established && refs.isEmpty()) {
            notes += "the cause is a hypothesis: no valid evidence is cited for it"
            established = false
        }
        if (established && !evidenceComplete) {
            notes += "the cause is a hypothesis: the evidence read from Factory is incomplete"
            established = false
        }
        return Parsed.Ok(
            classification = classification,
            summary = summary,
            cause = clean(node.path("cause").asText(""), CAUSE_MAX).ifEmpty { null },
            causeEstablished = established,
            remediation = clean(node.path("remediation").asText(""), REMEDIATION_MAX).ifEmpty { null },
            refs = refs,
            notes = notes,
        )
    }

    /** Scrubbed of secrets, one line, no fence, no control character, bounded: what comes out of the architect never changes the shape of what it is put in. */
    fun clean(raw: String, max: Int): String =
        Scrubber.scrub(raw).replace("```", "'''").replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ").replace(Regex("\\s+"), " ").trim().take(max)

    const val SUMMARY_MAX = 600
    const val CAUSE_MAX = 800
    const val REMEDIATION_MAX = 800
    const val MAX_REFS = 8
}
