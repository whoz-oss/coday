package io.whozoss.agentos.caseFlow

import io.swagger.v3.oas.annotations.Operation
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseHandRaiseRegistry
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.case.CaseHandRaiseItem
import io.whozoss.agentos.sdk.api.case.CaseInvitedAgentItem
import io.whozoss.agentos.sdk.api.case.UpdateCaseAgentsRequest
import io.whozoss.agentos.sdk.api.case.YieldFloorRequest
import io.whozoss.agentos.security.declarative.HideOnAccessDenied
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

/**
 * REST entry point of the case "room": the agents invited into a case as silent observers, and the hands they raise
 * ([CaseRoomObserverService]). A person with Case WRITE can dismiss a raised hand, or give the floor to the agent,
 * which starts a normal turn under their own identity and budget.
 *
 * Routes, all under `/api/cases/{caseId}`:
 * - `GET  /agents`: the invited agents (Case READ)
 * - `PUT  /agents`: replace the invited agents (Case WRITE)
 * - `GET  /hand-raises`: the hands up (Case READ), the same list the `case-hand-raises` frame of the event stream carries
 * - `DELETE /hand-raises/{agentName}`: dismiss a hand (Case WRITE)
 * - `POST /hand-raises/{agentName}/yield-floor`: give the floor to the agent that raised it (Case WRITE)
 *
 * A standalone controller, and deliberately not part of `CaseApi` nor `MembershipApi`: adding an abstract method to an
 * interface that external consumers implement would break them at startup (same reasoning as
 * [CaseSideQuestionController] and [CaseMembershipController.inviteGuest]).
 *
 * As on the other reads and writes of a case, a caller who cannot read it, or who can read it but holds no Case
 * WRITE, is answered 404 ([HideOnAccessDenied]): that is what a guest of the case ([CaseGuestPolicy]) gets on the
 * writes, since a guest is only ever a MEMBER. Giving the floor starts an agent turn under the caller's budget, so
 * [yieldFloor] also checks the guest status itself, which cannot fire behind the permission check and is kept as a
 * second line of defence.
 */
