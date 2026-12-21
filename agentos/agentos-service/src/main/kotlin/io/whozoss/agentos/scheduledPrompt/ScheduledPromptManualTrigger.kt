package io.whozoss.agentos.scheduledPrompt

import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.logging.errorSafe
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Starts one run of a [ScheduledPrompt] on demand ("run now"), outside its schedule.
 *
 * The run goes through the same path as a scheduled slot: a [ScheduledPromptRun] is inserted
 * as CLAIMED, then [ScheduledPromptExecutor.materialize] creates one UserRun per target user
 * and the Phase B workers consume them.
 *
 * ### What a manual run does not do
 *
 * - It never calls [ScheduledPromptRepository.advanceNextRunAt] or [ScheduledPromptRepository.updateEnabled]:
 *   the schedule is left as it is.
 * - It is stored with [RunTrigger.MANUAL], which [ScheduledPromptRunRepository.countCompletedRuns] ignores:
 *   it never consumes the occurrence quota.
 * - It ignores `enabled` and the end condition, so a disabled prompt can be tested.
 * - It does not disable the prompt when the agent is gone (the scanner does that on its own path).
 *
 * ### What it still honours
 *
 * - The overlap guard: refused (409) while a run of the same prompt is CLAIMED or RUNNING, and a manual
 *   run in progress makes the next scheduled slot SKIPPED like any other run.
 * - The execution window and the consume pause of Phase B: outside the window, the UserRuns wait for
 *   it to open, exactly as for a scheduled run.
 */
@Component
@ConditionalOnProperty(name = ["agentos.prompt.scheduler.enabled"], havingValue = "true")
class ScheduledPromptManualTrigger(
    private val scheduledPromptRepository: ScheduledPromptRepository,
    private val runRepository: ScheduledPromptRunRepository,
    private val agentConfigService: AgentConfigService,
    private val executor: ScheduledPromptExecutor,
    private val clock: Clock,
) {
    /**
     * Start one manual run of [scheduledPromptId].
     *
     * @return the run, re-read after materialisation so its status is RUNNING or DONE
     * @throws ResourceNotFoundException the prompt does not exist
     * @throws UnprocessableEntityException platform prompt (no target user), or agent deleted or disabled
     * @throws ConflictException a run of this prompt is already in progress
     */
    fun runNow(scheduledPromptId: UUID): ScheduledPromptRun {
        val scheduledPrompt =
            scheduledPromptRepository.findByIds(listOf(scheduledPromptId)).firstOrNull()
                ?: throw ResourceNotFoundException("ScheduledPrompt not found: $scheduledPromptId")

        if (scheduledPrompt.namespaceId == null) {
            throw UnprocessableEntityException("A platform scheduled prompt has no target user to run for")
        }

        val agentConfig = agentConfigService.findById(scheduledPrompt.agentConfigId)
        if (agentConfig == null || !agentConfig.enabled) {
            throw UnprocessableEntityException("The agent of this scheduled prompt is deleted or disabled")
        }

        if (runRepository.hasActive(scheduledPromptId)) {
            throw ConflictException(ALREADY_RUNNING)
        }

        val now = Instant.now(clock)
        val correlationId = "sp-${scheduledPromptId.toString().take(8)}-manual-${now.epochSecond}"
        val run =
            try {
                runRepository.insert(
                    ScheduledPromptRun(
                        scheduledPromptId = scheduledPromptId,
                        scheduledFor = now,
                        status = RunStatus.CLAIMED,
                        correlationId = correlationId,
                        trigger = RunTrigger.MANUAL,
                    ),
                )
            } catch (e: DuplicateRunException) {
                throw ConflictException(ALREADY_RUNNING, e)
            }
        logger.info { "[ManualTrigger] Inserted run correlationId=$correlationId sp=$scheduledPromptId" }

        try {
            executor.materialize(run, scheduledPrompt, agentConfig)
        } catch (e: Exception) {
            // The failure comes out of a case started with the user's prompt: class above DEBUG. e.message is stored in
            // the run for the user below.
            logger.errorSafe(e) { "[ManualTrigger] materialize failed for run=${run.id} sp=$scheduledPromptId — marking FAILED" }
            runCatching {
                runRepository.updateStatus(
                    id = run.id,
                    status = RunStatus.FAILED,
                    finishedAt = Instant.now(clock),
                    error = e.message?.takeIf { it.isNotBlank() } ?: "materialize failed: ${e::class.simpleName}",
                )
            }.onFailure { updateError ->
                // safe: the store failure quotes the query, not its parameters (our own id)
                logger.error(updateError) {
                    "[ManualTrigger] Could not mark run=${run.id} as FAILED — will be swept by the scanner"
                }
            }
            throw e
        }

        return runRepository.findById(run.id) ?: run
    }

    companion object : KLogging() {
        private const val ALREADY_RUNNING = "A run of this scheduled prompt is already in progress"
    }
}
