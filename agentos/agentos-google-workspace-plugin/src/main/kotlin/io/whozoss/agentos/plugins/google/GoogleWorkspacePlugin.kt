package io.whozoss.agentos.plugins.google

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.sdk.tool.*
import io.whozoss.agentos.sdk.credential.CredentialType
import org.pf4j.Plugin
import org.pf4j.Extension

class GoogleWorkspacePlugin : Plugin() {
    override fun start() { GoogleNetwork.start() }
    override fun stop() { GoogleNetwork.stop() }
}

/**
 * A curated GET only; no caller-controlled origin, headers, method or body.
 *
 * [content] marks a request for the content of a file (export, `alt=media`): any content type is accepted and the
 * body may be as large as [maxBytes]. A metadata request accepts JSON only, capped at [METADATA_MAX_BYTES].
 */
data class GoogleRequest(
    val path: String,
    val query: Map<String, String> = emptyMap(),
    val content: Boolean = false,
    val maxBytes: Long = METADATA_MAX_BYTES,
) {
    companion object {
        const val METADATA_MAX_BYTES = 262144L
    }
}

/** The raw bytes of an answer: a file may be binary, so the body is decoded only once it is known to be text. */
class GoogleResponse(val status: Int, val contentType: String, val body: ByteArray) {
    constructor(status: Int, contentType: String, body: String) : this(status, contentType, body.toByteArray(Charsets.UTF_8))

    /** The body decoded with the charset of the content type, UTF-8 when it names none. */
    val text: String get() = String(body, GoogleContent.charsetOf(contentType))
}
fun interface GoogleTransport { fun get(request: GoogleRequest, token: String): GoogleResponse }
/**
 * [field] is a schema path built from constant keys and indexes only, [reason] a constant sentence: neither is
 * ever built from a configuration value.
 */
internal class Refusal(val code: String, val field: String? = null, val reason: String? = null) : RuntimeException(code)

/**
 * Raised by [GoogleWorkspaceToolProvider.provideTools]. Its message carries the stable code and the path of the
 * offending field (e.g. `calendar.allowedCalendarIds[0]`), never a configuration value.
 */
class GoogleConfigRefused(val code: String, val field: String? = null, val reason: String? = null) :
    IllegalArgumentException(
        "Google Workspace configuration refused: $code" + (field?.let { " at $it" } ?: "") + (reason?.let { ": $it" } ?: ""),
    ) {
    // No stack trace: nothing about the rejected configuration is worth (or safe) carrying to the host logs.
    override fun fillInStackTrace(): Throwable = this
}
internal fun requireGoverned(condition: Boolean, code: String = "POLICY_DENIED", field: String? = null, reason: String? = null) {
    if (!condition) throw Refusal(code, field, reason)
}

/**
 * The services of Google Workspace this plugin knows how to call. The OAuth scopes each one needs are not known
 * here: they are server configuration, keyed by the name of the service, and handed over by the host.
 */
internal enum class GoogleService(val label: String) {
    DRIVE("Drive"),
    CALENDAR("Calendar"),
    GMAIL("Gmail"),
}

