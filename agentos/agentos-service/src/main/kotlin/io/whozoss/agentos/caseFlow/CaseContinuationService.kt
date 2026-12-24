package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.effectiveConversation
import io.whozoss.agentos.casePlugin.CaseReference
import io.whozoss.agentos.casePlugin.CaseTranscriptMarkdown
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.exchange.ExchangeCapabilityService
import io.whozoss.agentos.exchange.ExchangeRootResolver
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.git.CaseWorkspace
import io.whozoss.agentos.logging.warnSafe
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.project.ProjectAccessPolicy
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.exchange.ExchangeFileEntry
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
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Clock
import java.util.UUID

/**
 * The case a continuation produced, and whether this call created it (false: a replay found it).
 * [copiedFiles] is the number of files this call copied to it: 0 for a replay and without `includeFiles`.
 */
data class ContinuedCase(
    val case: Case,
    val created: Boolean,
    val copiedFiles: Int = 0,
)

/**
 * "Continue in...": hands the conversation of a case over to a **new** case, in the namespace of the case or in
 * another one.
 *
 * The new case holds `transcript.md` (the conversation text of the source, see [CaseTranscriptMarkdown]) at its
 * case root, and starts with a handoff message, posted as the caller, that the default agent of the target
 * namespace answers. The source is only read: its events, status, files and members are never touched, and its
 * runtime is never rehydrated (a running source is read as persisted).
 *
 * Every refusal happens before anything is written: a guest of the source, a caller without WRITE on the
 * source, an unknown target namespace, a caller who cannot read the target, a requested id used by another case. Then the case is created, the caller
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
 * **Projects.** A case of a project continued in its own namespace stays in that project, and the caller must be able to
 * contribute to it ([ProjectAccessPolicy.canContribute]), else the continuation is refused. Continued in another
 * namespace, the new case is a namespace-level case: a project never spans namespaces.
 *
 * **Files.** On request ([continueCase] `includeFiles`) the files of the source case are copied to the new one, all or
 * nothing: never the Git workspace (`repo/`) nor reserved entries, never through a link, and within
 * [MAX_COPIED_BYTES] in total. Everything that can refuse the copy (access to the directory the source's files panel
 * shows, an unusable Git workspace, the size) is checked before the case is created. The copy is written to the case
 * root of the new case, like the transcript, which then lists what was actually copied.
 *
 * The service checks the caller's WRITE access to the source itself, so that the REST endpoint and the
 * `ContinueInNewCase` tool enforce the same rule; the `@PreAuthorize` of the controller stays as a second barrier.
 * It also owns the rules about the target.
 */
