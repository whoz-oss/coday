package io.whozoss.agentos.casePlugin

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.agentos.caseFlow.CaseContinuationService
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.user.PersonalNamespaceProvisioner
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.security.access.AccessDeniedException
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

/**
 * Tool that continues the current case in a **new** case, in the current namespace or in another one the user can
 * read, exactly as the "Continue in a new case..." menu does (`POST /api/cases/{id}/continue`): the new case holds the
 * conversation as `transcript.md`, and starts with a handoff message that the default agent of the target namespace
 * answers. It returns the reference (`agentos://case/<uuid>`, see [CaseReference]) of the new case, which the user
 * opens: they are not moved there.
 *
 * A thin tool over [CaseContinuationService], which owns every rule (WRITE on the source, no guest, READ on the target,
 * the files and their limit, idempotence). The source is always the current case, never one the LLM names; who is
 * calling comes from the [ToolContext], never from what the LLM sent. The transcript is the conversation as persisted
 * when the tool is called, not the end of the current turn.
 *
 * There is no server-side confirmation, unlike `ShareCase` (a share is irreversible and reaches third parties): this
 * tool creates a case of the user, for the user, and changes nothing else. The agent is told to call it only on the
 * explicit request of the user, or after a proposal they accepted.
 *
 * **Idempotence.** The id of the new case derives from the current case and the tool request that caused the call, so
 * a replayed call (retry, resumed run) returns the same case instead of creating a second one. Without a tool request
 * the id is random, as the REST endpoint without `caseId`.
 *
 * **Depth guard.** The turn that answers the handoff message of a continuation cannot continue again
 * ([CaseContinuationService.isAnsweringHandoff]): a handoff answered by an agent that would hand over again could loop.
 *
 * Refusals are error results whose `errorType` is `MISSING_USER_CONTEXT`, `MISSING_CASE_CONTEXT`,
 * `CONTINUE_DEPTH_EXCEEDED`, `FORBIDDEN`, `NAMESPACE_NOT_FOUND`, `FILES_UNAVAILABLE`, `FILES_TOO_LARGE` or `CONFLICT`.
 * Every one of them comes before anything is written. Any other failure is not caught: like any tool failure, it
 * reaches the agent layer.
 *
 * @param configName The integration config name, used as tool-name prefix.
 */