@RestController
@RequestMapping("/api/cases", produces = [MediaType.APPLICATION_JSON_VALUE])
class CaseAgentRoomController(
    private val caseService: CaseService,
    private val agentConfigService: AgentConfigService,
    private val handRaiseRegistry: CaseHandRaiseRegistry,
    private val roomObserverService: CaseRoomObserverService,
    private val caseGuestPolicy: CaseGuestPolicy,
    private val userService: UserService,
) {
    @Operation(
        summary = "List the agents invited into a case",
        description =
            "GET /api/cases/{caseId}/agents: the agents invited as silent observers, each with the description " +
                "of its configuration (null when it has none or is no longer available in the namespace).",
    )
    @GetMapping("/{caseId}/agents")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    @HideOnAccessDenied
    fun listAgents(
        @PathVariable caseId: UUID,
    ): List<CaseInvitedAgentItem> = invitedAgents(caseService.getById(caseId))

    @Operation(
        summary = "Replace the agents invited into a case",
        description =
            "PUT /api/cases/{caseId}/agents: replaces the invited agents with the given names (an empty list " +
                "empties the room). Duplicates are ignored. 400 when an agent is not available to the caller in the " +
                "namespace of the case, or when more than $MAX_INVITED_AGENTS agents are given. The hands of the " +
                "agents that leave the room are lowered.",
    )
    @PutMapping("/{caseId}/agents", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    @HideOnAccessDenied
    fun updateAgents(
        @PathVariable caseId: UUID,
        @RequestBody request: UpdateCaseAgentsRequest,
    ): List<CaseInvitedAgentItem> {
        val case = caseService.getById(caseId)
        val names = request.agentNames.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (names.size > MAX_INVITED_AGENTS) {
            throw BadRequestException("At most $MAX_INVITED_AGENTS agents can be invited into a case")
        }
        val callerId = userService.getCurrentUser().id
        names.forEach { name ->
            val available =
                agentConfigService
                    .findDeployedByNamespaceIdAndUserIdAndName(case.namespaceId, callerId, name)
                    .any { it.name == name }
            if (!available) throw BadRequestException("Agent '$name' is not available in this namespace")
        }
        val updated = caseService.setInvitedAgents(caseId, names)
        handRaiseRegistry.retainAgents(caseId, names.toSet())
        if (names.isEmpty()) roomObserverService.cancel(caseId)
        logger.debug { "Case $caseId: ${names.size} agent(s) invited by $callerId" }
        return invitedAgents(updated)
    }

    @Operation(
        summary = "List the hands raised in a case",
        description =
            "GET /api/cases/{caseId}/hand-raises: the invited agents that currently have their hand up, oldest " +
                "first. The same list is pushed on the `case-hand-raises` frame of the collaborative event stream.",
    )
    @GetMapping("/{caseId}/hand-raises")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    @HideOnAccessDenied
    fun listHandRaises(
        @PathVariable caseId: UUID,
    ): List<CaseHandRaiseItem> = handRaiseRegistry.list(caseId).map { CaseHandRaiseItem(it.agentName, it.reason, it.raisedAt) }

    @Operation(
        summary = "Dismiss a raised hand",
        description =
            "DELETE /api/cases/{caseId}/hand-raises/{agentName}: lowers the hand without hearing the agent. The " +
                "observer does not raise the same point again unless something new contradicts it. Idempotent: " +
                "204 whether the hand was up or not.",
    )
    @DeleteMapping("/{caseId}/hand-raises/{agentName}")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    @HideOnAccessDenied
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun dismissHandRaise(
        @PathVariable caseId: UUID,
        @PathVariable agentName: String,
    ) {
        handRaiseRegistry.dismiss(caseId, agentName, recordDismissal = true)
    }

    @Operation(
        summary = "Give the floor to the agent that raised its hand",
        description =
            "POST /api/cases/{caseId}/hand-raises/{agentName}/yield-floor: starts a normal agent turn, under the " +
                "identity and the cost budget of the caller, on the point the agent raised. The message that opens " +
                "the turn carries `sessionContext.handRaise` ({agentName, reason, invitedBy, instructions}). Needs " +
                "Case WRITE (404 otherwise). 409 when the agent has no hand up, when the case is terminated or when " +
                "a turn is already active (the hand then stays up), 400 when the agent is not available to the caller.",
    )
    @PostMapping("/{caseId}/hand-raises/{agentName}/yield-floor")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    @HideOnAccessDenied
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun yieldFloor(
        @PathVariable caseId: UUID,
        @PathVariable agentName: String,
        @RequestBody(required = false) request: YieldFloorRequest?,
    ) {
        val caller = userService.getCurrentUser()
        // ResponseStatusException, not AccessDeniedException: @HideOnAccessDenied would turn the latter into a 404.
        if (caseGuestPolicy.isGuest(caller.id, caseId)) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Guests of the case cannot give the floor to an agent")
        }
        val hand =
            handRaiseRegistry.list(caseId).firstOrNull { it.agentName.equals(agentName, ignoreCase = true) }
                ?: throw ConflictException("Agent '$agentName' does not currently have a raised hand")
        // The hand is lowered by the service once the turn is admitted: when it is refused (a turn is active, the
        // case is terminated, the agent is not available), the hand stays up and the caller can try again.
        caseService.yieldFloorToAgent(
            caseId = caseId,
            actor = Actor(id = caller.id.toString(), displayName = caller.displayName(), role = ActorRole.USER),
            agentName = hand.agentName,
            reason = hand.reason,
            guidance = request?.guidance,
        )
    }

    private fun invitedAgents(case: Case): List<CaseInvitedAgentItem> =
        case.invitedAgentNames.map { name ->
            CaseInvitedAgentItem(name = name, description = agentConfigService.findByName(case.namespaceId, name)?.description)
        }

    companion object : KLogging() {
        /** Most agents a case can invite. */
        const val MAX_INVITED_AGENTS = 10
    }
}
