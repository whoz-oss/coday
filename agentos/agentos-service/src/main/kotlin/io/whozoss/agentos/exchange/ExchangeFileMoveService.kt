package io.whozoss.agentos.exchange

import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.project.Project
import io.whozoss.agentos.project.ProjectAccessPolicy
import io.whozoss.agentos.project.ProjectService
import io.whozoss.agentos.sdk.api.exchange.ExchangeFileEntry
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import io.whozoss.agentos.sdk.api.project.ExchangeFileMovePreview
import io.whozoss.agentos.sdk.api.project.ExchangeFileMoveRequest
import io.whozoss.agentos.sdk.api.project.ExchangeLocation
import io.whozoss.agentos.sdk.api.project.ProjectVisibility
import io.whozoss.agentos.sdk.api.project.ReferencingCase
import io.whozoss.agentos.logging.errorSafe
import mu.KLogging
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import java.nio.file.Path
import java.util.UUID

/**
 * Moves one file between the namespace files and the files of a project, or between two projects of the same namespace.
 *
 * Every rule is checked before anything is written, in this order:
 * 1. both scopes are NAMESPACE or PROJECT (`CASE` is refused: 400) and the two places differ (400, use the `files/move`
 *    route of the scope);
 * 2. both places exist (404; a PRIVATE project the caller cannot read is a 404 too, whatever the other rules) and belong
 *    to the same namespace (400);
 * 3. the caller reads the source (404 otherwise, so that a place they cannot read is not revealed);
 * 4. the caller may move: Namespace WRITE (a namespace admin or a super-admin) for any move; a move between two
 *    projects is also allowed to someone who administers both (403 otherwise).
 *
 * Then the move is `copy`, then `delete` of the source, so that the file is never in both places nor in none: when
 * the delete fails, the copy is removed again and the error is rethrown. The copy is create-only (409 when the target
 * exists), streamed, and refuses links, traversal and reserved entries, like every other exchange operation.
 *
 * The [preview] lists the cases of the **source** scope whose messages contain the path of the file: references that
 * may no longer work once it is moved. It is a hint, not a guarantee: the match is on the text of the messages.
 */
