package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.effectiveConversation
import io.whozoss.agentos.casePlugin.CaseTranscriptMarkdown
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import mu.KLogging
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import java.time.Clock
import java.util.UUID

/** The case a continuation produced, and whether this call created it (false: a replay found it). */
data class ContinuedCase(
    val case: Case,
    val created: Boolean,
)

/**
 * "Continue in...": hands the conversation of a case over to a **new** case of another namespace.
 *
 * The new case holds `transcript.md` (the conversation text of the source, see [CaseTranscriptMarkdown]) at its
 * case root, and starts with a handoff message, posted as the caller, that the default agent of the target
 * namespace answers. The source is only read: its events, status, files and members are never touched, and its
 * runtime is never rehydrated (a running source is read as persisted).
 *
 * Every refusal happens before anything is written: a guest of the source, an unknown or same target namespace, a
 * caller who cannot read the target, a requested id used by another case. Then the case is created, the caller
 * is given ADMIN on it (mandatory: they must be able to open what they asked for), the transcript is written and
 * the handoff message is sent. A failure of any of these soft-deletes the new case and is rethrown, as
 * `CaseStarterService` does.
 *
 * **Idempotence.** The caller may give the id of the case to create. A call whose id already designates the
 * continuation of this source into this target, still active and writable by the caller, returns that case and
 * creates nothing, so that a double click or a retry never produces two cases.
 *
 * A target namespace without any agent is not an error: the handoff message is stored and the runtime ends on the
 * usual "no default agent" warning.
 *
 * The caller's write access to the source is checked by the controller (`@PreAuthorize`); this service owns the
 * rules about the target.
 */
