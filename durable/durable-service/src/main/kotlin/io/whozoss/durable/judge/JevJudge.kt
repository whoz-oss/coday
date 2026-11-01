package io.whozoss.durable.judge

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.JudgeCall
import io.whozoss.durable.domain.JudgeVerdict
import io.whozoss.durable.pipeline.LogGroup
import io.whozoss.durable.store.JudgeLedger
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * The judge backed by jev (TypeSafe System One), as in pi-durable: typed questions (score, noul,
 * choice) answered with probabilities, and code that decides with the thresholds of each command's
 * policy ("code decides thresholds; jev decides judgments"). Commands are versioned JSON under
 * `resources/jev/`; every call lands in the ledger with its resolved model and cost.
 *
 * Selected with `durable.judge.provider=jev` (the default). Without endpoint/model it is disabled and
 * the pipeline runs on rules only.
 */
@Component
@ConditionalOnProperty(prefix = "durable.judge", name = ["provider"], havingValue = "jev", matchIfMissing = true)
class JevJudge(
    properties: DurableProperties,
    private val mapper: ObjectMapper,
    private val ledger: JudgeLedger,
    private val clock: Clock,
    clientOverride: JevClient? = null,
) : Judge {
    private val props = properties.judge
    private val callsBySweep = ConcurrentHashMap<String, AtomicInteger>()
    private val criticalityCommand = JevCommand.load(mapper, "criticality")
    private val sameIncidentCommand = JevCommand.load(mapper, "same-incident")
    private val fixabilityCommand = JevCommand.load(mapper, "fixability")

    private val client: JevClient by lazy {
        clientOverride ?: JevClient(props.baseUrl.trim(), props.apiKey, mapper, Duration.ofSeconds(props.timeoutSeconds))
    }

    override val enabled: Boolean get() = props.configured

    override fun criticality(group: LogGroup, scope: JudgeScope): Judged<Double?> {
        val state = mapper.createObjectNode().set<JsonNode>("group", groupState(group))
        val result = ask(criticalityCommand, state, group.fingerprint, scope) ?: return Judged(null, null)
        val answer = result.answers.path("criticality")
        val levels = criticalityCommand.questions.path("criticality").path("criteria")
        val top = (levels.size() - 1).coerceAtLeast(1)
        val score = (answer.path("score").asDouble() / top).coerceIn(0.0, 1.0)
        val level = levels.path(answer.path("score").asDouble().roundToInt()).asText()
        return Judged(score, verdict(criticalityCommand, "%.2f".format(Locale.ROOT, score), score, "$level (${confidence(answer)})"))
    }

    override fun sameIncident(a: LogGroup, b: String, scope: JudgeScope): Judged<Boolean> {
        val state = mapper.createObjectNode().apply {
            set<JsonNode>("candidate", groupState(a))
            putObject("existing").put("log", b.take(LOG_MAX))
        }
        val result = ask(sameIncidentCommand, state, a.fingerprint, scope) ?: return Judged(false, null)
        val noul = result.answers.path("same").path("noul").asDouble()
        val same = noul >= sameIncidentCommand.policy.path("same_min").asDouble(0.85)
        return Judged(same, verdict(sameIncidentCommand, same.toString(), noul, "P(same) = %.2f".format(Locale.ROOT, noul)))
    }

    override fun fixability(group: LogGroup, scope: JudgeScope): Judged<IncidentCategory> {
        val state = mapper.createObjectNode().set<JsonNode>("group", groupState(group))
        val result = ask(fixabilityCommand, state, group.fingerprint, scope) ?: return Judged(IncidentCategory.UNKNOWN, null)
        val answer = result.answers.path("category")
        val confident = answer.path("confidence").asDouble() >= fixabilityCommand.policy.path("confidence_min").asDouble(0.5)
        val category = if (confident) IncidentCategory.valueOf(answer.path("choice").asText()) else IncidentCategory.UNKNOWN
        val reason = fixabilityCommand.questions.path("category").path("criteria").path(answer.path("choice").asText()).asText() +
            " (${confidence(answer)}${if (confident) "" else ", below policy: left untriaged"})"
        return Judged(category, verdict(fixabilityCommand, category.name, answer.path("confidence").asDouble(), reason))
    }

    /** The evidence jev judges: structured fields plus the scrubbed pattern and two samples. */
    private fun groupState(group: LogGroup) = mapper.createObjectNode().apply {
        put("service", group.service ?: "?")
        put("errorType", group.errorType ?: "?")
        put("status", group.status ?: "?")
        put("occurrences", group.count)
        if (group.frames.isNotEmpty()) putArray("frames").apply { group.frames.take(8).forEach { add(it) } }
        put("pattern", group.pattern.take(LOG_MAX))
        putArray("samples").apply { group.samples.take(2).forEach { add(it.message.take(LOG_MAX)) } }
    }

    private fun confidence(answer: JsonNode) = "confidence %.2f".format(Locale.ROOT, answer.path("confidence").asDouble())

    private fun verdict(command: JevCommand, value: String, score: Double?, reason: String) =
        JudgeVerdict(command = command.name, version = command.version, value = value, score = score, reason = reason, at = clock.instant())

    private fun ask(command: JevCommand, state: JsonNode, fingerprint: String?, scope: JudgeScope): JevResult? {
        if (!enabled) return null
        val budget = scope.sweepId?.let { callsBySweep.computeIfAbsent(it) { AtomicInteger() } }
        if (budget != null && budget.incrementAndGet() > props.maxCallsPerSweep) {
            logger.info { "[Jev] call budget of ${props.maxCallsPerSweep} reached for sweep ${scope.sweepId}: rules only" }
            return null
        }
        val callId = UUID.randomUUID().toString()
        return try {
            val result = client.ask(props.model, state, command.questions)
            ledger.record(
                JudgeCall(
                    id = callId, sweepId = scope.sweepId, incidentFingerprint = fingerprint,
                    command = command.name, version = command.version, model = result.model,
                    tokensIn = result.tokensIn, tokensOut = result.tokensOut,
                    usd = result.reportedUsd ?: price(result.tokensIn, result.tokensOut),
                    ok = true, answer = result.answers.toString(), at = clock.instant(),
                ),
            )
            result
        } catch (e: Exception) {
            logger.warn { "[Jev] ${command.name} failed: ${e.message}" }
            ledger.record(
                JudgeCall(
                    id = callId, sweepId = scope.sweepId, incidentFingerprint = fingerprint,
                    command = command.name, version = command.version, model = props.model,
                    tokensIn = 0, tokensOut = 0, usd = 0.0, ok = false, answer = null,
                    error = e.message?.take(300), at = clock.instant(),
                ),
            )
            null
        }
    }

    /** Used only when the provider reports no cost; jev's catalog price when none is configured. */
    private fun price(tokensIn: Long, tokensOut: Long): Double {
        val unpriced = props.inputUsdPerMillion == 0.0 && props.outputUsdPerMillion == 0.0
        val input = if (unpriced) JEV_INPUT_USD_PER_MILLION else props.inputUsdPerMillion
        val output = if (unpriced) 0.0 else props.outputUsdPerMillion
        return (tokensIn * input + tokensOut * output) / 1_000_000.0
    }

    override fun forget(sweepId: String) {
        callsBySweep.remove(sweepId)
    }

    companion object : KLogging() {
        private const val LOG_MAX = 600

        /** Catalog price of ~typesafe/jev-latest: $0.042 per million input tokens, output free. */
        const val JEV_INPUT_USD_PER_MILLION = 0.042
    }
}
