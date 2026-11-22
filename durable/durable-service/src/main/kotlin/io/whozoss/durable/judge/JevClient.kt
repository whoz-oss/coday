package io.whozoss.durable.judge

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow

/** A jev command: typed questions and the policy thresholds code applies to the answers. */
data class JevCommand(
    val name: String,
    val version: String,
    val questions: ObjectNode,
    val policy: JsonNode,
) {
    companion object {
        /** Commands live as JSON under `jev/<name>.json` on the classpath, never inline. */
        fun load(mapper: ObjectMapper, name: String): JevCommand {
            val stream = requireNotNull(JevCommand::class.java.getResourceAsStream("/jev/$name.json")) { "jev command $name not found" }
            val node = stream.use { mapper.readTree(it) }
            return JevCommand(
                name = node.path("name").asText(),
                version = node.path("version").asText(),
                questions = node.path("questions") as ObjectNode,
                policy = node.path("policy"),
            )
        }
    }
}

/** One System One exchange: the answers keyed by question id, the resolved model and the usage. */
data class JevResult(val model: String, val answers: JsonNode, val tokensIn: Long, val tokensOut: Long, val reportedUsd: Double?)

class JevContractException(message: String) : RuntimeException(message)

/**
 * TypeSafe System One client (pi-durable's jev client, in Kotlin): POST `{model, state, questions}`,
 * get one typed answer per question. When the endpoint ends with `/chat/completions` (a gateway
 * such as Requesty), the state is the user message and the questions go in
 * `response_format: {type: questions}`; the answers come back as JSON in the message.
 *
 * Retries 429/502/503/529 with exponential backoff; every answer is validated against the questions
 * (type, ranges, distributions summing to one, declared options only) before it is trusted.
 */
