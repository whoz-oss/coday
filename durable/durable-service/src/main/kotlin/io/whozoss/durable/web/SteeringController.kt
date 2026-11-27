package io.whozoss.durable.web

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.pipeline.InspectResult
import io.whozoss.durable.pipeline.SequencingAck
import io.whozoss.durable.pipeline.SteeringItemDetail
import io.whozoss.durable.pipeline.SteeringItemView
import io.whozoss.durable.pipeline.SteeringRulesPatch
import io.whozoss.durable.pipeline.SteeringService
import io.whozoss.durable.pipeline.SteeringSweepRunView
import io.whozoss.durable.pipeline.SteeringWatchRequest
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

/**
 * The business operations of the general Coday agent (`operationId`s in `openapi/durable-agent-http-api.yaml`, tagged
 * `steering`). Thin on purpose: it only turns the request into an owner ([SteeringIdentity]) and delegates to [SteeringService].
 *
 * The owner is the one of `Authorization: Bearer <personal credential>` ([AgentCredentials]) in the default mode, or the fixed
 * server-side owner of the explicit local dev mode ([io.whozoss.durable.config.LocalSteering]), and nothing else: the
 * identity headers the cockpit routes read (`X-External-User-Id`, `x-forwarded-email`) are never read here, and no request
 * field names an owner.
 *
 * There is no stop, delete, cancel, general update, nor resume route, and there must not be one: a test pins it.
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

    /** Runs the watch now (a manual sweep), instead of waiting for its next slot. Refused for a watch the user stopped. */
    @PostMapping("/watches/{id}/sweeps")
    fun sweepWatch(request: HttpServletRequest, @PathVariable id: String): SteeringSweepRunView =
        steering.sweepWatch(identity.owner(request), id)

    @PostMapping("/watches/{id}/rules")
    fun updateWatchRules(request: HttpServletRequest, @PathVariable id: String, @RequestBody patch: SteeringRulesPatch): SteeringWatchView =
        steering.updateRules(identity.owner(request), id, patch)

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

    /** Resets an item's Factory workflow (`workflowId = null`, new attempt on next sweep) or attaches it to a specific `workflowId`. */
    @PostMapping("/items/{id}/workflow")
    fun resetItemWorkflow(
        request: HttpServletRequest,
        @PathVariable id: String,
        @RequestBody(required = false) body: SteeringResetWorkflowRequest?,
    ): SteeringItemView = steering.resetItemWorkflow(identity.owner(request), id, body?.workflowId)
}
