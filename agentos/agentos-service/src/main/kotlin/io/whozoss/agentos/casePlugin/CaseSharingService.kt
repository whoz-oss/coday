package io.whozoss.agentos.casePlugin

import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.effectiveConversation
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseAddedNotifier
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.membership.findGuestAdmins
import io.whozoss.agentos.membership.findInviteesOutsideNamespace
import io.whozoss.agentos.membership.resolveMembers
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.membership.MemberItem
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import org.springframework.stereotype.Service
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Service backing the `ShareCase` tool of the `CASE` integration: gives users of the namespace, and guests the
 * requester confirmed, the MEMBER or ADMIN role on a case.
 *
 * It replays, for the tool, the rules of `PATCH /api/cases/{id}/members` (`CaseMembershipController`), which a tool
 * does not go through (`@PreAuthorize` does not apply). Every refusal is decided **before anything is written**
 * ([CaseShareRefusedException]), in this order:
 *
 * 1. The caller must hold Case WRITE on the case (case ADMIN, namespace ADMIN or super-admin). Like
 *    `@PreAuthorize`, it is checked before the case is read.
 * 2. The case must exist, not be deleted, and belong to the caller's namespace. Steps 1 and 2 refuse with the same
 *    [CaseShareRefusal.NOT_FOUND], so that a caller learns nothing about a case it may not share.
 * 3. Every user given by `userId` or `externalId` must exist ([CaseShareRefusal.UNKNOWN_USER]). The REST endpoint
 *    silently skips unknown ids; a tool tells the LLM instead.
 * 4. The caller's own entry is dropped, so that an agent never changes the role of its own user. A user given
 *    twice keeps ADMIN. When nothing remains, [CaseShareRefusal.NOTHING_TO_SHARE].
 * 4b. In a project case, every user must hold a relation on the project ([CaseShareRefusal.NOT_IN_PROJECT]): a case
 *    of a project is shared with the people of the project only, and a guest is invited on the project, never on the
 *    case, so the guest confirmation below does not apply to it. Namespace-level cases are unchanged.
 * 5. A user who is a guest of the case (no relation on the namespace, not a super-admin) can only be MEMBER
 *    ([CaseShareRefusal.GUEST_CANNOT_BE_ADMIN], shared with the REST endpoint through [findGuestAdmins]). It is
 *    refused before any warning is shown.
 * 6. Invitees who hold no relation on the namespace nor on the case (the rule of #1630, found through
 *    [findInviteesOutsideNamespace]) are guests, and need the requester's confirmation (see "Guest confirmation").
 *    Without one, [CaseGuestConfirmationRequiredException] is thrown and nothing is written. All or nothing: the
 *    namespace members of the same call wait for the confirmation too.
 *
 * It only grants or changes roles, never revokes.
 *
 * ## Guest confirmation
 *
 * The tool suspends the run on a question to the requester, written by [guestQuestion], and the agent then calls the
 * tool again with the same members. That call is applied only when the history of the run case (the case the tool
 * runs in, [CaseShareRequest.runCaseId]) holds, in this order: a proposal frozen by a `ShareCase` call with exactly
 * the same case, requester and (user, role) entries, the question that proposal announces, addressed to the
 * requester, and the requester's answer "Share with guest". Any other answer declines the share
 * ([CaseShareRefusal.GUEST_SHARE_DECLINED]). The confirmation is single use (a successful `ShareCase` response after
 * the answer closes it), valid for [GUEST_CONFIRMATION_TTL], and ends when the requester posts a message that starts
 * an agent turn.
 *
 * Trust assumption, as for the config agent plan (`ConfigPlanReader`): only the service writes `ToolResponseEvent`s
 * and `QuestionEvent`s. No API lets a client write events, and only in-service tools raise the interrupt that records
 * them, so a proposal read back from the history is trusted when it comes from the `ShareCase` tool and its question
 * follows it. Reading the history is a pure read: it writes no event.
 *
 * Once the grant is applied, each user newly added to the case (no relation on it before, never the caller) is
 * notified through [CaseAddedNotifier], best-effort: a notification failure never fails the share.
 *
 * ## Why this service injects repositories, not [io.whozoss.agentos.caseFlow.CaseService]
 *
 * Same constraint as [CaseToolService]: `CaseService -> AgentService -> ToolRegistryService -> plugins`, so a
 * service wired into the `CASE` plugin must not inject `CaseService`, which would close a cycle.
 * [CaseRepository], [PermissionService] and [UserService] have no upward dependency on the tool registry.
 */