@Extension
class GoogleWorkspaceToolProvider @JvmOverloads constructor(
    /** Builds the transport for the one resource origin the platform policy allows. */
    private val transport: (String) -> GoogleTransport = { GoogleNetwork.transport(it) },
) : ToolPlugin {
    override val integrationType = "GOOGLE_WORKSPACE"
    override val configSchema: JsonNode get() = GooglePolicy.schema
    /**
     * Fail-closed, but never silent: an invalid configuration exposes no tool AND throws, so the host
     * reports the integration as failed to load (instructions notice + case warning) instead of
     * presenting it as an integration that simply has no tools.
     *
     * A service whose Enabled box is not ticked has no tool at all. For a service that is enabled, the platform
     * connection policy must offer it to the bound Auth Setting and name exactly one resource origin, or the
     * integration fails to load. Without a [ToolContext] (save-time validation: no network, no credential) only
     * the configuration itself is checked.
     *
     * The thrown exception carries only a stable refusal code and the schema path of the offending field,
     * with no cause: neither configuration values nor a parser message can reach the host logs, the model
     * or the case.
     */
    override fun provideTools(config: JsonNode?, configName: String?, context: ToolContext?): List<StandardTool<*>> {
        val policy = try {
            requireGoverned(configName != null && configName.matches(Regex("[A-Za-z0-9_-]{1,36}")) && !configName.contains("__"), "INVALID_CONFIG", "name",
                "the configuration name must be 1 to 36 letters, digits, _ or -, without __")
            GooglePolicy.parse(config)
        } catch (e: Exception) {
            val refusal = e as? Refusal
            throw GoogleConfigRefused(refusal?.code ?: "INVALID_CONFIG", refusal?.field, refusal?.reason)
        }
        // A saved configuration names the download directory by the case exchange token, never by a fixed path: the
        // service resolves the token per run, under its permission rules. Only a run sees the resolved path.
        if (context == null && policy.downloadDirectory != null && !GooglePolicy.isTokenDirectory(policy.downloadDirectory)) {
            throw GoogleConfigRefused("INVALID_CONFIG", "drive.downloadDirectory", GooglePolicy.DOWNLOAD_DIRECTORY_RULE)
        }
        val operations = GoogleOperation.entries.filter { policy.enabled(it.service) }
        if (context != null && operations.isNotEmpty()) requireOffered(policy, context)
        return operations.map { GoogleTool(configName!!, it, policy, context, transport) }
    }

    private fun requireOffered(policy: GooglePolicy, context: ToolContext) {
        val capability = context.connectionCapability
            ?: throw GoogleConfigRefused("POLICY_MISSING", "authSettingName",
                "bind an Auth Setting governed by a platform connection policy: the scopes and the Google origin come from it")
        val (services, origins) = try {
            capability.allowedServiceScopes() to capability.allowedResourceOrigins()
        } catch (_: Exception) {
            throw GoogleConfigRefused("POLICY_MISSING", "authSettingName", "the platform connection policy refuses the bound Auth Setting")
        }
        GoogleService.entries.firstOrNull { policy.enabled(it) && it.name !in services }?.let {
            throw GoogleConfigRefused("SERVICE_UNAVAILABLE", "${it.name.lowercase()}.enabled",
                "the platform connection policy does not offer this service to the bound Auth Setting: check the scopes it requests")
        }
        if (origins.size != 1) throw GoogleConfigRefused("POLICY_MISSING", "authSettingName",
            "the platform connection policy must list exactly one resource origin for Google")
    }

    override suspend fun describeNamespace(config: JsonNode?, configName: String?, context: ToolContext?): String? =
        runCatching { GooglePolicy.parse(config) }.getOrNull()
            ?.let { policy -> GoogleService.entries.filter { policy.enabled(it) } }
            ?.takeIf { it.isNotEmpty() }
            ?.let { services ->
                "Google Workspace (${services.joinToString(", ") { it.label }}): governed read-only access. Default deny: only what the " +
                    "configuration allows is visible. Drive files of any type can be read; long or binary files are saved to the case " +
                    "exchange when a download folder is configured. No writes, threads or arbitrary HTTP calls. Other integrations are " +
                    "not governed by this plugin."
            }
}

internal enum class GoogleOperation(val service: GoogleService, val suffix: String, val keys: Set<String>, val required: Set<String>) {
    DRIVE_LIST(GoogleService.DRIVE, "drive_list", setOf("query", "fullText", "mimeType", "folderId"), emptySet()),
    DRIVE_METADATA(GoogleService.DRIVE, "drive_metadata", setOf("fileId"), setOf("fileId")),
    DRIVE_READ(GoogleService.DRIVE, "drive_read", setOf("fileId", "format"), setOf("fileId")),
    CALENDAR_LIST(GoogleService.CALENDAR, "calendar_events", setOf("calendarId", "timeMin", "timeMax"), setOf("calendarId", "timeMin", "timeMax")),
    CALENDAR_GET(GoogleService.CALENDAR, "calendar_event", setOf("calendarId", "eventId"), setOf("calendarId", "eventId")),
    GMAIL_SEARCH(GoogleService.GMAIL, "gmail_search", setOf("query"), emptySet()),
    GMAIL_METADATA(GoogleService.GMAIL, "gmail_metadata", setOf("messageId"), setOf("messageId")),
    GMAIL_READ(GoogleService.GMAIL, "gmail_read", setOf("messageId"), setOf("messageId")),
}