@Service
class ExchangeFileMoveService(
    private val exchangeStorageService: ExchangeStorageService,
    private val projectService: ProjectService,
    private val projectAccessPolicy: ProjectAccessPolicy,
    private val namespaceService: NamespaceService,
    private val permissionService: PermissionService,
    private val caseService: CaseService,
    private val caseEventService: CaseEventService,
) {
    private val operations = ExchangeScopeOperations(exchangeStorageService)

    /** One end of a move, once resolved. */
    private class Place(
        val scope: ExchangeScope,
        val ownerId: UUID,
        val namespaceId: UUID,
        val root: Path,
        val project: Project?,
    )

    /** The references the file has in the cases of its source scope. Nothing is changed. */
    fun preview(
        callerId: UUID,
        request: ExchangeFileMoveRequest,
    ): ExchangeFileMovePreview {
        val (source, _) = checkedPlaces(callerId, request)
        val path = request.source.path.trim()
        val cases =
            when (source.scope) {
                ExchangeScope.PROJECT -> caseService.findByProject(source.ownerId)
                else -> caseService.findByParent(source.namespaceId).filter { it.projectId == null }
            }
        val hits =
            when {
                path.isEmpty() || cases.isEmpty() -> emptySet()
                else ->
                    caseEventService
                        .searchMessages(cases.map { it.id }, path, MAX_SEARCHED_MESSAGES)
                        .map { it.caseId }
                        .toSet()
            }
        val referencing = cases.filter { it.id in hits }
        return ExchangeFileMovePreview(
            referencingCases = referencing.take(MAX_LISTED_CASES).map { ReferencingCase(it.id, it.title, it.projectId) },
            referencingCaseCount = referencing.size,
            truncated = referencing.size > MAX_LISTED_CASES,
        )
    }

    /** Moves the file. Returns its entry at the target. */
    fun move(
        callerId: UUID,
        request: ExchangeFileMoveRequest,
    ): ExchangeFileEntry {
        val (source, target) = checkedPlaces(callerId, request)
        val sourcePath = request.source.path.trim()
        val targetPath = request.target.path.trim().ifEmpty { sourcePath }
        val copied =
            operations.mapStorageErrors {
                exchangeStorageService.copyFile(source.root, sourcePath, target.root, targetPath, target.scope)
            }
        try {
            operations.mapStorageErrors { exchangeStorageService.delete(source.root, sourcePath) }
        } catch (e: Exception) {
            // Never in both places: take the copy back, then report the failure.
            runCatching { exchangeStorageService.delete(target.root, targetPath) }
                .onFailure {
                    logger.errorSafe(it, detail = { "copy: '$targetPath'" }) { "File move: could not remove the copy after a failed move" }
                }
            throw e
        }
        logger.info {
            "User $callerId moved a file from ${source.scope} ${source.ownerId} to ${target.scope} ${target.ownerId}"
        }
        return copied
    }

    /** Rules 1 to 4: the two places of the request, or the refusal. */
    private fun checkedPlaces(
        callerId: UUID,
        request: ExchangeFileMoveRequest,
    ): Pair<Place, Place> {
        requireMovableScopes(request)
        val source = resolve(request.source, callerId)
        val target = resolve(request.target, callerId)
        if (source.namespaceId != target.namespaceId) {
            throw BadRequestException("A file can only be moved inside one namespace")
        }
        if (request.source.path.isBlank()) throw BadRequestException("The path of the file to move is required")
        if (!canRead(callerId, source)) throw ResourceNotFoundException("File not found")
        if (!canMove(callerId, source, target)) throw AccessDeniedException("No right to move this file")
        return source to target
    }

    private fun requireMovableScopes(request: ExchangeFileMoveRequest) {
        val scopes = listOf(request.source.scope, request.target.scope)
        if (scopes.any { it == ExchangeScope.CASE }) {
            throw BadRequestException("Only the namespace files and the project files can be moved with this route")
        }
        if (request.source.scope == request.target.scope && request.source.ownerId == request.target.ownerId) {
            throw BadRequestException("The source and the target are the same place: use the move route of the scope")
        }
    }

    /**
     * The place of [location]. A PRIVATE project the caller cannot read is a 404, like an unknown id and before any other
     * rule: the refusal of a later rule (400, 403) would reveal that it exists.
     */
    private fun resolve(
        location: ExchangeLocation,
        callerId: UUID,
    ): Place =
        when (location.scope) {
            ExchangeScope.PROJECT -> {
                val project =
                    projectService.findById(location.ownerId)
                        ?.takeUnless { it.visibility == ProjectVisibility.PRIVATE && !projectAccessPolicy.canRead(callerId, it.id) }
                        ?: throw ResourceNotFoundException("Project not found: ${location.ownerId}")
                Place(
                    ExchangeScope.PROJECT,
                    project.id,
                    project.namespaceId,
                    exchangeStorageService.projectRoot(project.namespaceId, project.id),
                    project,
                )
            }
            else -> {
                namespaceService.findById(location.ownerId)
                    ?: throw ResourceNotFoundException("Namespace not found: ${location.ownerId}")
                Place(
                    ExchangeScope.NAMESPACE,
                    location.ownerId,
                    location.ownerId,
                    exchangeStorageService.namespaceRoot(location.ownerId),
                    null,
                )
            }
        }

    private fun canRead(
        callerId: UUID,
        place: Place,
    ): Boolean =
        when (place.project) {
            null -> permissionService.hasPermission(callerId.toString(), EntityType.NAMESPACE, place.namespaceId.toString(), Action.READ)
            else -> projectAccessPolicy.canRead(callerId, place.project.id)
        }

    /** A namespace admin moves anything; a move between two projects is also open to the admin of both. */
    private fun canMove(
        callerId: UUID,
        source: Place,
        target: Place,
    ): Boolean =
        permissionService.hasPermission(callerId.toString(), EntityType.NAMESPACE, source.namespaceId.toString(), Action.WRITE) ||
            (
                source.project != null &&
                    target.project != null &&
                    projectAccessPolicy.canAdminister(callerId, source.project.id) &&
                    projectAccessPolicy.canAdminister(callerId, target.project.id)
            )

    companion object : KLogging() {
        /** Cases listed by a preview at most. */
        const val MAX_LISTED_CASES = 20

        /** Messages the reference search reads at most. */
        const val MAX_SEARCHED_MESSAGES = 200
    }
}