@Service
class CaseContinuationService(
    private val caseService: CaseService,
    private val caseEventService: CaseEventService,
    private val namespaceService: NamespaceService,
    private val permissionService: PermissionService,
    private val caseGuestPolicy: CaseGuestPolicy,
    private val exchangeStorageService: ExchangeStorageService,
    private val caseListUpdateBroadcaster: NamespaceCaseListUpdateBroadcaster,
    private val clock: Clock,
) {
    /**
     * Continues [sourceCaseId] in [targetNamespaceId] and returns the new case.
     *
     * @param requestedCaseId id the new case must have, to make the call idempotent; random when null
     * @throws ResourceNotFoundException the source or the target namespace does not exist
     * @throws AccessDeniedException the caller is a guest of the source, or cannot read the target namespace
     * @throws BadRequestException the target is the namespace of the source
     * @throws ConflictException [requestedCaseId] designates another case
     */
    fun continueCase(
        sourceCaseId: UUID,
        targetNamespaceId: UUID,
        requestedCaseId: UUID?,
        caller: User,
    ): ContinuedCase {
        val source = caseService.findById(sourceCaseId) ?: throw ResourceNotFoundException("Case not found: $sourceCaseId")
        if (caseGuestPolicy.isGuest(caller.id, source.id)) {
            throw AccessDeniedException("A guest cannot continue a case elsewhere")
        }
        val target =
            namespaceService.findById(targetNamespaceId)
                ?: throw ResourceNotFoundException("Namespace not found: $targetNamespaceId")
        if (target.id == source.namespaceId) throw BadRequestException("The case already belongs to this namespace")
        if (!permissionService.hasPermission(caller.id.toString(), EntityType.NAMESPACE, target.id.toString(), Action.READ)) {
            throw AccessDeniedException("No access to the namespace ${target.id}")
        }

        val replay = findContinuation(requestedCaseId, source, target, caller)
        return when {
            replay != null -> ContinuedCase(replay, created = false)
            else -> createContinuation(source, target, requestedCaseId, caller)
        }
    }

    /**
     * The case [requestedCaseId] designates when it is the continuation of [source] into [target], active and
     * writable by [caller]; null when no id is requested or none exists.
     *
     * @throws ConflictException the id designates anything else: the id of another case is never reused
     */
    private fun findContinuation(
        requestedCaseId: UUID?,
        source: Case,
        target: Namespace,
        caller: User,
    ): Case? =
        requestedCaseId?.let { id ->
            caseService.findById(id, withRemoved = true)?.also { found ->
                val isThisContinuation =
                    found.continuedFromCaseId == source.id &&
                        found.namespaceId == target.id &&
                        !found.metadata.removed &&
                        permissionService.hasPermission(caller.id.toString(), EntityType.CASE, found.id.toString(), Action.WRITE)
                if (!isThisContinuation) throw ConflictException("Case id already in use: $id")
            }
        }

    private fun createContinuation(
        source: Case,
        target: Namespace,
        requestedCaseId: UUID?,
        caller: User,
    ): ContinuedCase {
        // Read before creating, and never through the runtime: the source must not be rehydrated nor touched.
        val events = caseEventService.findByParent(source.id).effectiveConversation()
        val link = linkTo(source)
        val transcript =
            CaseTranscriptMarkdown
                .render(
                    source =
                        CaseTranscriptMarkdown.TranscriptSource(
                            title = source.title,
                            namespaceName = namespaceService.findById(source.namespaceId)?.name ?: source.namespaceId.toString(),
                            createdAt = source.metadata.created,
                            link = link,
                            generatedAt = clock.instant(),
                            guestIds = guestAuthors(source, events),
                        ),
                    events = events,
                )

        val continued = insert(source, target, requestedCaseId, caller)
        if (continued.created) {
            populate(continued.case, source, caller, transcript, link)
            caseListUpdateBroadcaster.publishCaseCreated(target.id)
            logger.info {
                "[CaseContinuation] user ${caller.id} continued case ${source.id} (ns ${source.namespaceId}) " +
                    "as ${continued.case.id} in ns ${target.id}"
            }
        }
        return continued
    }

    /**
     * Creates the new case. A concurrent call with the same id may have won the creation: when what is stored is
     * this very continuation it is returned, otherwise the conflict stands.
     */
    private fun insert(
        source: Case,
        target: Namespace,
        requestedCaseId: UUID?,
        caller: User,
    ): ContinuedCase =
        try {
            val case =
                Case(
                    metadata = EntityMetadata(id = requestedCaseId ?: UUID.randomUUID()),
                    namespaceId = target.id,
                    title = "$TITLE_PREFIX${source.title}".take(MAX_TITLE_LENGTH),
                    continuedFromCaseId = source.id,
                )
            // No `runCostThreshold`: the service materialises the one of the target namespace.
            ContinuedCase(caseService.create(case, null), created = true)
        } catch (e: ConflictException) {
            findContinuation(requestedCaseId, source, target, caller)?.let { ContinuedCase(it, created = false) } ?: throw e
        }

    /**
     * Gives the caller ADMIN on the new case, writes the transcript and sends the handoff message, in this order.
     * The case exists by now, so a failure soft-deletes it rather than leaving an empty conversation, then is
     * rethrown. An ADMIN grant already made is not revoked.
     */
    private fun populate(
        case: Case,
        source: Case,
        caller: User,
        transcript: String,
        link: String,
    ) {
        try {
            permissionService.grantPermission(
                userId = caller.id.toString(),
                entityType = EntityType.CASE,
                entityId = case.id.toString(),
                relation = PermissionRelation.ADMIN,
            )
            // Written at the case root, not through the Git-aware exchange resolver: with Git workspaces a new
            // top-level case may get a worktree whose binding is still being requested, which the resolver refuses to
            // write through. For a top-level case both resolve to this very root, and the provisioner only needs
            // `repo/` to be empty, so a file next to it is safe.
            exchangeStorageService.writeNew(
                root = exchangeStorageService.caseRoot(case.namespaceId, case.id, case.metadata.created),
                relativePath = CaseTranscriptMarkdown.FILE_NAME,
                bytes = transcript.toByteArray(Charsets.UTF_8),
                scope = ExchangeScope.CASE,
            )
            // Legacy mode (no agent named): the default agent of the target namespace answers.
            caseService.addMessage(
                caseId = case.id,
                actor = Actor(id = caller.id.toString(), displayName = caller.displayName(), role = ActorRole.USER),
                content = listOf(MessageContent.Text(handoff(source.title, link))),
            )
        } catch (e: Exception) {
            logger.warn { "[CaseContinuation] continuing case ${source.id} as ${case.id} failed, deleting it" }
            runCatching { caseService.delete(case.id) }
                .onFailure { logger.warn(it) { "[CaseContinuation] could not delete the half-created case ${case.id}" } }
            throw e
        }
    }

    /** Lower-case ids of the human authors of [events] who are guests of [source]. */
    private fun guestAuthors(
        source: Case,
        events: List<CaseEvent>,
    ): Set<String> =
        events
            .mapNotNull { event ->
                when (event) {
                    is MessageEvent -> event.actor.takeIf { it.role == ActorRole.USER }?.id
                    is AnswerEvent -> event.actor.takeIf { it.role == ActorRole.USER }?.id
                    else -> null
                }
            }.distinct()
            .filter { id -> runCatching { UUID.fromString(id) }.getOrNull()?.let { caseGuestPolicy.isGuest(it, source.id) } == true }
            .map { it.lowercase() }
            .toSet()

    /** Relative app route to the source case, resolved by the reader against the origin of the app. */
    private fun linkTo(source: Case): String = "/agentos/home?ns=${source.namespaceId}&case=${source.id}"

    private fun handoff(
        sourceTitle: String,
        link: String,
    ): String =
        "This case continues a conversation started earlier in the case \"$sourceTitle\" ($link). " +
            "The full transcript is available in the case files as `${CaseTranscriptMarkdown.FILE_NAME}`. " +
            "Read it, give me a short summary of where we stand and what was decided, then wait for my next instruction."

    companion object : KLogging() {
        private const val TITLE_PREFIX = "Continued: "
        private const val MAX_TITLE_LENGTH = 80
    }
}
