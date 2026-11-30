package io.whozoss.agentos.casePlugin

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

/**
 * Tool that shares a case with other members of its namespace: it gives each of them the MEMBER or ADMIN role on
 * the case, as the Share dialog does (`PATCH /api/cases/{id}/members`).
 *
 * The target is the case given by `caseId`, by default the case the tool runs in. Who is calling, in which
 * namespace and from which case comes from the [ToolContext], never from what the LLM sent. Every rule (the caller
 * must be able to manage the case, the users must exist and belong to the namespace, the caller's own entry is
 * ignored) is owned by [CaseSharingService]; the tool only validates its input, hands the request over and turns a
 * refusal ([CaseShareRefusedException]) into an error result whose `errorType` is the refusal reason. Any other
 * failure is not caught: like any tool failure, it reaches the agent layer.
 *
 * The tool only grants or changes roles. It never removes anyone.
 *
 * @param configName The integration config name, used as tool-name prefix.
 */
class ShareCaseTool(
    configName: String?,
    private val caseSharingService: CaseSharingService,
) : StandardTool<ShareCaseTool.Input> {
    /**
     * @param caseId Case to share, a UUID. Omit to share the case the tool runs in.
     * @param members The users to share with. Required, not empty.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Input(
        val caseId: String? = null,
        val members: List<Member>?,
    )

    /**
     * One user to share with: exactly one of [userId] and [externalId] (a blank one counts as absent).
     *
     * @param userId Internal id of the user, a UUID.
     * @param externalId External id of the user, usually their email.
     * @param role `MEMBER` (default) or `ADMIN`, in any casing.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Member(
        val userId: String? = null,
        val externalId: String? = null,
        val role: String? = null,
    )

    override val name: String = buildToolName(configName)
    override val version: String = "1.0.0"
    override val paramType: Class<Input> = Input::class.java

    override val description: String =
        "Share a case with other members of the current namespace: each user given gets the MEMBER role (can read " +
            "the case and take part in it) or the ADMIN role (can also share and manage it). By default the " +
            "current case is shared; pass caseId to share another one. Users are designated by userId or by " +
            "externalId (usually their email). Only users who already belong to the namespace can be invited. " +
            "The current user must be able to manage the case. The tool never removes anyone, and ignores the " +
            "current user if given. A user who is a guest of the case (no role on the namespace) can only be MEMBER. " +
            "If any user cannot be shared with, nothing is shared. It returns the members " +
            "of the case after the change."

    override val inputSchema: String = INPUT_SCHEMA

    override fun outputSchema(): JsonNode = OUTPUT_SCHEMA

    override suspend fun execute(
        input: Input?,
        context: ToolContext,
    ): ToolExecutionResult {
        val callerId =
            context.userId
                ?: return ToolExecutionResult.error(
                    "Sharing a case requires a user context (userId is null).",
                    errorType = "MISSING_USER_CONTEXT",
                )
        val given = input?.members
        if (given.isNullOrEmpty()) {
            return ToolExecutionResult.error("members is required and must not be empty.", errorType = "MISSING_INPUT")
        }
        val entries = given.map { toEntry(it) ?: return invalidMember(it) }
        val caseId =
            when (val raw = input?.caseId?.takeIf { it.isNotBlank() }) {
                null -> {
                    context.caseId
                        ?: return ToolExecutionResult.error(
                            "No caseId was given and the tool context has no current case.",
                            errorType = "MISSING_CASE_CONTEXT",
                        )
                }

                else -> {
                    runCatching { UUID.fromString(raw) }.getOrNull()
                        ?: return ToolExecutionResult.error("caseId must be a valid UUID.", errorType = "INVALID_INPUT")
                }
            }

        return try {
            val members =
                caseSharingService.share(
                    CaseShareRequest(
                        callerUserId = callerId,
                        callerNamespaceId = context.namespaceId,
                        caseId = caseId,
                        members = entries,
                    ),
                )
            ToolExecutionResult.success(
                output =
                    "Case $caseId is now shared with ${members.size} user(s): " +
                        members.joinToString { "${it.externalId} (${it.role})" },
                structuredOutput = objectMapper.valueToTree(members),
            )
        } catch (refusal: CaseShareRefusedException) {
            ToolExecutionResult.error(refusal.message, errorType = refusal.reason.name)
        }
    }

    /** The entry for [member], or null when it is not valid: not exactly one designation, or a bad id or role. */
    private fun toEntry(member: Member): CaseShareEntry? {
        val userId = member.userId?.takeIf { it.isNotBlank() }
        val externalId = member.externalId?.takeIf { it.isNotBlank() }
        val role =
            when (member.role?.uppercase()) {
                null, "MEMBER" -> PermissionRelation.MEMBER
                "ADMIN" -> PermissionRelation.ADMIN
                else -> null
            }
        val parsedUserId = userId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val designatesOne = (userId == null) != (externalId == null)
        return when {
            role == null || !designatesOne -> null
            userId != null && parsedUserId == null -> null
            else -> CaseShareEntry(userId = parsedUserId, externalId = externalId, role = role)
        }
    }

    private fun invalidMember(member: Member): ToolExecutionResult =
        ToolExecutionResult.error(
            "Invalid member $member: give exactly one of userId (a UUID) or externalId, and a role that is MEMBER or ADMIN.",
            errorType = "INVALID_INPUT",
        )

    companion object {
        /** Name of the tool, bare or after the `__` that follows its integration config name. */
        const val TOOL_NAME = "ShareCase"

        fun buildToolName(configName: String?): String = configName?.let { "${it}__$TOOL_NAME" } ?: TOOL_NAME

        private val objectMapper = jacksonObjectMapper()

        private val INPUT_SCHEMA =
            """
            {
              "type": "object",
              "properties": {
                "caseId": {
                  "type": "string",
                  "format": "uuid",
                  "description": "Case to share. Omit to share the current case."
                },
                "members": {
                  "type": "array",
                  "minItems": 1,
                  "description": "The users to share the case with.",
                  "items": {
                    "type": "object",
                    "properties": {
                      "userId": {
                        "type": "string",
                        "format": "uuid",
                        "description": "Internal id of the user, as returned by another tool."
                      },
                      "externalId": {
                        "type": "string",
                        "description": "External id of the user, usually their email."
                      },
                      "role": {
                        "type": "string",
                        "enum": ["MEMBER", "ADMIN"],
                        "default": "MEMBER"
                      }
                    },
                    "additionalProperties": false
                  }
                }
              },
              "required": ["members"],
              "additionalProperties": false
            }
            """.trimIndent()

        /** The `outputSchema`: the members of the case after the change, as `MemberItem`s. */
        val OUTPUT_SCHEMA: JsonNode =
            objectMapper.readTree(
                """
                {
                  "type": "array",
                  "description": "The members of the case after the change.",
                  "items": {
                    "type": "object",
                    "properties": {
                      "id": { "type": "string", "format": "uuid" },
                      "externalId": { "type": "string" },
                      "email": { "type": "string" },
                      "firstname": { "type": ["string", "null"] },
                      "lastname": { "type": ["string", "null"] },
                      "role": { "type": "string", "enum": ["ADMIN", "MEMBER"] },
                      "guest": { "type": "boolean", "description": "True when the user has no role on the namespace." }
                    },
                    "required": ["id", "externalId", "email", "role"]
                  }
                }
                """.trimIndent(),
            )
    }
}