class JevClient(
    private val endpoint: String,
    private val apiKey: String,
    private val mapper: ObjectMapper,
    timeout: Duration,
    private val retryDelayMs: Long = 500,
) {
    private val http = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build()
    private val requestTimeout = timeout
    private val chat = endpoint.trimEnd('/').endsWith("/chat/completions")

    fun ask(model: String, state: JsonNode, questions: ObjectNode): JevResult {
        val body = requestBody(mapper, chat, model, state, questions)
        val request = HttpRequest.newBuilder(URI.create(endpoint))
            .timeout(requestTimeout)
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $apiKey")
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
            .build()

        for (attempt in 1..MAX_ATTEMPTS) {
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            val status = response.statusCode()
            if (status in RETRY_STATUSES && attempt < MAX_ATTEMPTS) {
                Thread.sleep(min(8_000L, (retryDelayMs * 2.0.pow(attempt - 1)).toLong()))
                continue
            }
            if (status !in 200..299) {
                val hint = when (status) {
                    401 -> " Check DURABLE_JUDGE_API_KEY."
                    402 -> " Check account credits."
                    403 -> " The key may not be allowed to use this model."
                    else -> ""
                }
                error("jev HTTP $status.$hint")
            }
            val json = runCatching { mapper.readTree(response.body()) }.getOrElse { throw JevContractException("Invalid response JSON.") }
            return parse(mapper, chat, json, questions)
        }
        error("jev retries exhausted")
    }

    companion object {
        private val RETRY_STATUSES = setOf(429, 502, 503, 529)
        private const val MAX_ATTEMPTS = 3

        /**
         * The request jev takes: `{model, state, questions}`, or for a gateway (`chat` = the endpoint ends with `/chat/completions`) the
         * state as the user message and the questions in `response_format: {type: questions}`. Shared by the direct client and by the
         * AgentOS route (the same body goes through the `JEV` integration).
         */
        fun requestBody(mapper: ObjectMapper, chat: Boolean, model: String, state: JsonNode, questions: ObjectNode): ObjectNode =
            if (chat) {
                mapper.createObjectNode().apply {
                    put("model", model)
                    putArray("messages").addObject().put("role", "user").put("content", mapper.writeValueAsString(state))
                    putObject("response_format").put("type", "questions").set<JsonNode>("questions", questions)
                }
            } else {
                mapper.createObjectNode().apply {
                    put("model", model)
                    set<JsonNode>("state", state)
                    set<JsonNode>("questions", questions)
                }
            }

        /** Reads jev's answer (envelope, usage) and validates its answers against [questions]: nothing is trusted before that. */
        fun parse(mapper: ObjectMapper, chat: Boolean, json: JsonNode, questions: ObjectNode): JevResult {
            val result = if (chat) fromChat(mapper, json) else fromSystemOne(json)
            validate(result.answers, questions)
            return result
        }

        private fun fromSystemOne(json: JsonNode): JevResult {
            val usage = json.path("usage")
            return JevResult(
                model = json.path("model").asText(""),
                answers = json.path("answers"),
                tokensIn = usage.path("input_tokens").asLong(-1),
                tokensOut = usage.path("output_tokens").asLong(-1),
                reportedUsd = cost(usage.path("cost")),
            ).also { requireEnvelope(it) }
        }

        private fun fromChat(mapper: ObjectMapper, json: JsonNode): JevResult {
            val content = json.path("choices").path(0).path("message").path("content").asText("")
            val answers = runCatching { mapper.readTree(content) }.getOrElse { throw JevContractException("Invalid answers JSON in the message.") }
            val usage = json.path("usage")
            return JevResult(
                model = json.path("model").asText(""),
                answers = answers,
                tokensIn = usage.path("prompt_tokens").asLong(0),
                tokensOut = usage.path("completion_tokens").asLong(0),
                reportedUsd = cost(usage.path("cost")),
            ).also { requireEnvelope(it) }
        }

        private fun requireEnvelope(result: JevResult) {
            if (result.model.isBlank() || !result.answers.isObject) throw JevContractException("Invalid response envelope: expected model and answers.")
            if (result.tokensIn < 0 || result.tokensOut < 0) throw JevContractException("Invalid response usage.")
        }

        private fun cost(node: JsonNode): Double? = node.takeIf { it.isNumber }?.asDouble()?.takeIf { it.isFinite() && it >= 0 }

        private fun unit(node: JsonNode): Boolean = node.isNumber && node.asDouble() in 0.0..1.0

        /** Strict contract, mirrored from pi-durable's validateResponse. */
        fun validate(answers: JsonNode, questions: ObjectNode) {
            questions.properties().forEach { (id, question) ->
                val type = question.path("type").asText()
                val answer = answers.path(id)
                if (!answer.isObject || answer.path("type").asText() != type) throw JevContractException("Missing or mismatched answer: $id")
                if (type == "noul") {
                    if (!unit(answer.path("noul"))) throw JevContractException("Invalid noul: $id")
                    return@forEach
                }
                val probabilities = answer.path("probabilities")
                if (!unit(answer.path("confidence")) || !probabilities.isObject) throw JevContractException("Invalid distribution: $id")
                val criteria = question.path("criteria")
                val keys = if (type == "choice") criteria.fieldNames().asSequence().toList() else (0 until criteria.size()).map { it.toString() }
                if (probabilities.size() != keys.size || !keys.all { unit(probabilities.path(it)) }) {
                    throw JevContractException("Distribution keys must match the declared criteria: $id")
                }
                val sum = keys.sumOf { probabilities.path(it).asDouble() }
                if (abs(sum - 1) > 0.025) throw JevContractException("Distribution does not sum to one: $id ($sum)")
                if (type == "choice" && answer.path("choice").asText() !in keys) throw JevContractException("Undeclared choice returned: $id")
                if (type == "score") {
                    val score = answer.path("score")
                    if (!score.isNumber || score.asDouble() < 0 || score.asDouble() > keys.size - 1) throw JevContractException("Score out of range: $id")
                }
            }
        }
    }
}