@Service
class CaseContinuationService(
    private val caseService: CaseService,
    private val caseEventService: CaseEventService,
    private val namespaceService: NamespaceService,
    private val permissionService: PermissionService,
    private val caseGuestPolicy: CaseGuestPolicy,
    private val exchangeStorageService: ExchangeStorageService,
    private val exchangeRootResolver: ExchangeRootResolver,
    private val exchangeCapabilityService: ExchangeCapabilityService,
    private val caseListUpdateBroadcaster: NamespaceCaseListUpdateBroadcaster,
    private val clock: Clock,
    private val projectAccessPolicy: ProjectAccessPolicy,
) {
    /**
     * Continues [sourceCaseId] in [targetNamespaceId] and returns the new case.
     *
     * Every access check, the right to contribute to the project of the source included, runs before the replay lookup:
     * a caller who lost a right is refused (403) even when they retry a continuation they had already made.
     *
     * @param requestedCaseId id the new case must have, to make the call idempotent; random when null
     * @param includeFiles whether the files of the source case are copied to the new one; ignored by a replay
     * @throws ResourceNotFoundException the source or the target namespace does not exist
     * @throws AccessDeniedException the caller is a guest of the source, has no WRITE access to it, cannot read the
     *   target namespace, cannot create cases in the project of the source (continued in its own namespace), or cannot
     *   read the case that owns the files of the source
     * @throws ConflictException [requestedCaseId] designates another case, or the files of the source are not
     *   available right now
     * @throws UnprocessableEntityException the files to copy exceed [MAX_COPIED_BYTES]
     */
    fun continueCase(
        sourceCaseId: UUID,
        targetNamespaceId: UUID,
        requestedCaseId: UUID?,
        includeFiles: Boolean,
        caller: User,
    ): ContinuedCase {
        val source = caseService.findById(sourceCaseId) ?: throw ResourceNotFoundException("Case not found: $sourceCaseId")
        if (caseGuestPolicy.isGuest(caller.id, source.id)) {
            throw AccessDeniedException("A guest cannot continue a case elsewhere")
        }
        if (!permissionService.hasPermission(caller.id.toString(), EntityType.CASE, source.id.toString(), Action.WRITE)) {
            throw AccessDeniedException("No write access to the case ${source.id}")
        }
        val target =
            namespaceService.findById(targetNamespaceId)
                ?: throw ResourceNotFoundException("Namespace not found: $targetNamespaceId")
        if (!permissionService.hasPermission(caller.id.toString(), EntityType.NAMESPACE, target.id.toString(), Action.READ)) {
            throw AccessDeniedException("No access to the namespace ${target.id}")
        }
        // A project never spans namespaces: only a continuation in the source's own namespace keeps the project.
        val projectId = source.projectId?.takeIf { target.id == source.namespaceId }
        if (projectId != null && !projectAccessPolicy.canContribute(caller.id, projectId)) {
            throw AccessDeniedException("No right to create a case in the project of this case")
        }

        val replay = findContinuation(requestedCaseId, source, target, caller)
        return when {
            replay != null -> ContinuedCase(replay, created = false)
            else -> createContinuation(source, target, projectId, requestedCaseId, includeFiles, caller)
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
        projectId: UUID?,
        requestedCaseId: UUID?,
        includeFiles: Boolean,
        caller: User,
    ): ContinuedCase {
        // Read before creating, and never through the runtime: the source must not be rehydrated nor touched.
        val events = caseEventService.findByParent(source.id).effectiveConversation()
        val link = referenceTo(source)
        val transcriptSource =
            CaseTranscriptMarkdown.TranscriptSource(
                title = source.title,
                namespaceName = namespaceService.findById(source.namespaceId)?.name ?: source.namespaceId.toString(),
                createdAt = source.metadata.created,
                link = link,
                generatedAt = clock.instant(),
                guestIds = guestAuthors(source, events),
            )
        // Every refusal about the files comes before the case exists.
        val filesPlan = if (includeFiles) planFiles(source, caller) else null

        val continued = insert(source, target, projectId, requestedCaseId, caller)
        return when {
            continued.created -> {
                val copied = populate(continued.case, source, caller, transcriptSource, events, filesPlan, link)
                caseListUpdateBroadcaster.publishCaseCreated(target.id)
                logger.info {
                    "[CaseContinuation] user ${caller.id} continued case ${source.id} (ns ${source.namespaceId}) " +
                        "as ${continued.case.id} in ns ${target.id}, includeFiles=$includeFiles, " +
                        "${copied.size} file(s) copied, ${filesPlan?.totalBytes ?: 0} byte(s)"
                }
                continued.copy(copiedFiles = copied.size)
            }
            else -> continued
        }
    }

    /**
     * Whether [caseId] runs the turn answering a handoff message: its top-level case (the parent chain is walked up,
     * removed cases included) is a continuation whose effective conversation holds no user message other than the
     * handoff. A later user message ends it, so the user can continue again from the second turn on. Answers to a
     * question do not count.
     */
    fun isAnsweringHandoff(caseId: UUID): Boolean {
        val top =
            caseService.findById(caseId, withRemoved = true)?.let { first ->
                generateSequence(first) { case ->
                    case.parentCaseId?.let { parentId -> caseService.findById(parentId, withRemoved = true) }
                }.last()
            }
        return when {
            top == null || top.continuedFromCaseId == null -> false
            else ->
                caseEventService
                    .findByParent(top.id)
                    .effectiveConversation()
                    .count { it is MessageEvent && it.actor.role == ActorRole.USER } <= 1
        }
    }

    /**
     * The namespaces [caller] can continue a case in, by name (case-insensitive): every namespace for a super-admin,
     * the ones they can read otherwise.
     */
    fun readableNamespaces(caller: User): List<Namespace> {
        val namespaces =
            when {
                caller.isAdmin -> namespaceService.findAll()
                else ->
                    namespaceService
                        .findIdsVisibleTo(caller.id.toString(), Action.READ)
                        .let { ids -> if (ids.isEmpty()) emptyList() else namespaceService.findByIds(ids) }
            }
        return namespaces.filter { !it.metadata.removed }.sortedBy { it.name.lowercase() }
    }

    /** The files of the source to copy, and where they are. */
    private class FilesPlan(
        val root: Path,
        val files: List<ExchangeFileEntry>,
    ) {
        val totalBytes: Long get() = files.sumOf { it.size }
    }

    /**
     * Lists what would be copied, and refuses what cannot be: the directory the files panel of the source shows is
     * owned by another case of the family that the caller cannot read (403), the workspace is not usable right now
     * (409), the total is above [MAX_COPIED_BYTES] (422). Nothing is written.
     */
    private fun planFiles(
        source: Case,
        caller: User,
    ): FilesPlan {
        val root = exchangeRootResolver.resolve(source)
        if (root.ownerCaseId != source.id) {
            exchangeCapabilityService.requireCaseAccess(caller.id.toString(), source.id, root, Action.READ)
        }
        if (root.unavailableReason != null) throw ConflictException(FILES_UNAVAILABLE_MESSAGE)
        // A legacy family keeps its worktree as `repo/` in its root case's own exchange: a checkout is never
        // copied, and not even walked. A new-layout worktree is outside every exchange and needs no exclusion.
        val files = exchangeStorageService.listFilesForCopy(root.path, excludedTopLevel = setOf(CaseWorkspace.LEGACY_REPOSITORY_DIRECTORY))
        val total = files.sumOf { it.size }
        if (total > MAX_COPIED_BYTES) {
            throw UnprocessableEntityException(
                "The files of this case total ${(total + MEBIBYTE - 1) / MEBIBYTE} MB, above the " +
                    "${MAX_COPIED_BYTES / MEBIBYTE} MB limit. Continue without copying the files.",
            )
        }
        return FilesPlan(root.path, files)
    }

    /**
     * Creates the new case. A concurrent call with the same id may have won the creation: when what is stored is
     * this very continuation it is returned, otherwise the conflict stands.
     */
    private fun insert(
        source: Case,
        target: Namespace,
        projectId: UUID?,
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
                    projectId = projectId,
                )
            // No `runCostThreshold`: the service materialises the one of the target namespace.
            ContinuedCase(caseService.create(case, null), created = true)
        } catch (e: ConflictException) {
            findContinuation(requestedCaseId, source, target, caller)?.let { ContinuedCase(it, created = false) } ?: throw e
        }

    /**
     * Gives the caller ADMIN on the new case, copies the files when asked, writes the transcript and sends the handoff
     * message, in this order. The case exists by now, so a failure soft-deletes it rather than leaving an empty
     * conversation, then is rethrown. An ADMIN grant already made is not revoked, and the files already copied stay on
     * disk under the deleted case, like the files of any deleted case.
     *
     * @return what was copied
     */
    private fun populate(
        case: Case,
        source: Case,
        caller: User,
        transcriptSource: CaseTranscriptMarkdown.TranscriptSource,
        events: List<CaseEvent>,
        filesPlan: FilesPlan?,
        link: String,
    ): List<CaseTranscriptMarkdown.CopiedFile> =
        try {
            permissionService.grantPermission(
                userId = caller.id.toString(),
                entityType = EntityType.CASE,
                entityId = case.id.toString(),
                relation = PermissionRelation.ADMIN,
            )
            // Everything is written at the case root, not through the Git-aware exchange resolver: with Git workspaces a
            // new top-level case may get a worktree whose binding is still being requested, which the resolver refuses
            // to write through. For a top-level case both resolve to this very root, and the provisioner only needs
            // `repo/` to be empty: nothing is ever written under it (it is excluded at the source), so a file next to
            // it is safe.
            val root = exchangeStorageService.caseRoot(case.namespaceId, case.id, case.metadata.created)
            val copied = filesPlan?.let { copyFiles(it, root) }.orEmpty()
            // Rendered after the copy, so that its list of files is exact.
            val filesSection =
                when (filesPlan) {
                    null -> CaseTranscriptMarkdown.TranscriptFiles.NotCopied
                    else -> CaseTranscriptMarkdown.TranscriptFiles.Copied(copied)
                }
            val transcript = CaseTranscriptMarkdown.render(transcriptSource.copy(files = filesSection), events)
            exchangeStorageService.writeNew(
                root = root,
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
            copied
        } catch (e: Exception) {
            logger.warn { "[CaseContinuation] continuing case ${source.id} as ${case.id} failed, deleting it" }
            runCatching { caseService.delete(case.id) }
                .onFailure { logger.warnSafe(it) { "[CaseContinuation] could not delete the half-created case ${case.id}" } }
            throw e
        }

    /**
     * Copies the planned files to [targetRoot], in path order, under the same relative path. A `transcript.md` at the
     * root of the source gives way to the one of the new case: it is stored as `previous-transcript.md` (then
     * `previous-transcript-2.md`...). A file that vanished since the listing is skipped; any other failure fails the
     * call.
     */
    private fun copyFiles(
        plan: FilesPlan,
        targetRoot: Path,
    ): List<CaseTranscriptMarkdown.CopiedFile> {
        val taken = plan.files.mapTo(mutableSetOf()) { it.path.lowercase() }
        val copied = mutableListOf<CaseTranscriptMarkdown.CopiedFile>()
        plan.files.forEach { entry ->
            val storedPath = if (entry.path.equals(CaseTranscriptMarkdown.FILE_NAME, ignoreCase = true)) freeName(taken) else entry.path
            try {
                exchangeStorageService.copyFile(plan.root, entry.path, targetRoot, storedPath)
                copied += CaseTranscriptMarkdown.CopiedFile(sourcePath = entry.path, storedPath = storedPath)
            } catch (e: NoSuchFileException) {
                logger.warn { "[CaseContinuation] file ${entry.path} vanished before it was copied, skipped" }
            }
        }
        return copied
    }

    /** The first of `previous-transcript.md`, `previous-transcript-2.md`... that no file to copy has. */
    private fun freeName(taken: MutableSet<String>): String {
        val name =
            generateSequence(1) { it + 1 }
                .map { n -> if (n == 1) PREVIOUS_TRANSCRIPT else "previous-transcript-$n.md" }
                .first { it !in taken }
        taken += name
        return name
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

    /** The reference to the source case (`agentos://case/<uuid>`), which the interface turns into a link that opens it. */
    private fun referenceTo(source: Case): String = CaseReference.of(source.id)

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
        private const val MEBIBYTE = 1024L * 1024L
        private const val PREVIOUS_TRANSCRIPT = "previous-transcript.md"

        /** Message of the [ConflictException] raised when the files of the source cannot be read right now. */
        const val FILES_UNAVAILABLE_MESSAGE =
            "The files of this case are not available right now. Retry, or continue without the files."

        /** The most the files of a case may total to be copied: 50 MiB. Above it the call is refused (422). */
        const val MAX_COPIED_BYTES = 50L * MEBIBYTE
    }
}