internal class GoogleTool(
    prefix: String,
    private val operation: GoogleOperation,
    private val policy: GooglePolicy,
    private val binding: ToolContext?,
    private val transport: (String) -> GoogleTransport,
) : StandardTool<JsonNode> {
    override val name = "${prefix}__${operation.suffix}"
    override val description = when (operation) {
        GoogleOperation.DRIVE_LIST ->
            "List the Google Drive files this integration allows, by keyword in the name or the content (query), by content only (fullText), by exact MIME type " +
                "(mimeType, e.g. application/pdf or application/vnd.google-apps.spreadsheet) and/or inside one folder (folderId). " +
                "Returns id, name, mimeType, size, modifiedTime and webViewLink. A list that hits a limit fails as a whole: narrow it."
        GoogleOperation.DRIVE_METADATA -> "Metadata of one allowed Google Drive file: id, name, mimeType, size, modifiedTime, webViewLink."
        GoogleOperation.DRIVE_READ ->
            "Read any allowed Google Drive file by fileId, whatever its type. Google Docs come as Markdown, Slides as plain text, " +
                "Drawings as PNG, " +
                (if (policy.downloadDirectory != null) "Sheets as an xlsx file with every tab (open it with readSpreadsheet)" else "Sheets as CSV of the first tab only") +
                "; give format (a MIME type, e.g. application/pdf or text/csv) to export another way. Google Forms cannot be read: Google does not export them. " +
                "Other files are downloaded as they are. Text comes back inline. " +
                if (policy.downloadDirectory != null) {
                    "Long text and binary files (PDF, Office, images...) are saved to the case exchange instead, and the answer gives " +
                        "their savedTo path: open it with the case exchange file tools (readDocument, readAsImage, readSpreadsheet, readFile)."
                } else {
                    "No download folder is configured: long text is truncated, and binary files (PDF, Office, images...) cannot be read."
                }
        else -> "Governed read-only ${operation.suffix}. Returns only authorized objects. No pagination tokens or raw responses. Text reads are bounded; unsupported formats and writes are refused." +
            (if (operation.service == GoogleService.CALENDAR && policy.myCalendar) " Use calendarId 'primary' for the connected user's own calendar." else "")
    }
    override val version = "1.0.0"
    override val paramType = JsonNode::class.java
    override val inputSchema: String = mapper.createObjectNode().apply {
        put("type", "object"); put("additionalProperties", false)
        set<JsonNode>("properties", mapper.createObjectNode().apply {
            operation.keys.forEach { key -> set<JsonNode>(key, mapper.createObjectNode().put("type", "string").put("maxLength", maxLength(key))) }
        })
        set<JsonNode>("required", mapper.valueToTree(operation.required))
    }.toString()

    override suspend fun executeWithJson(json: String?, context: ToolContext): ToolExecutionResult =
        try { execute(mapper.readTree(json ?: "{}"), context) }
        catch (_: Exception) { ToolExecutionResult.error("Google Workspace request refused: INVALID_INPUT", "INVALID_INPUT") }

    /** What the host's connection policy offers right now, read on every call so a policy change applies at once. */
    private class Offered(val services: Map<String, Set<String>>, val origin: String)

    private fun offered(bound: ToolContext): Offered {
        val live = try {
            bound.connectionCapability?.let { it.allowedServiceScopes() to it.allowedResourceOrigins() }
        } catch (_: Exception) {
            null
        }
        requireGoverned(live != null && live.second.size == 1)
        return Offered(live!!.first, live.second.single())
    }

    override suspend fun execute(input: JsonNode?, context: ToolContext): ToolExecutionResult = try {
        policy.validate()
        requireGoverned(policy.enabled(operation.service))
        requireGoverned(input != null && input.isObject, "INVALID_INPUT")
        val args = input!!
        requireGoverned(args.fieldNames().asSequence().all { it in operation.keys }, "UNSUPPORTED")
        requireGoverned(operation.required.all { args.has(it) }, "INVALID_INPUT")
        args.properties().forEach { (k, v) ->
            requireGoverned(v.isTextual && v.textValue().length in 1..maxLength(k) && v.textValue().none { it.isISOControl() }, "INVALID_INPUT")
        }
        args.properties().forEach { (k, v) ->
            // The one alias accepted as an ID: my calendar, and only when the policy allows it.
            val mine = k == "calendarId" && policy.myCalendar && v.textValue() == GooglePolicy.MY_CALENDAR
            if (k.endsWith("Id") && !mine) GooglePolicy.id(v.textValue())
        }
        requireGoverned(binding?.userId != null && context.userId == binding.userId && context.namespaceId == binding.namespaceId, "AUTH_MISSING")
        val offered = offered(binding!!)
        requireGoverned(operation.service.name in offered.services)
        val credential = binding.credentialProvider?.invoke()
        requireGoverned(credential != null && credential.userId == binding.userId && credential.credentialType == CredentialType.OAUTH_TOKENS, "AUTH_MISSING")
        val grant = credential!!.data["scope"]
        val scopes = grant?.split(Regex("\\s+")) ?: emptyList()
        val ceiling = offered.services.values.flatten().toSet()
        // Every granted scope is within what the platform allows, and the grant covers what this service needs.
        requireGoverned(!grant.isNullOrBlank() && scopes.all { it in ceiling } && scopes.containsAll(offered.services.getValue(operation.service.name)), "AUTH_MISSING")
        val token = credential.data["accessToken"]
        requireGoverned(!token.isNullOrBlank() && token.length <= 8192 && token.all { it.code in 33..126 }, "AUTH_MISSING")
        val reader = GoogleReader(policy, transport(offered.origin), token!!)
        val output = reader.execute(operation, args).toString()
        requireGoverned(output.length <= policy.maxOutputChars, "LIMIT_EXCEEDED")
        // Never echo even accidentally returned credential material from a malicious upstream.
        requireGoverned(credential.data.values.filter { it.length >= 4 }.none { output.contains(it) }, "UPSTREAM_ERROR")
        ToolExecutionResult.success(output)
    } catch (e: Refusal) {
        ToolExecutionResult.error("Google Workspace request refused: ${e.code}" + (e.reason?.let { " ($it)" } ?: ""), e.code)
    } catch (_: Exception) {
        ToolExecutionResult.error("Google Workspace request refused: UPSTREAM_ERROR", "UPSTREAM_ERROR")
    }

    companion object {
        private val mapper = jacksonObjectMapper()
        private val SEARCH_KEYS = setOf("query", "fullText")
        private fun maxLength(key: String) = if (key in SEARCH_KEYS) 256 else 254
    }
}
