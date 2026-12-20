package io.whozoss.durable.web

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.pipeline.DispatchedCaseStatusView
import io.whozoss.durable.pipeline.DispatchedCaseView
import io.whozoss.durable.pipeline.InspectResult
import io.whozoss.durable.pipeline.SequencingAck
import io.whozoss.durable.pipeline.SteeringActivityView
import io.whozoss.durable.pipeline.SteeringFeedbackPatch
import io.whozoss.durable.pipeline.SteeringFeedbackQualityView
import io.whozoss.durable.pipeline.SteeringItemDetail
import io.whozoss.durable.pipeline.SteeringItemView
import io.whozoss.durable.pipeline.SteeringRulesPatch
import io.whozoss.durable.pipeline.SteeringService
import io.whozoss.durable.pipeline.SteeringSweepRunView
import io.whozoss.durable.pipeline.SteeringWatchRequest
import io.whozoss.durable.pipeline.SteeringWatchPatch
import io.whozoss.durable.pipeline.SteeringWatchView
import io.whozoss.durable.pipeline.WatchProposal
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@JsonIgnoreProperties(ignoreUnknown = true)
data class SteeringInspectRequest(val namespaceId: String = "", val url: String = "", val kind: SourceKind? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class SteeringSequenceRequest(val waitFor: List<String> = emptyList(), val reason: String? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class SteeringResetWorkflowRequest(val workflowId: String? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class SteeringAttachRunRequest(val workflowId: String = "", val note: String? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class SteeringResolveItemRequest(val note: String? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class SteeringWorkflowTypeRequest(val workflowType: String = "")

@JsonIgnoreProperties(ignoreUnknown = true)
data class SteeringDispatchCaseRequest(
    val namespaceId: String = "",
    val agentName: String = "",
    val prompt: String = "",
    val title: String? = null,
    val worktree: Boolean? = null,
)

/**
 * The business operations of the general Coday agent (`operationId`s in `openapi/durable-agent-http-api.yaml`, tagged
 * `steering`). Thin on purpose: it only turns the request into an owner ([SteeringIdentity]) and delegates to [SteeringService].
 *
 * The owner is the one of `Authorization: Bearer <personal credential>` ([AgentCredentials]) in the default mode, or the fixed
 * server-side owner of the explicit local dev mode ([io.whozoss.durable.config.LocalSteering]), and nothing else: the
 * identity headers the cockpit routes read (`X-External-User-Id`, `x-forwarded-email`) are never read here, and no request
 * field names an owner.
 *
 * There is no delete, cancel nor purge route, and there must not be one: a test pins it. `update_watch` never reaches the sources, the
 * status, the baseline nor the supervisor instructions of a watch.
 */
@RestController
@RequestMapping("/api/durable/steering")
class SteeringController(
    private val identity: SteeringIdentity,
    private val steering: SteeringService,
) {
    @PostMapping("/sources/inspect")
    fun inspectSource(request: HttpServletRequest, @RequestBody body: SteeringInspectRequest): InspectResult =
        steering.inspectSource(identity.owner(request), body.namespaceId, body.url, body.kind)

    @PostMapping("/watches/propose")
    fun proposeWatch(request: HttpServletRequest, @RequestBody body: SteeringWatchRequest): WatchProposal =
        steering.proposeWatch(identity.owner(request), body)

    @PostMapping("/watches")
    @ResponseStatus(HttpStatus.CREATED)
    fun createWatch(request: HttpServletRequest, @RequestBody body: SteeringWatchRequest): SteeringWatchView =
        steering.createWatch(identity.owner(request), body)

    @PostMapping("/watches/{id}/start")
    fun startWatch(request: HttpServletRequest, @PathVariable id: String): SteeringWatchView =
        steering.startWatch(identity.owner(request), id)

    /** Pauses one of the owner's watches (disables its ScheduledPrompt). */
    @PostMapping("/watches/{id}/stop")
    fun stopWatch(request: HttpServletRequest, @PathVariable id: String): SteeringWatchView =
        steering.stopWatch(identity.owner(request), id)

    /** Changes the Factory `workflowType` of one of the owner's watches. */
    @PostMapping("/watches/{id}/workflow")
    fun updateWatchWorkflow(
        request: HttpServletRequest,
        @PathVariable id: String,
        @RequestBody body: SteeringWorkflowTypeRequest,
    ): SteeringWatchView = steering.updateWatchWorkflow(identity.owner(request), id, body.workflowType)

    /** Runs the watch now (a manual sweep), instead of waiting for its next slot. Refused for a watch the user stopped. */
    @PostMapping("/watches/{id}/sweeps")
    fun sweepWatch(request: HttpServletRequest, @PathVariable id: String): SteeringSweepRunView =
        steering.sweepWatch(identity.owner(request), id)

    @PostMapping("/watches/{id}/rules")
    fun updateWatchRules(request: HttpServletRequest, @PathVariable id: String, @RequestBody patch: SteeringRulesPatch): SteeringWatchView =
        steering.updateRules(identity.owner(request), id, patch)

    /** General settings of a watch: name, schedule, Slack target, mode, destination, caps, Jira project and transitions, failure analysis. */
    @PostMapping("/watches/{id}/settings")
    fun updateWatch(request: HttpServletRequest, @PathVariable id: String, @RequestBody patch: SteeringWatchPatch): SteeringWatchView =
        steering.updateWatch(identity.owner(request), id, patch)

    @GetMapping("/watches/{id}/feedback-quality")
    fun getFeedbackQuality(request: HttpServletRequest, @PathVariable id: String): SteeringFeedbackQualityView =
        steering.feedbackQuality(identity.owner(request), id)

    /** The Activity page figures (every watch of the service, like the page). Any identified caller; reads only. */
    @GetMapping("/activity")
    fun getActivity(
        request: HttpServletRequest,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(required = false) weeks: Int?,
    ): SteeringActivityView {
        identity.owner(request)
        return steering.activity(from, to, weeks)
    }

    /** Slack feedback settings of a SLACK_CHANNEL watch (mode, architect, Jira project, triagers, hold, ack, author question, memory). */
    @PostMapping("/watches/{id}/feedback")
    fun updateWatchFeedback(request: HttpServletRequest, @PathVariable id: String, @RequestBody patch: SteeringFeedbackPatch): SteeringWatchView =
        steering.updateFeedback(identity.owner(request), id, patch)

    @GetMapping("/watches")
    fun listWatches(request: HttpServletRequest): List<SteeringWatchView> =
        steering.listWatches(identity.owner(request))

    @GetMapping("/watches/{id}")
    fun getWatch(request: HttpServletRequest, @PathVariable id: String): SteeringWatchView =
        steering.getWatch(identity.owner(request), id)

    @GetMapping("/watches/{id}/items")
    fun listItems(
        request: HttpServletRequest,
        @PathVariable id: String,
        @RequestParam(required = false) status: List<String>?,
        @RequestParam(required = false) limit: Int?,
    ): List<SteeringItemView> = steering.listItems(identity.owner(request), id, status, limit)

    @GetMapping("/items/{id}")
    fun getItem(request: HttpServletRequest, @PathVariable id: String): SteeringItemDetail =
        steering.getItem(identity.owner(request), id)

    /** Sequences an item behind `waitFor` (until their PR merges), or releases it (`waitFor` empty). */
    @PostMapping("/items/{id}/sequence")
    fun sequenceItem(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: SteeringSequenceRequest): SequencingAck =
        steering.sequenceItem(identity.owner(request), id, body.waitFor, body.reason)

    /** Attaches an item to an existing Factory `workflowId` ("adopts" the run) and reconciles status + PR + Slack. */
    @PostMapping("/items/{id}/attach-run")
    fun attachRun(
        request: HttpServletRequest,
        @PathVariable id: String,
        @RequestBody body: SteeringAttachRunRequest,
    ): SteeringItemView = steering.attachRun(identity.owner(request), id, body.workflowId, body.note)

    /** Resets an item's Factory workflow (`workflowId = null`, new attempt on next sweep) or attaches it to a specific `workflowId`. */
    @PostMapping("/items/{id}/workflow")
    fun resetItemWorkflow(
        request: HttpServletRequest,
        @PathVariable id: String,
        @RequestBody(required = false) body: SteeringResetWorkflowRequest?,
    ): SteeringItemView = steering.resetItemWorkflow(identity.owner(request), id, body?.workflowId)

    /** Marks an item as RESOLVED (same as the cockpit Resolve button). */
    @PostMapping("/items/{id}/resolve")
    fun resolveItem(
        request: HttpServletRequest,
        @PathVariable id: String,
        @RequestBody(required = false) body: SteeringResolveItemRequest?,
    ): SteeringItemView = steering.resolveItem(identity.owner(request), id, body?.note)

    /** Reopens an item (same as the cockpit Reopen button; re-arms a FAILED workflow for a new Factory run). */
    @PostMapping("/items/{id}/reopen")
    fun reopenItem(request: HttpServletRequest, @PathVariable id: String): SteeringItemView =
        steering.reopenItem(identity.owner(request), id)

    /** Launches an AgentOS case addressed to an agent in another authorised namespace. */
    @PostMapping("/cases")
    @ResponseStatus(HttpStatus.CREATED)
    fun dispatchCase(
        request: HttpServletRequest,
        @RequestBody body: SteeringDispatchCaseRequest,
    ): DispatchedCaseView =
        steering.dispatchCase(identity.owner(request), body.namespaceId, body.agentName, body.prompt, body.title, body.worktree)

    /** Reads the status and recent messages of a case in an authorised namespace. */
    @GetMapping("/cases/{caseId}")
    fun getDispatchedCase(
        request: HttpServletRequest,
        @PathVariable caseId: String,
        @RequestParam namespaceId: String,
        @RequestParam(required = false) limit: Int?,
    ): DispatchedCaseStatusView = steering.getDispatchedCase(identity.owner(request), namespaceId, caseId, limit)
}