@Service
class CaseSharingService(
    private val caseRepository: CaseRepository,
    private val permissionService: PermissionService,
    private val userService: UserService,
    private val caseAddedNotifier: CaseAddedNotifier,
    private val caseEventService: CaseEventService,
    private val clock: Clock,
) {
    /**
     * Applies the share and returns the resulting members of the case.
     *
     * @throws CaseShareRefusedException when a business rule refuses the share, before anything is written. Any
     *   other failure is thrown as is.
     * @throws CaseGuestConfirmationRequiredException when the share adds guests and the requester has not confirmed it
     *   yet, before anything is written.
     */
    fun share(request: CaseShareRequest): List<MemberItem> {
        val case = requireCanShare(request)
        val users = resolveUsers(request.members)
        val entries = toShareEntries(request, users)
        requireInProject(case, entries, users)
        val externalIdById = users.associate { (user, _) -> user.id.toString() to user.externalId }
        val caseIdStr = request.caseId.toString()

        val outsiders =
            findInviteesOutsideNamespace(
                entityType = EntityType.CASE,
                entityId = caseIdStr,
                namespaceId = request.callerNamespaceId,
                entries = entries,
                permissionService = permissionService,
            )
        val guestAdmins = findGuestAdmins(request.callerNamespaceId, entries, permissionService, userService)
        if (guestAdmins.isNotEmpty()) {
            refuse(
                CaseShareRefusal.GUEST_CANNOT_BE_ADMIN,
                "A guest of the case (outside its namespace) can only be a MEMBER, not ADMIN: " +
                    guestAdmins.joinToString { externalIdById[it] ?: it },
            )
        }

        when {
            outsiders.isEmpty() -> Unit
            else -> requireGuestConfirmation(request, case, users, entries, outsiders)
        }

        // Read before the write: after it, nobody can tell who was already on the case.
        val onCaseBefore =
            permissionService.listRelationsForUsers(EntityType.CASE, caseIdStr, entries.map { it.first }).keys
        val applied = permissionService.applyShareBatch(EntityType.CASE, caseIdStr, entries).toSet()
        logger.info {
            "[CaseSharing] case ${request.caseId} shared by user ${request.callerUserId}: " +
                "${entries.size} entry(ies) applied"
        }
        notifyAdded(request, case, entries, onCaseBefore, applied)
        return resolveMembers(
            request.caseId,
            EntityType.CASE,
            permissionService,
            userService,
            guestNamespaceId = request.callerNamespaceId,
        )
    }

    /**
     * Lets the share go on only when the requester confirmed it for the guests among [outsiderIds]. Otherwise it
     * refuses (declined, or no case to ask in) or throws [CaseGuestConfirmationRequiredException]. Writes nothing.
     */
    private fun requireGuestConfirmation(
        request: CaseShareRequest,
        case: Case,
        users: List<Pair<User, PermissionRelation>>,
        entries: List<Pair<String, PermissionRelation?>>,
        outsiderIds: List<String>,
    ) {
        val guests =
            users
                .map { it.first }
                .filter { it.id.toString() in outsiderIds }
                .distinctBy { it.id }
        val guestExternalIds = guests.joinToString { it.externalId }
        val runCaseId =
            request.runCaseId
                ?: refuse(
                    CaseShareRefusal.NOT_IN_NAMESPACE,
                    "A user outside the case's namespace can only be invited after a confirmation asked in a case, " +
                        "and this call runs outside any case: $guestExternalIds",
                )
        val outcome = guestConfirmation(request, runCaseId, entries)
        when (outcome.status) {
            GuestConfirmation.CONFIRMED -> {
                logger.info {
                    "[CaseSharing] case ${request.caseId}: ${guests.size} guest(s) invited by user " +
                        "${request.callerUserId} after confirmation ${outcome.questionId}"
                }
            }

            GuestConfirmation.DECLINED -> {
                refuse(
                    CaseShareRefusal.GUEST_SHARE_DECLINED,
                    "The user declined to share this case with $guestExternalIds. Nothing was shared. " +
                        "Do not call ShareCase again for them unless the user asks for it.",
                )
            }

            GuestConfirmation.NONE -> {
                val proposal =
                    CaseGuestShareProposal(
                        questionId = UUID.randomUUID(),
                        caseId = request.caseId,
                        askedInCaseId = runCaseId,
                        callerUserId = request.callerUserId,
                        entries =
                            entries.map {
                                CaseGuestShareEntry(
                                    UUID.fromString(it.first),
                                    checkNotNull(it.second).name,
                                )
                            },
                        guestUserIds = guests.map { it.id },
                        createdAtEpochMillis = clock.millis(),
                    )
                logger.info {
                    "[CaseSharing] case ${request.caseId}: confirmation asked to user ${request.callerUserId} " +
                        "for ${guests.size} guest(s)"
                }
                throw CaseGuestConfirmationRequiredException(proposal, guestQuestion(case, guests))
            }
        }
    }

    /**
     * Where the confirmation of the requester stands in the history of [runCaseId], for exactly these [entries].
     * A pure read.
     *
     * 1. The proposal: the last `ShareCase` response whose structuredOutput is a proposal of this schema, for this
     *    case, requester and set of (user, role) entries, asked in [runCaseId].
     * 2. The question it announces, after it, addressed to the requester.
     * 3. The first answer to that question given by the requester (the rule of `CaseRuntime`: only the addressee's
     *    answer counts).
     * 4. Still current: no message of the requester that starts an agent turn, and no successful `ShareCase`
     *    response after the answer, and the proposal is not older than [GUEST_CONFIRMATION_TTL].
     *
     * Anything missing or no longer current is [GuestConfirmation.NONE]. Otherwise "Share with guest" confirms, and
     * any other answer declines.
     */
    private fun guestConfirmation(
        request: CaseShareRequest,
        runCaseId: UUID,
        entries: List<Pair<String, PermissionRelation?>>,
    ): GuestConfirmationOutcome {
        val events = caseEventService.findByParent(runCaseId).effectiveConversation()
        val wanted = entries.map { it.first to checkNotNull(it.second).name }.toSet()

        val found =
            events.withIndex().lastOrNull { (_, event) -> readProposal(event, request, runCaseId, wanted) != null }
        val proposalIndex = found?.index ?: -1
        val proposal = found?.let { readProposal(it.value, request, runCaseId, wanted) }
        val questionIndex =
            proposal
                ?.let { p ->
                    events.indexOfFirst { it is QuestionEvent && it.id == p.questionId && it.userId == request.callerUserId }
                }?.takeIf { it > proposalIndex }
        val answered =
            questionIndex?.let { q ->
                events.withIndex().firstOrNull { (index, event) ->
                    index > q &&
                        event is AnswerEvent &&
                        event.questionId == proposal?.questionId &&
                        event.actor.id == request.callerUserId.toString()
                }
            }
        val answer = answered?.value as? AnswerEvent

        return when {
            proposal == null || answered == null || answer == null -> {
                GuestConfirmationOutcome(GuestConfirmation.NONE)
            }

            isNoLongerCurrent(events.drop(answered.index + 1), proposal) -> {
                GuestConfirmationOutcome(GuestConfirmation.NONE)
            }

            answer.answer.trim().equals(CaseGuestShareOptions.CONFIRM, ignoreCase = true) -> {
                GuestConfirmationOutcome(GuestConfirmation.CONFIRMED, proposal.questionId)
            }

            else -> {
                GuestConfirmationOutcome(GuestConfirmation.DECLINED, proposal.questionId)
            }
        }
    }

    /** The proposal frozen by [event], when it is a `ShareCase` response of this case, requester and entries. */
    private fun readProposal(
        event: CaseEvent,
        request: CaseShareRequest,
        runCaseId: UUID,
        wanted: Set<Pair<String, String>>,
    ): CaseGuestShareProposal? =
        (event as? ToolResponseEvent)
            ?.takeIf { isShareCaseTool(it.toolName) }
            ?.structuredOutput
            ?.let { json ->
                runCatching {
                    objectMapper.treeToValue(
                        json,
                        CaseGuestShareProposal::class.java,
                    )
                }.getOrNull()
            }?.takeIf {
                it.schema == GUEST_SHARE_SCHEMA &&
                    it.askedInCaseId == runCaseId &&
                    it.caseId == request.caseId &&
                    it.callerUserId == request.callerUserId &&
                    it.entries.map { entry -> entry.userId.toString() to entry.role }.toSet() == wanted
            }

    /**
     * Whether a confirmation is spent: [afterAnswer] (the events after the answer) holds a message of the requester
     * that starts an agent turn or a successful `ShareCase` response, or the [proposal] is too old.
     */
    private fun isNoLongerCurrent(
        afterAnswer: List<CaseEvent>,
        proposal: CaseGuestShareProposal,
    ): Boolean =
        afterAnswer.any { it is MessageEvent && it.actor.role == ActorRole.USER && it.startsAgentTurn } ||
            afterAnswer.any { it is ToolResponseEvent && it.success && isShareCaseTool(it.toolName) } ||
            clock.millis() - proposal.createdAtEpochMillis > GUEST_CONFIRMATION_TTL.toMillis()

    private fun isShareCaseTool(toolName: String): Boolean =
        toolName == ShareCaseTool.TOOL_NAME || toolName.endsWith("__${ShareCaseTool.TOOL_NAME}")

    /** The warning shown to the requester: a fixed template, no LLM involved. */
    private fun guestQuestion(
        case: Case,
        guests: List<User>,
    ): String {
        val notMembers = if (guests.size == 1) "Not a member" else "Not members"
        return "Share the case \"${case.title}\" (${case.id}) with ${guests.joinToString { describeGuest(it) }} as a guest?\n\n" +
            "$notMembers of this namespace: as a guest, they will be able to read the whole conversation of this case " +
            "and its case files, and to post messages to the people of the case. They will not see the namespace files " +
            "and cannot address an agent. Be aware that anything the agents took from the namespace files and wrote into " +
            "this conversation or into the case files, before you share it or after, will be visible to them.\n\n" +
            "Choose \"${CaseGuestShareOptions.CONFIRM}\" to confirm, or \"${CaseGuestShareOptions.CANCEL}\" to leave access unchanged."
    }

    /** "Firstname Lastname <email>" when a name is known, else the email, else the external id. */
    private fun describeGuest(user: User): String {
        val name = listOfNotNull(user.firstname, user.lastname).joinToString(" ").trim()
        val contact = user.email.ifBlank { user.externalId }
        return if (name.isNotEmpty()) "$name <$contact>" else contact
    }

    /** Case WRITE first, then existence and namespace: all refused as one and the same NOT_FOUND. Returns the case. */
    private fun requireCanShare(request: CaseShareRequest): Case {
        val canWrite =
            permissionService.hasPermission(
                request.callerUserId.toString(),
                EntityType.CASE,
                request.caseId.toString(),
                Action.WRITE,
            )
        val case =
            canWrite
                .takeIf { it }
                ?.let { caseRepository.findByIds(listOf(request.caseId)).firstOrNull() }
                ?.takeIf { it.namespaceId == request.callerNamespaceId }
        return case ?: refuse(CaseShareRefusal.NOT_FOUND, "No such case, or you may not share it.")
    }

    /**
     * Tells the users the share really added. The caller is never in [entries]; a user already on the case before is a
     * role change, not an addition. Never throws: the share is done.
     */
    private fun notifyAdded(
        request: CaseShareRequest,
        case: Case,
        entries: List<Pair<String, PermissionRelation?>>,
        onCaseBefore: Set<String>,
        applied: Set<String>,
    ) {
        try {
            val added =
                entries
                    .mapNotNull { (userId, role) ->
                        role
                            ?.takeIf { userId !in onCaseBefore && userId in applied }
                            ?.let { UUID.fromString(userId) to it }
                    }.toMap()
            val initiator =
                added
                    .takeIf { it.isNotEmpty() }
                    ?.let { userService.findByIds(listOf(request.callerUserId)).firstOrNull() }
            when {
                added.isEmpty() -> {
                    Unit
                }

                initiator == null -> {
                    logger.warn { "[CaseSharing] initiator ${request.callerUserId} not found: no notification sent" }
                }

                else -> {
                    caseAddedNotifier.notifyAdded(case, initiator, added)
                }
            }
        } catch (e: Exception) {
            logger.warnSafe(e) { "[CaseSharing] could not notify the users added to case ${request.caseId}" }
        }
    }

    /**
     * In a project case, refuses (before any write) the entries that grant a role to a user holding no relation on the
     * project: a direct relation on a project case grants nothing to somebody outside the project. A namespace-level
     * case is not concerned.
     */
    private fun requireInProject(
        case: Case,
        entries: List<Pair<String, PermissionRelation?>>,
        users: List<Pair<User, PermissionRelation>>,
    ) {
        val projectId = case.projectId ?: return
        val granted = entries.filter { it.second != null }.map { it.first }
        val inProject = permissionService.listRelationsForUsers(EntityType.PROJECT, projectId.toString(), granted).keys
        val outside = granted.filter { it !in inProject }
        if (outside.isNotEmpty()) {
            val names = users.map { it.first }.filter { it.id.toString() in outside }.joinToString { it.externalId }
            refuse(
                CaseShareRefusal.NOT_IN_PROJECT,
                "This case belongs to a project: only members of the project can be added to it, and guests are " +
                    "invited on the project itself. Not on the project: $names",
            )
        }
    }

    /** Each entry with the user it designates; an entry matching no active user refuses the whole share. */
    private fun resolveUsers(members: List<CaseShareEntry>): List<Pair<User, PermissionRelation>> {
        val userIds = members.mapNotNull { it.userId }.toSet()
        val externalIds = members.mapNotNull { it.externalId }.toSet()
        val byId =
            userIds
                .takeIf { it.isNotEmpty() }
                ?.let { ids -> userService.findByIds(ids.toList()).associateBy { it.id } }
                .orEmpty()
        val byExternalId =
            externalIds
                .takeIf { it.isNotEmpty() }
                ?.let { ids -> userService.findByExternalIds(ids).associateBy { it.externalId } }
                .orEmpty()

        val resolved =
            members.map { entry ->
                entry to (entry.userId?.let { byId[it] } ?: entry.externalId?.let { byExternalId[it] })
            }
        val unknown =
            resolved.filter { it.second == null }.map { (entry, _) -> entry.userId?.toString() ?: entry.externalId }
        if (unknown.isNotEmpty()) {
            refuse(CaseShareRefusal.UNKNOWN_USER, "Unknown user(s), nothing was shared: ${unknown.joinToString()}")
        }
        return resolved.mapNotNull { (entry, user) -> user?.let { it to entry.role } }
    }

    /**
     * The (userId, role) pairs to apply: one per user, ADMIN winning when a user is given with both roles, and
     * the caller left out.
     */
    private fun toShareEntries(
        request: CaseShareRequest,
        users: List<Pair<User, PermissionRelation>>,
    ): List<Pair<String, PermissionRelation?>> {
        val entries =
            users
                .filter { (user, _) -> user.id != request.callerUserId }
                .groupBy({ it.first.id }, { it.second })
                .map { (userId, roles) ->
                    userId.toString() to (PermissionRelation.ADMIN.takeIf { it in roles } ?: PermissionRelation.MEMBER)
                }
        if (entries.isEmpty()) {
            refuse(CaseShareRefusal.NOTHING_TO_SHARE, "The only user given is yourself.")
        }
        return entries
    }

    /**
     * Logs and throws the refusal: the business rule that failed, before anything is written. Only the reason is
     * logged: [message] names users (emails, external ids) and goes to the tool caller only.
     */
    private fun refuse(
        reason: CaseShareRefusal,
        message: String,
    ): Nothing {
        logger.info { "[CaseSharing] refused ($reason)" }
        throw CaseShareRefusedException(reason = reason, message = message)
    }

    /** Where the requester's confirmation of a guest share stands. */
    private enum class GuestConfirmation { CONFIRMED, DECLINED, NONE }

    /** The [status] of the confirmation and, when there is a proposal answered, the id of its question. */
    private class GuestConfirmationOutcome(
        val status: GuestConfirmation,
        val questionId: UUID? = null,
    )

    companion object : KLogging() {
        /** How long a confirmation of the requester stays valid after the question was asked. */
        val GUEST_CONFIRMATION_TTL: Duration = Duration.ofMinutes(30)

        private val objectMapper = jacksonObjectMapper()
    }
}

