package io.whozoss.durable.judge

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.JudgeCall
import io.whozoss.durable.domain.JudgeVerdict
import io.whozoss.durable.domain.ReadinessAnswer
import io.whozoss.durable.domain.ReadinessCriterion
import io.whozoss.durable.domain.ReadinessVerdict
import io.whozoss.durable.pipeline.Candidate
import io.whozoss.durable.store.JudgeLedger
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Judge backed by any OpenAI-compatible `/v1/chat/completions` endpoint (Requesty, OpenRouter,
 * vLLM, OpenAI…), with a small model. Without configuration it is disabled and every method
 * returns the rules-only default, so the pipeline still runs. Selected with
 * `durable.judge.provider=openai`; the default judge is [JevJudge].
 */
@Component
@ConditionalOnProperty(prefix = "durable.judge", name = ["provider"], havingValue = "openai")
class OpenAiCompatibleJudge(
    properties: DurableProperties,
    private val mapper: ObjectMapper,
    private val ledger: JudgeLedger,
    private val clock: Clock,
) : Judge {
    private val props = properties.judge
    private val callsBySweep = ConcurrentHashMap<String, AtomicInteger>()

    override val enabled: Boolean get() = props.configured

    private val rest: RestClient by lazy {
        val factory = SimpleClientHttpRequestFactory().apply {
            setConnectTimeout(Duration.ofSeconds(props.timeoutSeconds))
            setReadTimeout(Duration.ofSeconds(props.timeoutSeconds))
        }
        val builder = RestClient.builder().requestFactory(factory).baseUrl(props.baseUrl.trimEnd('/'))
        if (props.apiKey.isNotBlank()) builder.defaultHeader("Authorization", "Bearer ${props.apiKey}")
        builder.build()
    }

    override fun criticality(group: Candidate, scope: JudgeScope): Judged<Double?> {
        val answer = ask(JudgeCommand.CRITICALITY, describe(group), group.fingerprint, scope) ?: return Judged(null, null)
        val score = answer.json.path("score").asDouble(Double.NaN).takeIf { !it.isNaN() }?.coerceIn(0.0, 1.0)
        return Judged(score, answer.verdict(score?.toString() ?: "?", score))
    }

    override fun sameIncident(a: Candidate, b: String, scope: JudgeScope): Judged<Boolean> {
        val prompt = "Group A:\n${describe(a)}\n\nGroup B:\n<log>\n$b\n</log>"
        val answer = ask(JudgeCommand.SAME_INCIDENT, prompt, a.fingerprint, scope) ?: return Judged(false, null)
        val same = answer.json.path("same").asBoolean(false)
        return Judged(same, answer.verdict(same.toString(), null))
    }

    override fun fixability(group: Candidate, scope: JudgeScope): Judged<IncidentCategory> {
        val answer = ask(JudgeCommand.FIXABILITY, describe(group), group.fingerprint, scope)
            ?: return Judged(IncidentCategory.UNKNOWN, null)
        val category = runCatching { IncidentCategory.valueOf(answer.json.path("category").asText().uppercase()) }
            .getOrDefault(IncidentCategory.UNKNOWN)
        return Judged(category, answer.verdict(category.name, null))
    }

    /**
     * Readiness of a ticket (command `readiness`): the criteria of the watch, then the ticket between `<ticket>` tags
     * (untrusted data, which cannot close the tag). A verdict that is none of the three, or no JSON, is no answer.
     */
    override fun readiness(ticket: Candidate, criteria: List<ReadinessCriterion>, scope: JudgeScope): Judged<ReadinessAnswer?> {
        val text = ticket.ticketText()
        val prompt = buildString {
            appendLine("Criteria (id, required or optional, what the ticket must provide):")
            criteria.forEach { appendLine("- ${it.id} (${if (it.required) "required" else "optional"}): ${it.description.ifBlank { it.id }}") }
            appendLine()
            appendLine("<ticket>")
            appendLine(JudgeCommand.fenced("summary: ${text.summary.take(SUMMARY_MAX)}"))
            text.type?.let { appendLine(JudgeCommand.fenced("type: $it")) }
            text.priority?.let { appendLine(JudgeCommand.fenced("priority: $it")) }
            if (text.components.isNotEmpty()) appendLine(JudgeCommand.fenced("components: ${text.components.take(10).joinToString()}"))
            if (text.labels.isNotEmpty()) appendLine(JudgeCommand.fenced("labels: ${text.labels.take(20).joinToString()}"))
            appendLine("description:")
            appendLine(JudgeCommand.fenced(text.description.take(TICKET_MAX)))
            append("</ticket>")
        }
        val answer = ask(JudgeCommand.READINESS, prompt, ticket.fingerprint, scope) ?: return Judged(null, null)
        val verdict = runCatching { ReadinessVerdict.valueOf(answer.json.path("verdict").asText().trim().uppercase()) }.getOrNull()
            ?: return Judged(null, null)
        val missing = answer.json.path("missing").map { it.asText().trim() }.filter { it.isNotEmpty() }
        return Judged(ReadinessAnswer(verdict, missing, answer.json.path("reason").textValue()), answer.verdict(verdict.name, null))
    }

    /** Structured fields and the normalised pattern only: raw log samples are never sent to the judge. */
    private fun describe(group: Candidate): String = buildString {
        appendLine("service: ${group.service ?: "?"}")
        appendLine("error type: ${group.errorType ?: "?"}")
        appendLine("occurrences in window: ${group.count}")
        if (group.frames.isNotEmpty()) appendLine("top frames: ${group.frames.joinToString(" < ")}")
        appendLine("<log>")
        appendLine(group.pattern.take(600))
        append("</log>")
    }

    private inner class Answer(val command: JudgeCommand, val json: JsonNode) {
        fun verdict(value: String, score: Double?) = JudgeVerdict(
            command = command.id,
            version = command.version,
            value = value,
            score = score,
            reason = json.path("reason").textValue(),
            at = clock.instant(),
        )
    }

    private fun ask(command: JudgeCommand, content: String, fingerprint: String?, scope: JudgeScope): Answer? {
        if (!enabled) return null
        val budget = scope.sweepId?.let { callsBySweep.computeIfAbsent(it) { AtomicInteger() } }
        if (budget != null && budget.incrementAndGet() > props.maxCallsPerSweep) {
            logger.info { "[Judge] call budget of ${props.maxCallsPerSweep} reached for sweep ${scope.sweepId}: rules only" }
            return null
        }
        val body = mapper.createObjectNode().apply {
            put("model", props.model)
            put("temperature", 0)
            put("max_tokens", 200)
            putObject("response_format").put("type", "json_object")
            putArray("messages").apply {
                addObject().put("role", "system").put("content", command.systemPrompt)
                addObject().put("role", "user").put("content", "${command.instruction}\n\n$content")
            }
        }
        val callId = UUID.randomUUID().toString()
        return try {
            val response = rest.post().uri("/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(JsonNode::class.java) ?: error("empty response")
            val text = response.path("choices").path(0).path("message").path("content").asText()
            val usage = response.path("usage")
            val tokensIn = usage.path("prompt_tokens").asLong(0)
            val tokensOut = usage.path("completion_tokens").asLong(0)
            val json = mapper.readTree(extractJson(text))
            ledger.record(
                JudgeCall(
                    id = callId, sweepId = scope.sweepId, incidentFingerprint = fingerprint,
                    command = command.id, version = command.version, model = props.model,
                    tokensIn = tokensIn, tokensOut = tokensOut, usd = price(tokensIn, tokensOut),
                    ok = true, answer = json.toString(), at = clock.instant(),
                ),
            )
            Answer(command, json)
        } catch (e: Exception) {
            logger.warn { "[Judge] ${command.id} failed: ${e.message}" }
            ledger.record(
                JudgeCall(
                    id = callId, sweepId = scope.sweepId, incidentFingerprint = fingerprint,
                    command = command.id, version = command.version, model = props.model,
                    tokensIn = 0, tokensOut = 0, usd = 0.0, ok = false, answer = null,
                    error = e.message?.take(300), at = clock.instant(),
                ),
            )
            null
        }
    }

    private fun price(tokensIn: Long, tokensOut: Long): Double =
        (tokensIn * props.inputUsdPerMillion + tokensOut * props.outputUsdPerMillion) / 1_000_000.0

    override fun forget(sweepId: String) {
        callsBySweep.remove(sweepId)
    }

    companion object : KLogging() {
        private const val SUMMARY_MAX = 300
        private const val TICKET_MAX = 3000
        /** Models sometimes wrap the JSON in a code fence or a sentence: keep the outermost object. */
        fun extractJson(text: String): String {
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            return if (start >= 0 && end > start) text.substring(start, end + 1) else "{}"
        }
    }
}