class ContinueInNewCaseTool(
    configName: String?,
    private val continuationService: CaseContinuationService,
    private val userService: UserService,
) : StandardTool<ContinueInNewCaseTool.Input> {
    /**
     * @param targetNamespace Id or name of the namespace to continue in. Omit for the current namespace.
     * @param includeFiles Whether the files of the case are copied to the new one. False when omitted.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Input(
        val targetNamespace: String? = null,
        val includeFiles: Boolean? = null,
    )

    override val name: String = buildToolName(configName)
    override val version: String = "1.1.0"
    override val paramType: Class<Input> = Input::class.java

    override val description: String =
        "Continue the current case in a NEW case, in the current namespace or in another one the user can read " +
            "(targetNamespace, id or name), as the 'Continue in a new case' menu does. The new case receives the " +
            "conversation as transcript.md (as persisted when you call: up to the user's request, not the end of " +
            "your current turn) and starts with a handoff message answered by the default agent of the target " +
            "namespace; it cannot see this conversation otherwise. A case of a project continued in this namespace stays " +
            "in its project. This case is not changed. Use it only when the " +
            "user explicitly asks, or after you proposed it with QueryUser and the user accepted. Prefer " +
            "CompactContext when the same topic goes on in this case. Copy the files (includeFiles) only when the " +
            "user asks. Returns the reference agentos://case/<uuid> of the new case: give it to the user, who " +
            "opens it; the user is not moved there."

    override val inputSchema: String = INPUT_SCHEMA

    override fun outputSchema(): JsonNode = OUTPUT_SCHEMA

    override suspend fun execute(
        input: Input?,
        context: ToolContext,
    ): ToolExecutionResult {
        val userId =
            context.userId
                ?: return ToolExecutionResult.error(
                    "Continuing a case requires a user context (userId is null).",
                    errorType = "MISSING_USER_CONTEXT",
                )
        val caseId =
            context.caseId
                ?: return ToolExecutionResult.error(
                    "The tool context has no current case to continue.",
                    errorType = "MISSING_CASE_CONTEXT",
                )
        val caller = checkNotNull(userService.findById(userId)) { "Calling user $userId no longer exists" }
        if (continuationService.isAnsweringHandoff(caseId)) {
            return ToolExecutionResult.error(
                "This case was just continued from another one and is answering its handoff message: it cannot be " +
                    "continued again in this turn.",
                errorType = "CONTINUE_DEPTH_EXCEEDED",
            )
        }

        // Read once, only when needed: to resolve a name, to name the target, to list the possible targets.
        val readable by lazy { continuationService.readableNamespaces(caller) }
        val requested = input?.targetNamespace?.trim()?.takeIf { it.isNotEmpty() }
        val targetNamespaceId =
            when (val target = resolveTarget(requested, context.namespaceId) { readable }) {
                is Target.Found -> target.id
                is Target.Refused -> return notFound(target.reason, readable, caller)
            }

        return try {
            val continued =
                continuationService.continueCase(
                    sourceCaseId = caseId,
                    targetNamespaceId = targetNamespaceId,
                    requestedCaseId = requestedCaseId(caseId, context.toolRequestId),
                    includeFiles = input?.includeFiles == true,
                    caller = caller,
                )
            success(
                continued.case.id,
                continued.case.title,
                continued.case.namespaceId,
                continued.case.projectId,
                continued.copiedFiles,
                continued.created,
                readable,
            )
        } catch (e: AccessDeniedException) {
            ToolExecutionResult.error(e.message ?: "Not allowed to continue this case there.", errorType = "FORBIDDEN")
        } catch (e: ResourceNotFoundException) {
            notFound(e.message ?: "Namespace not found: $targetNamespaceId", readable, caller)
        } catch (e: ConflictException) {
            when (e.message) {
                CaseContinuationService.FILES_UNAVAILABLE_MESSAGE ->
                    ToolExecutionResult.error(e.message.orEmpty(), errorType = "FILES_UNAVAILABLE")
                else -> ToolExecutionResult.error(e.message ?: "Conflict.", errorType = "CONFLICT")
            }
        } catch (e: UnprocessableEntityException) {
            ToolExecutionResult.error(e.message ?: "The files are too large to be copied.", errorType = "FILES_TOO_LARGE")
        }
    }

    private sealed interface Target {
        data class Found(
            val id: UUID,
        ) : Target

        data class Refused(
            val reason: String,
        ) : Target
    }

    /**
     * The namespace to continue in: the current one when none is requested, a UUID as is (the service decides whether it
     * exists and is readable), otherwise a name among the namespaces the caller can read, which must designate one.
     */
    private fun resolveTarget(
        requested: String?,
        currentNamespaceId: UUID,
        readable: () -> List<Namespace>,
    ): Target {
        val asId = requested?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        return when {
            requested == null -> Target.Found(currentNamespaceId)
            asId != null -> Target.Found(asId)
            else -> resolveByName(requested, readable())
        }
    }

    private fun resolveByName(
        name: String,
        readable: List<Namespace>,
    ): Target {
        val matching = readable.filter { it.name.trim().equals(name, ignoreCase = true) }
        return when (matching.size) {
            1 -> Target.Found(matching.single().id)
            0 -> Target.Refused("No namespace named '$name' that you can read.")
            else ->
                Target.Refused(
                    "Several namespaces are named '$name', give the id of the one you mean: " +
                        matching.joinToString("; ") { "${it.name} (${it.id})" } + ".",
                )
        }
    }

    /** The same id for the same current case and tool request, so that a replay finds the case it created. */
    private fun requestedCaseId(
        caseId: UUID,
        toolRequestId: String?,
    ): UUID? = toolRequestId?.let { UUID.nameUUIDFromBytes("$caseId:$it".toByteArray(Charsets.UTF_8)) }

    private fun notFound(
        reason: String,
        readable: List<Namespace>,
        caller: User,
    ): ToolExecutionResult {
        val personalKey = PersonalNamespaceProvisioner.namespaceExternalId(caller.externalId)
        val listed =
            readable.take(MAX_LISTED_NAMESPACES).joinToString("; ") { namespace ->
                val personal = if (namespace.externalId == personalKey) ", personal" else ""
                "${namespace.name} (${namespace.id}$personal)"
            }
        val more = (readable.size - MAX_LISTED_NAMESPACES).takeIf { it > 0 }?.let { " ... and $it more" }.orEmpty()
        val targets =
            when {
                readable.isEmpty() -> " You can read no namespace."
                else -> " Namespaces you can continue in: $listed$more."
            }
        return ToolExecutionResult.error(reason + targets, errorType = "NAMESPACE_NOT_FOUND")
    }

    private fun success(
        newCaseId: UUID,
        title: String,
        namespaceId: UUID,
        projectId: UUID?,
        copiedFiles: Int,
        created: Boolean,
        readable: List<Namespace>,
    ): ToolExecutionResult {
        val reference = CaseReference.of(newCaseId)
        val namespaceName = readable.firstOrNull { it.id == namespaceId }?.name ?: namespaceId.toString()
        val lead = if (created) "Continued in a new case:" else "Already continued in"
        val projectPart = projectId?.let { ", project $it" }.orEmpty()
        val rest =
            if (created) {
                "$copiedFiles file(s) copied. The user opens it from this link; this case is unchanged."
            } else {
                "Nothing was created by this call. The user opens it from this link; this case is unchanged."
            }
        return ToolExecutionResult.success(
            output = "$lead $reference (\"$title\", namespace $namespaceName$projectPart). $rest",
            structuredOutput =
                objectMapper.createObjectNode().apply {
                    put("caseId", newCaseId.toString())
                    put("reference", reference)
                    put("title", title)
                    put("namespaceId", namespaceId.toString())
                    put("namespaceName", namespaceName)
                    put("projectId", projectId?.toString())
                    put("copiedFiles", copiedFiles)
                    put("created", created)
                },
        )
    }

    companion object {
        /** Name of the tool, bare or after the `__` that follows its integration config name. */
        const val TOOL_NAME = "ContinueInNewCase"

        /** The most namespaces a `NAMESPACE_NOT_FOUND` refusal lists (a super-admin can read every namespace). */
        const val MAX_LISTED_NAMESPACES = 50

        fun buildToolName(configName: String?): String = configName?.let { "${it}__$TOOL_NAME" } ?: TOOL_NAME

        private val objectMapper = jacksonObjectMapper()

        private val INPUT_SCHEMA =
            """
            {
              "type": "object",
              "properties": {
                "targetNamespace": {
                  "type": "string",
                  "description": "Id or name of the namespace to continue in, one the user can read. Omit to continue in the current namespace."
                },
                "includeFiles": {
                  "type": "boolean",
                  "default": false,
                  "description": "Copy the files of this case to the new one (never its Git workspace, at most 50 MB). Only when the user asked for it."
                }
              },
              "additionalProperties": false
            }
            """.trimIndent()

        /** The `outputSchema`: the new case. */
        val OUTPUT_SCHEMA: JsonNode =
            objectMapper.readTree(
                """
                {
                  "type": "object",
                  "description": "The new case.",
                  "properties": {
                    "caseId": { "type": "string", "format": "uuid" },
                    "reference": { "type": "string", "description": "agentos://case/<uuid>, to give to the user." },
                    "title": { "type": "string" },
                    "namespaceId": { "type": "string", "format": "uuid" },
                    "namespaceName": { "type": "string" },
                    "projectId": { "type": ["string", "null"], "format": "uuid", "description": "Project of the new case, null when it is at the namespace level." },
                    "copiedFiles": { "type": "integer", "description": "Number of files copied by this call." },
                    "created": { "type": "boolean", "description": "False when a replayed call found the case it created before." }
                  },
                  "required": ["caseId", "reference", "title", "namespaceId", "namespaceName", "copiedFiles", "created"]
                }
                """.trimIndent(),
            )
    }
}