/**
 * What the `ShareCase` tool asks for: give [members] their role on [caseId].
 *
 * The `caller*` fields come from the run, never from LLM input.
 *
 * @param runCaseId The case the tool runs in, where a guest share asks its confirmation. Null outside a live case.
 */
data class CaseShareRequest(
    val callerUserId: UUID,
    val callerNamespaceId: UUID,
    val caseId: UUID,
    val members: List<CaseShareEntry>,
    val runCaseId: UUID? = null,
)

/** One user to share with, designated by exactly one of [userId] or [externalId], and the [role] to give. */
data class CaseShareEntry(
    val userId: UUID?,
    val externalId: String?,
    val role: PermissionRelation,
)

/** Why a share was refused: a business rule, never a failure. The name is the stable `errorType` of the tool. */
enum class CaseShareRefusal {
    /** The case does not exist, is in another namespace, or the caller may not share it: the three look the same. */
    NOT_FOUND,

    /** A user given matches no active user. */
    UNKNOWN_USER,

    /** A user to invite holds no relation on the namespace of the case, and there is no case to ask a confirmation in. */
    NOT_IN_NAMESPACE,

    /** Once the caller's own entry is dropped, nobody is left. */
    NOTHING_TO_SHARE,

    /** ADMIN was asked for a guest of the case: someone with no relation on the namespace can only be MEMBER. */
    GUEST_CANNOT_BE_ADMIN,

    /** The case belongs to a project and a user to add holds no relation on that project. */
    NOT_IN_PROJECT,

    /** The requester answered the guest warning with anything but "Share with guest". */
    GUEST_SHARE_DECLINED,
}

/**
 * A share refused by a business rule of [CaseSharingService], decided before anything is written. [reason] is the
 * `errorType` the tool reports; [message] is safe to show to the LLM. Like [CaseStarterRefusedException], it is
 * control flow and carries no stack trace.
 */
class CaseShareRefusedException(
    val reason: CaseShareRefusal,
    override val message: String,
) : RuntimeException(message, null, false, false)
