package io.whozoss.agentos.casePlugin

import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.logging.warnSafe
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.project.Project
import io.whozoss.agentos.project.ProjectAccessPolicy
import io.whozoss.agentos.project.ProjectRepository
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextResult
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Starts a new case from inside an agent run.
 *
 * The new case is a top-level case: it has no [Case.parentCaseId], so nothing waits for it, stopping
 * the calling case leaves it running, it does not count in the delegation depth, it works in its own
 * Exchange directory and Git workspace, and its spend is its own. Where it came from is recorded in
 * [Case.originCaseId], which only the start depth rule below reads.
 *
 * What this adds, in the order it is applied:
 *
 * 1. **Start depth.** A case started by this service cannot start another one, nor can a case delegated from
 *    it: the [Case.parentCaseId] chain of the calling case is walked up, which delegation caps at a few
 *    levels. A started case counts in no delegation depth, so without this an agent could start itself
 *    without end. One level is all a caller like AgentLoop needs.
 * 2. **Target user.** The caller, unless [CaseStarterRequest.targetUserId] names someone else. Then the
 *    caller must be an ADMIN of the namespace (the federation: Namespace WRITE, which super-admins also
 *    hold), and the target must exist and read the namespace. A plain member cannot run a case on behalf
 *    of someone else.
 * 3. **Agent access.** The agent must be deployed to the target user in the namespace: the same
 *    condition as addressing it with an `@mention`.
 * 4. **User context.** The context of the target user is resolved by [UserSessionContextResolver], as for a
 *    scheduled prompt: what the `UserContextProvider` plugin returns, with the user's `preferredLanguage`
 *    on top. It comes last because the provider may be an external request: a refused start never makes one.
 *    A provider failure, permanent or transient, is thrown ([UserContextUnavailableException]) before
 *    anything is written.
 *
 * Then it creates the case, gives the target user ADMIN on it (as `CaseController.create` does for
 * the creator) and sends the prompt, addressed to the agent with an `@mention`, as that user. If one
 * of those last two steps fails the case is soft-deleted, so no empty conversation shows up, and the
 * failure is rethrown. An ADMIN grant already made is not revoked.
 *
 * **Scheduled prompt.** The new case inherits the [Case.scheduledPromptId] of the calling case. The motivating
 * use case is [io.whozoss.agentos.agent.AgentLoop]: the scheduler creates the loop case (`scheduledPromptId`
 * set), and each case the loop starts inherits the link, marking it as automatically created rather than
 * manually opened by a user. There is no risk of unintended multi-level propagation: the start depth rule
 * (step 1 above) already refuses any start from a case that has `originCaseId` in its ancestry, so only a
 * top-level case can reach this service with a non-null `scheduledPromptId`. Only the calling case is read,
 * not the cases it was delegated from.
 *
 * **Who checks what.** This service owns the rules that protect users and the platform: who the case runs
 * for (the caller being ADMIN of the namespace, the target's access to the namespace), which agent may work
 * for them (deployed to the target), and how far starts go (one level). The `FreeCaseStarter` tool validates its input and scopes what its
 * integration instance may start (the agent allowlist); those checks are not repeated here.
 *
 * The session context of the first message is the caller's [CaseStarterRequest.sessionContext], passed on as
 * given, with the context the system resolves for the target user on top: what the `UserContextProvider`
 * returns, with the user's `preferredLanguage`. On a conflicting key the resolved one wins; a key the
 * resolution does not produce is passed on as the caller gave it. This service knows nothing of the map's
 * format: what the caller puts in it is the caller's business. The context is resolved for the **target**
 * user, not the caller: when a case runs for someone else, it carries that person's identity.
 *
 * The calling case's own context is never inherited. Without either source, there is no session context.
 *
 * **Projects.** A case started from a project case belongs to the same project ([Case.projectId]) unless the request
 * chooses a [CaseDestination]: another project of the namespace (designated by id or name) or the namespace level. The
 * destination is resolved before anything else is written, and refused when the project is not found for the caller
 * (`PROJECT_NOT_FOUND`: unknown, removed, of another namespace and unreadable look the same), when the caller cannot
 * contribute to it, or cannot create a namespace-level case (`FORBIDDEN`). A case started for another user is refused
 * (`TARGET_NO_ACCESS`) when that user cannot contribute to the resolved project (a guest included). Started from a
 * namespace-level case without a destination, it is a namespace-level case.
 *
 * The session context is resolved in every flow that starts a case through this service, so a caller such
 * as the loop hands over the entity only and does not resolve the user's context itself.
 *
 * **Refusals and failures.** [start] returns the [StartedCase], or throws. A [CaseStarterRefusedException] is a
 * business decision, taken before anything is written: the caller, the tool, catches it and reports it. Anything
 * else (an infrastructure failure, a bug, a calling user that vanished) is thrown as is, like any tool failure,
 * to the error boundary above the tool: the agent layer, which logs it and reports it to the LLM.
 *
 * [caseService] is a `@Lazy` proxy: `CaseService` depends on `AgentService`, which depends on the
 * tool registry that collects the plugin using this class, so resolving it eagerly would close a
 * cycle. Going through the proxy also keeps `create` transactional.
 */
@Service
class CaseStarterService(
    @Lazy private val caseService: CaseService,
    private val userService: UserService,
    private val agentConfigService: AgentConfigService,
    private val permissionService: PermissionService,
    private val userSessionContextResolver: UserSessionContextResolver,
    private val projectAccessPolicy: ProjectAccessPolicy,
    private val projectRepository: ProjectRepository,
) {
    /**
     * Starts the case and returns it.
     *
     * @throws CaseStarterRefusedException when a business rule refuses the start, before anything is written.
     *   Any other failure is thrown as is.
     */
    fun start(request: CaseStarterRequest): StartedCase {
        val callerCase = resolveCallerCase(request.callerCaseId)
        if (isInStartedCase(callerCase)) {
            refuse(
                CaseStarterRefusal.START_DEPTH_EXCEEDED,
                "The current case was itself started by another case, so it cannot start a new one.",
            )
        }
        val destination = resolveDestination(request, callerCase)
        val targetUser = resolveTargetUser(request, destination.projectId)
        val agentName =
            findDeployedAgent(
                agentName = request.agentName,
                namespaceId = request.callerNamespaceId,
                userId = targetUser.id,
            )?.name ?: refuse(
                CaseStarterRefusal.AGENT_NOT_AVAILABLE,
                "Agent '${request.agentName}' is not available to the target user in this namespace.",
            )

        val sessionContext = resolveSessionContext(targetUser = targetUser, request = request)

        val case = createCase(request = request, callerCase = callerCase, projectId = destination.projectId)
        startConversation(
            case = case,
            targetUser = targetUser,
            agentName = agentName,
            sessionContext = sessionContext,
            request = request,
        )

        logger.info {
            "[CaseStarter] case ${case.id} started: agent='$agentName' user=${targetUser.id} " +
                "namespace=${request.callerNamespaceId} project=${destination.projectId} origin=${request.callerCaseId} " +
                "(by user ${request.callerUserId})"
        }
        return StartedCase(
            caseId = case.id,
            userId = targetUser.id,
            agentName = agentName,
            projectId = destination.projectId,
            projectName = destination.projectName,
        )
    }

    /** The project (or none) the new case lands in. [projectName] is null when there is no project or it could not be loaded. */
    private data class ResolvedDestination(
        val projectId: UUID?,
        val projectName: String?,
    )

    /**
     * Where the new case lands, refused before anything is written. [CaseDestination.SameAsCaller] keeps the project of
     * the calling case without a new check, as before destinations existed. A chosen project must belong to the
     * namespace of the calling case, not be removed and be readable by the caller (else `PROJECT_NOT_FOUND`, the same
     * answer whatever the reason), and the caller must be able to contribute to it (else `FORBIDDEN`). The namespace
     * level requires Namespace READ.
     */
    private fun resolveDestination(
        request: CaseStarterRequest,
        callerCase: Case,
    ): ResolvedDestination =
        when (val destination = request.destination) {
            CaseDestination.SameAsCaller -> {
                val project = callerCase.projectId?.let { projectRepository.findByIds(listOf(it)).firstOrNull() }
                ResolvedDestination(callerCase.projectId, project?.name)
            }

            CaseDestination.NamespaceLevel -> {
                if (!hasNamespacePermission(request.callerUserId, request.callerNamespaceId, Action.READ)) {
                    refuse(CaseStarterRefusal.FORBIDDEN, "You cannot create a case at the namespace level.")
                }
                ResolvedDestination(null, null)
            }

            is CaseDestination.Project -> {
                val project = findReadableProject(destination.reference, request)
                if (!projectAccessPolicy.canContribute(request.callerUserId, project.id)) {
                    refuse(CaseStarterRefusal.FORBIDDEN, "You cannot create cases in project '${project.name}'.")
                }
                ResolvedDestination(project.id, project.name)
            }
        }

    /** The project designated by [reference] (id, else name) when it is a live project of the namespace the caller reads. */
    private fun findReadableProject(
        reference: String,
        request: CaseStarterRequest,
    ): Project {
        val asId = runCatching { UUID.fromString(reference) }.getOrNull()
        val project =
            when (asId) {
                null -> projectRepository.findByName(request.callerNamespaceId, reference)
                else -> projectRepository.findByIds(listOf(asId)).firstOrNull()
            }
        return project?.takeIf {
            it.namespaceId == request.callerNamespaceId &&
                !it.metadata.removed &&
                projectAccessPolicy.canRead(request.callerUserId, it.id)
        } ?: refuse(
            CaseStarterRefusal.PROJECT_NOT_FOUND,
            "No project '$reference' that you can read in this namespace.",
        )
    }

    /** The calling case is running: missing, it is a bug. */
    private fun resolveCallerCase(callerCaseId: UUID): Case =
        checkNotNull(caseService.findById(callerCaseId)) { "Calling case $callerCaseId no longer exists" }

    /**
     * Whether [callerCase] was started by another case, itself or through the cases it was delegated from. Its
     * ancestors are read even when deleted, since a deleted case's sub-cases may still run and its origin does
     * not go away. Delegation is capped, so this reads a few cases at most.
     */
    private fun isInStartedCase(callerCase: Case): Boolean = generateSequence(callerCase, ::findParent).any { ancestor -> ancestor.originCaseId != null }

    /** The case [case] was delegated from, deleted or not, or null for a top-level case. */
    private fun findParent(case: Case): Case? =
        case.parentCaseId?.let { parentId -> caseService.findById(parentId, withRemoved = true) }

    private fun resolveTargetUser(
        request: CaseStarterRequest,
        projectId: UUID?,
    ): User {
        // Null when the case runs for the caller: no userId, or the caller's own.
        val otherUserId = request.targetUserId?.takeIf { it != request.callerUserId }
        return when {
            otherUserId == null -> resolveCaller(request.callerUserId)
            !hasNamespacePermission(request.callerUserId, request.callerNamespaceId, Action.WRITE) ->
                refuse(
                    CaseStarterRefusal.FORBIDDEN,
                    "Only an administrator of the namespace can start a case for another user.",
                )
            else -> resolveOtherUser(userId = otherUserId, namespaceId = request.callerNamespaceId, projectId = projectId)
        }
    }

    /** The caller comes from the run, whose user was checked when it started: missing, it is a bug. */
    private fun resolveCaller(callerUserId: UUID): User =
        checkNotNull(userService.findById(callerUserId)) { "Calling user $callerUserId no longer exists" }

    private fun resolveOtherUser(
        userId: UUID,
        namespaceId: UUID,
        projectId: UUID?,
    ): User {
        val user = userService.findById(userId) ?: refuse(CaseStarterRefusal.TARGET_USER_NOT_FOUND, "No such user.")
        if (!hasNamespacePermission(user.id, namespaceId, Action.READ)) {
            refuse(CaseStarterRefusal.TARGET_NO_ACCESS, "The target user has no access to this namespace.")
        }
        if (projectId != null && !projectAccessPolicy.canContribute(user.id, projectId)) {
            refuse(CaseStarterRefusal.TARGET_NO_ACCESS, "The target user has no access to the project of the new case.")
        }
        return user
    }

    /** Namespace WRITE is namespace administration (super-admins pass through the evaluator); READ is access. */
    private fun hasNamespacePermission(
        userId: UUID,
        namespaceId: UUID,
        action: Action,
    ): Boolean =
        permissionService.hasPermission(
            userId = userId.toString(),
            entityType = EntityType.NAMESPACE,
            entityId = namespaceId.toString(),
            action = action,
        )

    /**
     * The agent named [agentName] among those deployed to the user in the namespace, or null if there is none.
     * The query already does the access work: it returns only enabled, non-removed agents deployed to the user,
     * and matches the name case-insensitively on both sides, so [agentName] is passed as given. What it matches is
     * a *prefix* (autocomplete semantics, `Reporter` also returns `Reporter-v2`), so the result is narrowed to the
     * agent whose name is [agentName] in full. Unknown, disabled and not deployed look the same.
     *
     * The start uses the canonical name of the agent found, not the one the caller typed, for the `@mention` of
     * the first message, the log and the [StartedCase].
     */
    private fun findDeployedAgent(
        agentName: String,
        namespaceId: UUID,
        userId: UUID,
    ): AgentConfig? =
        agentConfigService
            .findDeployedByNamespaceIdAndUserIdAndName(
                namespaceId = namespaceId,
                userId = userId,
                agentName = agentName,
            ).firstOrNull { it.name.equals(agentName, ignoreCase = true) }

    /**
     * The session context of the first message: the caller's [CaseStarterRequest.sessionContext], under the
     * context resolved for [targetUser], which wins on a conflicting key. Null when both are empty.
     *
     * A failure of the provider is thrown, before anything is written. The reason the provider gives is
     * logged but kept out of the exception, which reaches the LLM: it may carry the body of an upstream error.
     */
    private fun resolveSessionContext(
        targetUser: User,
        request: CaseStarterRequest,
    ): Map<String, Any?>? {
        val resolved =
            when (val result = userSessionContextResolver.resolve(targetUser.externalId, request.callerNamespaceId)) {
                is UserContextResult.Success -> {
                    if (result.sessionContext == null && userSessionContextResolver.hasProvider()) {
                        logger.warn {
                            "[CaseStarter] UserContextProvider returned Success(null) for user ${targetUser.id}" +
                                " — no provider context will be injected. Check provider configuration."
                        }
                    }
                    userSessionContextResolver.mergePreferredLanguage(
                        providerContext = result.sessionContext,
                        preferredLanguage = targetUser.preferredLanguage?.takeIf { it.isNotBlank() },
                    )
                }

                is UserContextResult.PermanentFailure -> {
                    logger.error { "[CaseStarter] permanent context failure for user ${targetUser.id}: ${result.reason}" }
                    throw UserContextUnavailableException(
                        "The context of the target user could not be resolved (permanent failure): " +
                            "the case was not started.",
                    )
                }

                is UserContextResult.TransientFailure -> {
                    logger.warn { "[CaseStarter] transient context failure for user ${targetUser.id}: ${result.reason}" }
                    throw UserContextUnavailableException(
                        "The context of the target user could not be resolved (temporary failure, may succeed later): " +
                            "the case was not started.",
                    )
                }
            }
        return ((request.sessionContext ?: emptyMap()) + (resolved ?: emptyMap())).takeIf { it.isNotEmpty() }
    }

    /**
     * Creates the case, tracing the calling one as its origin, inheriting its scheduled prompt and placing it in
     * [projectId] (resolved by [resolveDestination]).
     *
     * The [Case.scheduledPromptId] is copied unconditionally from the calling case. There is no risk of
     * unintended propagation across multiple levels: the start depth rule ([isInStartedCase]) already
     * refuses any start whose calling case has an [Case.originCaseId] in its ancestry, so only a
     * top-level case (the scheduled run itself, or the loop case it created) can reach this point with
     * a non-null `scheduledPromptId`. If multi-level automatic creation is introduced in the future and
     * the depth rule is relaxed, the propagation strategy should be revisited at that point.
     */
    private fun createCase(
        request: CaseStarterRequest,
        callerCase: Case,
        projectId: UUID?,
    ): Case =
        caseService.create(
            Case(
                namespaceId = request.callerNamespaceId,
                title = (request.title?.takeIf { it.isNotBlank() } ?: request.prompt).take(MAX_TITLE_LENGTH),
                originCaseId = request.callerCaseId,
                scheduledPromptId = callerCase.scheduledPromptId,
                projectId = projectId,
            ),
        )

    /**
     * Gives the target user ADMIN on [case] and sends the first message as them. The case exists by now, so
     * a failure soft-deletes it rather than leaving an empty conversation, then is rethrown for the caller
     * to report. An ADMIN grant already made is not revoked.
     */
    private fun startConversation(
        case: Case,
        targetUser: User,
        agentName: String,
        sessionContext: Map<String, Any?>?,
        request: CaseStarterRequest,
    ) {
        try {
            permissionService.grantPermission(
                userId = targetUser.id.toString(),
                entityType = EntityType.CASE,
                entityId = case.id.toString(),
                relation = PermissionRelation.ADMIN,
            )
            // The @mention routes the message to the agent through the normal agent selection.
            caseService.addMessage(
                caseId = case.id,
                actor = Actor(id = targetUser.id.toString(), displayName = targetUser.displayName(), role = ActorRole.USER),
                content = listOf(MessageContent.Text("@$agentName ${request.prompt}")),
                sessionContext = sessionContext,
            )
        } catch (e: Exception) {
            // The failure itself is logged by whoever handles it; this only records the compensation.
            logger.warn { "[CaseStarter] starting case ${case.id} for user ${targetUser.id} failed, deleting it" }
            runCatching { caseService.delete(case.id) }
                .onFailure { logger.warnSafe(it) { "[CaseStarter] could not delete the half-started case ${case.id}" } }
            throw e
        }
    }

    /** Logs and throws the refusal: the business rule that failed, before anything is written. */
    private fun refuse(
        reason: CaseStarterRefusal,
        message: String,
    ): Nothing {
        logger.info { "[CaseStarter] refused ($reason): $message" }
        throw CaseStarterRefusedException(reason = reason, message = message)
    }

    companion object : KLogging() {
        /** Maximum length of the title of a started case, given or derived from its prompt. */
        private const val MAX_TITLE_LENGTH = 80
    }
}
